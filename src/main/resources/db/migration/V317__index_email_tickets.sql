-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- How many tickets emails made in the last day (TicketService.openByEmail)
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_by_email;
CREATE INDEX CONCURRENTLY ix_tickets_by_email ON tickets (created_at) WHERE source = 'EMAIL';
