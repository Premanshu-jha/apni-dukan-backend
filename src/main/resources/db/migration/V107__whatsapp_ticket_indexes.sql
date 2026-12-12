-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: writes to tickets
-- and their messages go on while each builds. If a build fails, see V24 and "Database changes" in the README (each
-- DROP lets the file run again).
SET lock_timeout = 0;

-- The same WhatsApp message saved twice is one (NULLs, every other message, are all distinct).
DROP INDEX CONCURRENTLY IF EXISTS ux_ticket_messages_whatsapp;
CREATE UNIQUE INDEX CONCURRENTLY ux_ticket_messages_whatsapp ON ticket_messages (whatsapp_id);

-- A WhatsApp number's tickets: its open one (a new message joins it), the hourly limit, the 24-hour window, the
-- search by number, an account's deletion, forgetting a number.
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_requester_phone;
CREATE INDEX CONCURRENTLY ix_tickets_requester_phone ON tickets (requester_phone, created_at)
    WHERE requester_phone IS NOT NULL;

-- Tickets not resolved, by when they came (the 15-day grievance promise: due soon and overdue, their counts).
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_unresolved_created;
CREATE INDEX CONCURRENTLY ix_tickets_unresolved_created ON tickets (created_at) WHERE status <> 'RESOLVED';
