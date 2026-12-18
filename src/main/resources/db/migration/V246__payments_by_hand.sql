SET LOCAL lock_timeout = '3s';

-- Deepak's support review (18 Dec 2026, fix/support-review): every payment item only a person can finish is on the
-- admin's "By hand" list (SubscriptionAdmin.byHand), not only in a log line. Rollback: docs/release/2026-12-18.md §7.

-- What the code meets with nothing to queue (a Razorpay charge no salon has, a gone shop's charge it can't judge, a
-- closed shop's charge with no usable payment, Google charging a purchase dropped before its reason was kept), one row
-- per (kind, ref_id); and a person marking any list item done (done_at, by whom, how). A new table: nothing locked.
CREATE TABLE payment_attention (
    id          BIGSERIAL     PRIMARY KEY,
    kind        VARCHAR(30)   NOT NULL CHECK (kind IN ('CHARGE_NO_SALON', 'CHARGE_GONE_SHOP_UNKNOWN',
                                                       'CHARGE_CLOSED_NO_PAYMENT', 'PLAY_DROP_NO_REASON',
                                                       'CAPTURE_FAILED', 'PLAY_ORDER_REFUND_FAILED',
                                                       'PLAY_REFUND_REPORT', 'PLAY_REPORT')),
    ref_id      VARCHAR(1000) NOT NULL,
    shop_id     UUID,
    detail      VARCHAR(300),
    created_at  TIMESTAMPTZ   NOT NULL,
    done_at     TIMESTAMPTZ,
    done_by     UUID,
    done_note   VARCHAR(200),
    CHECK ((done_at IS NULL) = (done_by IS NULL))
);
CREATE UNIQUE INDEX ux_payment_attention_ref ON payment_attention (kind, ref_id);
CREATE INDEX ix_payment_attention_open ON payment_attention (created_at) WHERE done_at IS NULL;

-- A salon whose PIN code has no known state: its in-app payment's report to Google is kept (NO_STATE, no tax state)
-- instead of lost, sent once the PIN code is fixed and a developer sends it again. One row per in-app payment: the
-- CHECKs are validated at once (a short scan under this file's lock).
ALTER TABLE play_external_transactions ALTER COLUMN tax_state DROP NOT NULL;
ALTER TABLE play_external_transactions DROP CONSTRAINT play_external_transactions_status_check,
    ADD CONSTRAINT play_external_transactions_status_check
        CHECK (status IN ('PENDING', 'DONE', 'REFUSED', 'NO_STATE')) NOT VALID;
ALTER TABLE play_external_transactions VALIDATE CONSTRAINT play_external_transactions_status_check;
ALTER TABLE play_external_transactions ADD CONSTRAINT ck_play_external_transactions_state
    CHECK (tax_state IS NOT NULL OR status = 'NO_STATE') NOT VALID;
ALTER TABLE play_external_transactions VALIDATE CONSTRAINT ck_play_external_transactions_state;
