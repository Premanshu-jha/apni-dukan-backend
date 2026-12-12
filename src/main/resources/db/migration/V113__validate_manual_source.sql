-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The check added NOT VALID in V111, now checked for the existing tickets too (all EMAIL, CUSTOMER, PARTNER or
-- WHATSAPP, so all pass). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock: reads and writes go on.
ALTER TABLE tickets VALIDATE CONSTRAINT tickets_source_check;

-- V111's wider check on the messages' direction (IN, OUT or NOTE), checked for the existing messages (all IN or OUT).
ALTER TABLE ticket_messages VALIDATE CONSTRAINT ticket_messages_direction_check;
