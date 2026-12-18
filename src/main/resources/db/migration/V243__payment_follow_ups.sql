SET LOCAL lock_timeout = '3s';

-- Tanvi's provider-rules round (18 Dec 2026). Two new tables, each written in the transaction that decides the work
-- and sent by a job with retries (nothing here is ever lost to a server stopping, nor done twice). New tables only:
-- nothing existing is locked or rewritten. Rollback: the old jar never reads them; they stay (no data to undo).

-- P2: a refund of a Razorpay payment made from the Play Store app (user choice billing), reported to Google
-- (externaltransactions.refundexternaltransaction) once Razorpay has made it. transaction_id is the report it refunds
-- (play_external_transactions.id); full: the whole of it (fullRefund), else partialRefund with this row's id as its
-- refundId and amount_paise as its refundPreTaxAmount.
CREATE TABLE play_external_refunds (
    id               VARCHAR(80)  PRIMARY KEY,
    transaction_id   VARCHAR(80)  NOT NULL REFERENCES play_external_transactions (id),
    payment_id       VARCHAR(40)  NOT NULL,
    shop_id          UUID         NOT NULL REFERENCES shops (id),
    amount_paise     INTEGER      NOT NULL CHECK (amount_paise > 0),
    full_refund      BOOLEAN      NOT NULL,
    refund_time      TIMESTAMPTZ  NOT NULL,
    status           VARCHAR(10)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'REFUSED')),
    attempts         INTEGER      NOT NULL DEFAULT 0,
    next_try_at      TIMESTAMPTZ  NOT NULL,
    reported_at      TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_play_external_refunds_due ON play_external_refunds (next_try_at) WHERE status = 'PENDING';

-- P8 and P4 (queue design: Siddharth, database review of 18 Dec 2026, the whatsapp_messages pattern): one queue for
-- the calls to Razorpay and Google made after a webhook is answered, so the answer never waits for them.
--   kind RAZORPAY_CAPTURE   ref_id = the Razorpay payment (pay_...) of a plan change, authorised, to capture;
--                           razorpay_order_id its order.
--   kind PLAY_ORDER_REFUND  ref_id = a Google order (GPA....) charged on a purchase the salon had dropped (its renewal
--                           went through after the owner switched to Razorpay): refunded through orders.refund with
--                           revoke; the Razorpay payment is kept. purchase_token the dropped purchase.
-- WAITING (due at run_at) -> SENDING (claimed_at; a claim older than 5 minutes is taken again: the server stopped)
-- -> DONE, or WAITING again later (1, 2, 4 ... minutes, at most an hour apart), or FAILED after 30 tries (ERROR
-- logged; done by hand). One row per (kind, ref_id): a replayed webhook, or two servers, add nothing.
CREATE TABLE payment_follow_ups (
    id                 BIGSERIAL     PRIMARY KEY,
    kind               VARCHAR(20)   NOT NULL CHECK (kind IN ('RAZORPAY_CAPTURE', 'PLAY_ORDER_REFUND')),
    ref_id             VARCHAR(90)   NOT NULL,
    shop_id            UUID          REFERENCES shops (id),
    razorpay_order_id  VARCHAR(40),
    purchase_token     VARCHAR(1000),
    amount_paise       BIGINT        NOT NULL CHECK (amount_paise >= 0),
    status             VARCHAR(10)   NOT NULL DEFAULT 'WAITING'
        CHECK (status IN ('WAITING', 'SENDING', 'DONE', 'FAILED')),
    run_at             TIMESTAMPTZ   NOT NULL,
    attempts           INTEGER       NOT NULL DEFAULT 0,
    claimed_at         TIMESTAMPTZ,
    done_at            TIMESTAMPTZ,
    created_at         TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_payment_follow_ups_kind_fields CHECK (
        kind = 'RAZORPAY_CAPTURE' AND razorpay_order_id IS NOT NULL AND amount_paise > 0
        OR kind = 'PLAY_ORDER_REFUND' AND shop_id IS NOT NULL AND purchase_token IS NOT NULL),
    CONSTRAINT ck_payment_follow_ups_claim CHECK (status <> 'SENDING' OR claimed_at IS NOT NULL)
);
CREATE UNIQUE INDEX ux_payment_follow_ups_ref ON payment_follow_ups (kind, ref_id);
CREATE INDEX ix_payment_follow_ups_due ON payment_follow_ups (run_at) WHERE status = 'WAITING';
CREATE INDEX ix_payment_follow_ups_claimed ON payment_follow_ups (claimed_at) WHERE status = 'SENDING';
CREATE INDEX ix_payment_follow_ups_shop ON payment_follow_ups (shop_id) WHERE shop_id IS NOT NULL;
