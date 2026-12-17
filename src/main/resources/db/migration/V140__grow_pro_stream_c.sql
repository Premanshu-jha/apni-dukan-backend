SET LOCAL lock_timeout = '3s';

-- The Grow and Pro features, stream C (docs/grow-pro/split.md): Pro loyalty, the Monday summary and priority support
-- (see "Grow and Pro features, stream C" in the README). New tables, plus new nullable columns and constant defaults
-- on existing ones: no table is rewritten. Nothing is switched: what a salon gets follows its plan in effect.

-- ============ 1. Loyalty (Pro) ============

-- Each Pro salon's rule (default: every 6th visit 50% off; the owner changes the two numbers) and its time on Pro:
-- visits count from the day the salon is on Pro (pro_from, written the first time it is seen on Pro: LoyaltyJob,
-- or the Loyalty screen), and stop when it leaves (pro_until, written by the hourly check); earned rewards are given
-- for 30 days after pro_until. Back on Pro later: pro_from is the new start and pro_until is cleared.
CREATE TABLE loyalty_settings (
    shop_id     UUID         PRIMARY KEY,
    every_visit SMALLINT     NOT NULL DEFAULT 6 CHECK (every_visit BETWEEN 4 AND 10),
    percent     SMALLINT     NOT NULL DEFAULT 50 CHECK (percent BETWEEN 10 AND 100),
    pro_from    TIMESTAMPTZ,
    pro_until   TIMESTAMPTZ,
    updated_by  UUID,
    updated_at  TIMESTAMPTZ  NOT NULL,
    CHECK (pro_until IS NULL OR pro_from IS NOT NULL)
);
-- The hourly check: the salons on Pro as far as loyalty knows
CREATE INDEX ix_loyalty_settings_on_pro ON loyalty_settings (shop_id) WHERE pro_from IS NOT NULL AND pro_until IS NULL;

-- A visit counted (a completed visit with a priced service at a Pro salon), one a day per customer.
--   who: 'P' + the 10-digit phone (a walk-in with a number) or 'U' + the user id (an app customer), as birthday_sent
--   reward: the visit that used a reward (it takes that day's place, and counts towards nothing)
CREATE TABLE loyalty_visits (
    appointment_id  UUID         PRIMARY KEY,
    shop_id         UUID         NOT NULL,
    who             VARCHAR(40)  NOT NULL,
    day             DATE         NOT NULL,
    counted_at      TIMESTAMPTZ  NOT NULL,
    reward          BOOLEAN      NOT NULL DEFAULT false
);
-- One a day: two visits the same day count once
CREATE UNIQUE INDEX ux_loyalty_visits_day ON loyalty_visits (shop_id, who, day);
-- A customer's visits since their last reward
CREATE INDEX ix_loyalty_visits_who ON loyalty_visits (shop_id, who, counted_at);
-- A deleted account's rows; the 12-month delete (LoyaltyJob, nightly)
CREATE INDEX ix_loyalty_visits_who_only ON loyalty_visits (who);
CREATE INDEX ix_loyalty_visits_counted ON loyalty_visits (counted_at);

-- A reward: EARNED (waiting for the visit that uses it), HELD (priced into a visit not done yet: appointment_id),
-- USED (that visit was done). A reward visit cancelled or missed puts it back to EARNED. The percent is the rule's
-- when it was earned (a change later keeps it).
CREATE TABLE loyalty_rewards (
    id              UUID         PRIMARY KEY,
    shop_id         UUID         NOT NULL,
    who             VARCHAR(40)  NOT NULL,
    percent         SMALLINT     NOT NULL CHECK (percent BETWEEN 10 AND 100),
    status          VARCHAR(6)   NOT NULL CHECK (status IN ('EARNED', 'HELD', 'USED')),
    earned_at       TIMESTAMPTZ  NOT NULL,
    appointment_id  UUID,
    off_paise       BIGINT       CHECK (off_paise >= 0),
    staff_id        UUID,
    used_at         TIMESTAMPTZ,
    CHECK ((status = 'EARNED') = (appointment_id IS NULL)),
    CHECK ((status = 'USED') = (used_at IS NOT NULL))
);
-- One reward open per customer per salon
CREATE UNIQUE INDEX ux_loyalty_rewards_open ON loyalty_rewards (shop_id, who) WHERE status <> 'USED';
-- One reward per visit
CREATE UNIQUE INDEX ux_loyalty_rewards_appointment ON loyalty_rewards (appointment_id) WHERE appointment_id IS NOT NULL;
-- "Rewards given" (the owner's check), newest first
CREATE INDEX ix_loyalty_rewards_used ON loyalty_rewards (shop_id, used_at DESC, id) WHERE status = 'USED';
-- The rewards held by visits not done yet (LoyaltyJob: done, cancelled or missed)
CREATE INDEX ix_loyalty_rewards_held ON loyalty_rewards (earned_at) WHERE status = 'HELD';
CREATE INDEX ix_loyalty_rewards_who ON loyalty_rewards (who);

-- A service priced with a loyalty reward keeps its list price without an offer (BookedService: pricedAs LOYALTY),
-- so the rule "a list price only with an offer" (V37) becomes "an offer always with its list price". NOT VALID,
-- then validated: the scan takes no lock that stops bookings.
ALTER TABLE appointment_services DROP CONSTRAINT ck_appointment_services_offer;
ALTER TABLE appointment_services ADD CONSTRAINT ck_appointment_services_offer
    CHECK (offer_id IS NULL OR list_price_paise IS NOT NULL) NOT VALID;
ALTER TABLE appointment_services VALIDATE CONSTRAINT ck_appointment_services_offer;

-- How far LoyaltyJob has read the completed visits (visit_follow_ups and walk_in_follow_ups by completed_at, then
-- appointment id: many visits completed by one statement share a moment)
CREATE TABLE loyalty_marks (
    name        VARCHAR(20)  PRIMARY KEY,
    done_until  TIMESTAMPTZ  NOT NULL,
    done_id     UUID         NOT NULL
);

-- The completed walk-ins with a number, in the order they were done (the online bookings' index is V141's)
CREATE INDEX ix_walk_in_follow_ups_completed ON walk_in_follow_ups (completed_at);

-- ============ 2. The Monday summary (Pro) ============

-- Last week's numbers, Mondays from 8:00 India time, to Pro owners who left it on: one more summary kind, sent once
-- per salon per Monday (salon_summary_sent's day = that Monday), and one more choice (on until switched off).
ALTER TABLE salon_summary_sent DROP CONSTRAINT salon_summary_sent_kind_check,
    ADD CONSTRAINT salon_summary_sent_kind_check CHECK (kind IN ('MORNING', 'EVENING', 'WEEKLY')) NOT VALID;
ALTER TABLE salon_summary_sent VALIDATE CONSTRAINT salon_summary_sent_kind_check;
ALTER TABLE salon_summary_done DROP CONSTRAINT salon_summary_done_kind_check,
    ADD CONSTRAINT salon_summary_done_kind_check CHECK (kind IN ('MORNING', 'EVENING', 'WEEKLY')) NOT VALID;
ALTER TABLE salon_summary_done VALIDATE CONSTRAINT salon_summary_done_kind_check;
ALTER TABLE salon_summary_settings ADD COLUMN weekly BOOLEAN NOT NULL DEFAULT true;

-- ============ 3. Priority support (Pro) ============

-- pro: the ticket came from someone of a salon on Pro when it was made (admin lists show it and filter by it).
-- callback_at: a "Call me back" (the owner of a Pro salon, from Help): one waiting per person (V141's index) until
-- support marks it called (callback_done_at).
ALTER TABLE tickets
    ADD COLUMN pro              BOOLEAN      NOT NULL DEFAULT false,
    ADD COLUMN callback_at      TIMESTAMPTZ,
    ADD COLUMN callback_done_at TIMESTAMPTZ;
ALTER TABLE tickets ADD CONSTRAINT ck_tickets_callback CHECK (callback_done_at IS NULL OR callback_at IS NOT NULL)
    NOT VALID;
ALTER TABLE tickets VALIDATE CONSTRAINT ck_tickets_callback;
