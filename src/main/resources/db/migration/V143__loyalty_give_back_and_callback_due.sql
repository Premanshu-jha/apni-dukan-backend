SET LOCAL lock_timeout = '3s';

-- Review panel round (stream C fixes; docs/grow-pro/api.md §4.3, §6).

-- A reward held by a visit goes back to EARNED in the same transaction as every move of that visit to a cancel or
-- a no-show (the salon's cancel, the customer's, the automatic no-show, a closed day, an account deleted: any path),
-- so a new visit at once can use it. LoyaltyJob's check of held rewards stays, as a safety net. The WHEN keeps every
-- other update of appointments (a start, the automatic end, a move) free of the call.
CREATE FUNCTION loyalty_give_back() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE loyalty_rewards SET status = 'EARNED', appointment_id = NULL, staff_id = NULL, off_paise = NULL
    WHERE appointment_id = NEW.id AND status = 'HELD';
    RETURN NULL;
END $$;
CREATE TRIGGER tr_appointments_loyalty_give_back AFTER UPDATE OF status ON appointments
    FOR EACH ROW WHEN (NEW.status IN ('CANCELLED_BY_CUSTOMER', 'CANCELLED_BY_SALON', 'NO_SHOW')
                       AND OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION loyalty_give_back();

-- The completed visits LoyaltyJob has read (counted or not). It reads every visit completed since well before its
-- last position (LoyaltyJob.RESCAN, 30 minutes), as a long automatic-end round stamps all its batches with one moment
-- and the later batches commit after it; these rows keep each visit read once. Kept 2 days (the nightly delete).
CREATE TABLE loyalty_seen (
    appointment_id  UUID         PRIMARY KEY,
    seen_at         TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_loyalty_seen_at ON loyalty_seen (seen_at);

-- "Call me back": by when support should call (the next 10 AM India time after it was asked: the next call-hours
-- morning), for the Due soon / Overdue views; and a call-back resolved (by a reply, Close, or the automatic close)
-- counts as called, whichever path resolves it.
ALTER TABLE tickets ADD COLUMN callback_due_at TIMESTAMPTZ;
CREATE FUNCTION tickets_callback_resolved() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.callback_done_at := coalesce(NEW.resolved_at, now());
    RETURN NEW;
END $$;
CREATE TRIGGER tr_tickets_callback_resolved BEFORE UPDATE OF status ON tickets
    FOR EACH ROW WHEN (NEW.status = 'RESOLVED' AND NEW.callback_at IS NOT NULL AND NEW.callback_done_at IS NULL)
    EXECUTE FUNCTION tickets_callback_resolved();
