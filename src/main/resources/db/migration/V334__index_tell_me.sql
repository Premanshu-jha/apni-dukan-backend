-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: tickets go on coming in while it
-- builds. If it fails, see V24 and "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- The team's list of "Tell me when one opens", oldest first, a page at a time.
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_tell_me;
CREATE INDEX CONCURRENTLY ix_tickets_tell_me ON tickets (created_at, id) WHERE tell_me;
