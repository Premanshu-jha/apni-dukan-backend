-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: emails are queued
-- and sent while it builds. If a build fails, see V24 and "Database changes" in the README (each DROP lets the file
-- run again).
SET lock_timeout = 0;

-- The emails due, in the order TicketEmailJob claims them (next try, then the order queued: V109). Replaces
-- ix_ticket_emails_due (V46, next try only), dropped once the new one is there.
DROP INDEX CONCURRENTLY IF EXISTS ix_ticket_emails_due_seq;
CREATE INDEX CONCURRENTLY ix_ticket_emails_due_seq ON ticket_emails (next_try_at, seq) WHERE status = 'PENDING';
DROP INDEX CONCURRENTLY IF EXISTS ix_ticket_emails_due;
