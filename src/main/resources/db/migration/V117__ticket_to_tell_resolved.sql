-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: writes to tickets
-- go on while it builds. If a build fails, see V24 and "Database changes" in the README (each DROP lets the file run
-- again). V115 is left as it ran.
SET lock_timeout = 0;

-- "Tell them yourself" now keeps resolved tickets too, until support says they sent the acknowledgement (a ticket
-- resolved without the person ever being told stays on the list): every not-acknowledged ticket, per holder, in the
-- order their 24 hours run out (from the last time the person opened it again, else when it came in)
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_to_tell_by;
CREATE INDEX CONCURRENTLY ix_tickets_to_tell_by ON tickets (assignee_id, (coalesce(reopened_at, created_at)))
    WHERE not_acknowledged;

-- The V115 index (not resolved only) is now unused
DROP INDEX CONCURRENTLY IF EXISTS ix_tickets_to_tell;
