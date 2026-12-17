-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: tickets go on
-- coming in while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets the file
-- run again).
SET lock_timeout = 0;

-- F3: the admin ticket list, Pro salons' tickets first: each status's Pro and non-Pro groups read in index order
-- (TicketStore.list's UNION ALL branches), so a page reads its rows and no more.
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_status_pro;
CREATE INDEX CONCURRENTLY ix_tickets_status_pro ON tickets (status, pro, last_message_at DESC, id);
