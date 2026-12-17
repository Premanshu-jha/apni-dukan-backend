-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: bookings and
-- tickets go on being written while they build. If a build fails, see V24 and "Database changes" in the README (the
-- DROPs let the file run again).
SET lock_timeout = 0;

-- LoyaltyJob reads the completed online bookings in the order they were done (visit_follow_ups gets a row for each,
-- in the statement that completes it)
DROP INDEX CONCURRENTLY IF EXISTS ix_visit_follow_ups_completed;
CREATE INDEX CONCURRENTLY ix_visit_follow_ups_completed ON visit_follow_ups (completed_at);

-- One waiting "Call me back" per person (two taps at once make one)
DROP INDEX CONCURRENTLY IF EXISTS ux_tickets_callback_waiting;
CREATE UNIQUE INDEX CONCURRENTLY ux_tickets_callback_waiting ON tickets (requester_id)
    WHERE callback_at IS NOT NULL AND callback_done_at IS NULL;

-- The admin lists' "Pro only" (?pro=true), by status and newest activity, as ix_tickets_status
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_pro;
CREATE INDEX CONCURRENTLY ix_tickets_pro ON tickets (status, last_message_at DESC, id) WHERE pro;
