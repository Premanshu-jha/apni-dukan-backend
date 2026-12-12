-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: writes to tickets
-- go on while it builds. If the build fails, see V24 and "Database changes" in the README (the DROP lets the file run
-- again).
SET lock_timeout = 0;

-- The same "New ticket by hand" form sent twice is one ticket (V111's request_id; nulls, every other ticket, are all
-- distinct and left out).
DROP INDEX CONCURRENTLY IF EXISTS ux_tickets_request;
CREATE UNIQUE INDEX CONCURRENTLY ux_tickets_request ON tickets (request_id) WHERE request_id IS NOT NULL;
