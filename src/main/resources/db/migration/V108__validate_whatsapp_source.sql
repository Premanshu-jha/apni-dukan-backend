-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The check added NOT VALID in V106, now checked for the existing tickets too (all EMAIL, CUSTOMER or PARTNER, so all
-- pass). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock: reads and writes of tickets go on meanwhile.
ALTER TABLE tickets VALIDATE CONSTRAINT tickets_source_check;
