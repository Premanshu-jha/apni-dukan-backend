-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: writes to tickets
-- go on while each builds. If a build fails, see V24 and "Database changes" in the README (each DROP lets the file run
-- again).
SET lock_timeout = 0;

-- Tickets not resolved, by when their 15 days count from (the last time the person opened it again, else when it
-- came in: Ticket.dueFrom): the due-soon and overdue views and the menu's counts (V114 added reopened_at)
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_unresolved_due;
CREATE INDEX CONCURRENTLY ix_tickets_unresolved_due ON tickets ((coalesce(reopened_at, created_at)))
    WHERE status <> 'RESOLVED';

-- "Tell them yourself": tickets not resolved whose acknowledgement (or "we moved your message") support must send by
-- hand, per holder
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_to_tell;
CREATE INDEX CONCURRENTLY ix_tickets_to_tell ON tickets (assignee_id) WHERE not_acknowledged AND status <> 'RESOLVED';
