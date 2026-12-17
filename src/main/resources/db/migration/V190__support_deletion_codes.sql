-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- M13 (N1): a ticket made by hand (EMAIL_MANUAL) is verified for an account only by the one-time code sent by SMS to
-- that account's own phone and read back by the person (SupportAccountDeletion.verifyCode): which ticket, which
-- account, who entered it and when. Never the code, the phone or an email. A new table: nothing waits on it.
CREATE TABLE support_deletion_codes (
    ticket_id   UUID        NOT NULL,
    user_id     UUID        NOT NULL,
    verified_by UUID        NOT NULL,
    verified_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (ticket_id, user_id)
);
