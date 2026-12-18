SET LOCAL lock_timeout = '3s';

-- Deepak's 2: when the super admins were last emailed that refunds or AutoPay cancels are stuck (one row): at most once
-- every 6 hours, across servers (the claim is one conditional upsert).
CREATE TABLE payment_digest_sent (
    kind    VARCHAR(20)  PRIMARY KEY,
    sent_at TIMESTAMPTZ  NOT NULL
);

-- Deepak's 6: a call-back support rang and nobody answered: how many tries and the last, shown in the waiting list
-- (the call-back stays waiting; "Called them" still closes it).
ALTER TABLE tickets
    ADD COLUMN callback_attempts        INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN callback_last_attempt_at TIMESTAMPTZ;
