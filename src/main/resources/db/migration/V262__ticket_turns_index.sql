-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- When a ticket began, was resolved and opened again: the lines between the messages of the support chat. Without it an open
-- chat would read a ticket's whole history (every look at the profile) each time it asks for what is new.
DROP INDEX CONCURRENTLY IF EXISTS ix_ticket_events_turns;
CREATE INDEX CONCURRENTLY ix_ticket_events_turns ON ticket_events (ticket_id, at)
    WHERE event IN ('CREATED', 'RESOLVED', 'REOPENED');
