SET LOCAL lock_timeout = '3s';

-- The three plans' billing (Clozest Start ₹499, Grow ₹999, Pro ₹1999 a month; see "Plans" in the README). Read and
-- written only while app.plans.enabled (PLANS_ENABLED) is on; off, every new column stays NULL (or its default) and
-- nothing behaves differently. New nullable columns and constant defaults only: no table is rewritten.

-- The new tables first, then the changes to the existing ones (each ALTER locks its table only briefly).

-- A plan change on Razorpay (PlanChanges). A UPI AutoPay can't be changed, so each change is a NEW subscription
-- (a new approval with the UPI PIN), kept here next to the live one, which is cancelled only once the new one is
-- authenticated. An upgrade first takes the pro-rated difference as a one-off order (UPI has no add-ons).
--   status: OPEN (made, nothing paid or approved), PAID (difference paid: the higher plan runs to period_end),
--     APPROVED (the checkout's signed answer came; Razorpay's webhook still to confirm), DONE (the new subscription
--     is the salon's), REPLACED (another change was asked for), DROPPED (too close to the next charge, or the salon
--     closed or changed hands).
--   amount_paise, days_left, cycle_days: the quote, fixed when the change is made (paid as shown, even after
--     midnight); 0 when nothing is paid now.
--   period_end: the next payment the quote is for (the paid month's or trial's end): the new subscription's first
--     charge. No change starts, and none is promoted, within 25 hours of it (the bank's pre-debit notice).
--   mode: MANDATE (UPI, netbanking: a new subscription, approved with the PIN; the old one cancelled after) or CARD
--     (a card's AutoPay is updated in place at Razorpay from the next charge: no new approval; an upgrade still pays
--     the difference first, our amount, never Razorpay's own proration).
CREATE TABLE salon_plan_changes (
    id                   UUID         PRIMARY KEY,
    shop_id              UUID         NOT NULL REFERENCES shops (id),
    from_plan            VARCHAR(5)   CHECK (from_plan IN ('START', 'GROW', 'PRO')),
    to_plan              VARCHAR(5)   NOT NULL CHECK (to_plan IN ('START', 'GROW', 'PRO')),
    status               VARCHAR(8)   NOT NULL
        CHECK (status IN ('OPEN', 'PAID', 'APPROVED', 'DONE', 'REPLACED', 'DROPPED')),
    amount_paise         BIGINT       NOT NULL CHECK (amount_paise >= 0),
    days_left            INTEGER      NOT NULL,
    cycle_days           INTEGER      NOT NULL,
    period_end           TIMESTAMPTZ  NOT NULL,
    mode                 VARCHAR(7)   NOT NULL DEFAULT 'MANDATE' CHECK (mode IN ('MANDATE', 'CARD')),
    order_id             VARCHAR(40)  UNIQUE,
    payment_id           VARCHAR(40)  UNIQUE,
    paid_at              TIMESTAMPTZ,
    subscription_id      VARCHAR(40)  UNIQUE,
    subscription_made_at TIMESTAMPTZ,
    approved_at          TIMESTAMPTZ,
    -- the owner was reminded to finish it (once, about 48 hours before it closes)
    reminded_at          TIMESTAMPTZ,
    -- set while a server asks Razorpay for this change's order or subscription (two taps at once make one)
    creating_since       TIMESTAMPTZ,
    created_at           TIMESTAMPTZ  NOT NULL,
    updated_at           TIMESTAMPTZ  NOT NULL
);
-- At most one change waiting per salon (a new pick replaces it, under the salon's row lock)
CREATE UNIQUE INDEX ux_salon_plan_changes_waiting ON salon_plan_changes (shop_id)
    WHERE status IN ('OPEN', 'PAID', 'APPROVED');
-- The 5-minute job: waiting changes near their period_end, and approvals Razorpay hasn't confirmed
CREATE INDEX ix_salon_plan_changes_due ON salon_plan_changes (period_end) WHERE status IN ('OPEN', 'PAID', 'APPROVED');

-- A payment that must go back: two subscriptions charged the same month, or an upgrade difference paid after its
-- change was replaced or its month had moved on. Refunded in full at Razorpay (receipt = the payment id, so a retry is
-- never a second refund; the job retries; refund.failed puts it back), and logged as an ERROR for a person to look at.
CREATE TABLE subscription_refunds_due (
    payment_id   VARCHAR(40)  PRIMARY KEY,
    shop_id      UUID         NOT NULL REFERENCES shops (id),
    amount_paise BIGINT       NOT NULL CHECK (amount_paise > 0),
    reason       VARCHAR(20)  NOT NULL CHECK (reason IN ('SAME_MONTH', 'LATE_DIFFERENCE')),
    refunded_at  TIMESTAMPTZ,
    -- when a server last took it to send (the after-commit try and the job never send it at the same moment)
    tried_at     TIMESTAMPTZ,
    attempts     INTEGER      NOT NULL DEFAULT 0,
    -- refund.failed for it so far: each new try uses a new receipt (<payment id>-2, -3...), as Razorpay refuses a
    -- receipt used before
    failures     INTEGER      NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_subscription_refunds_due ON subscription_refunds_due (created_at) WHERE refunded_at IS NULL;

-- salon_subscriptions:
--   plan: the plan the salon's Razorpay subscription (razorpay_subscription_id) charges; NULL: the single price of
--     before (RAZORPAY_PLAN_ID), or no subscription yet.
--   paid_plan: the plan the time up to paid_until was paid for (each charge sets it from its subscription's plan; a
--     paid upgrade difference sets the higher one for the rest of that month).
--   play_plan, play_next_plan: Google Play's plan now, and the one a deferred change (a downgrade) moves to at the
--     renewal; play_product: the Google Play product of the salon's purchase (cancel and acknowledge need it).
--   play_app_seen_at: the owner opened Subscription in the Play Store app (that app can pay only once the trial is
--     over, so such a salon keeps the trial's Grow through the 3-day grace).
ALTER TABLE salon_subscriptions
    ADD COLUMN plan             VARCHAR(5) CONSTRAINT ck_salon_subscriptions_plan
        CHECK (plan IN ('START', 'GROW', 'PRO')),
    ADD COLUMN paid_plan        VARCHAR(5) CONSTRAINT ck_salon_subscriptions_paid_plan
        CHECK (paid_plan IN ('START', 'GROW', 'PRO')),
    ADD COLUMN play_plan        VARCHAR(5) CONSTRAINT ck_salon_subscriptions_play_plan
        CHECK (play_plan IN ('START', 'GROW', 'PRO')),
    ADD COLUMN play_next_plan   VARCHAR(5) CONSTRAINT ck_salon_subscriptions_play_next_plan
        CHECK (play_next_plan IN ('START', 'GROW', 'PRO')),
    ADD COLUMN play_product     VARCHAR(100),
    ADD COLUMN play_app_seen_at TIMESTAMPTZ;

-- A dropped Google Play purchase's product (cancel needs it); NULL: GOOGLE_PLAY_PRODUCT_ID, as before.
ALTER TABLE play_dropped_purchases ADD COLUMN product_id VARCHAR(100);

-- Each payment's plan, what it was for: CYCLE (a month) or DIFFERENCE (an upgrade's pro-rated difference: a one-off
-- Razorpay order, or Google Play's proration), and the Razorpay subscription it came from (two charges for one month
-- refund the one that isn't the salon's). NULL plan: the single price of before.
ALTER TABLE subscription_payments
    ADD COLUMN subscription_id VARCHAR(40),
    ADD COLUMN plan    VARCHAR(5) CONSTRAINT ck_subscription_payments_plan CHECK (plan IN ('START', 'GROW', 'PRO')),
    ADD COLUMN purpose VARCHAR(10) NOT NULL DEFAULT 'CYCLE'
        CONSTRAINT ck_subscription_payments_purpose CHECK (purpose IN ('CYCLE', 'DIFFERENCE'));
