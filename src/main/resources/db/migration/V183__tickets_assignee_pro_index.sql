-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: tickets go on
-- coming in while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets the file
-- run again).
SET lock_timeout = 0;

-- F3: one support person's tickets, Pro salons' first, in index order (as V182 for everyone's).
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_assignee_status_pro;
CREATE INDEX CONCURRENTLY ix_tickets_assignee_status_pro ON tickets (assignee_id, status, pro, last_message_at DESC, id);
