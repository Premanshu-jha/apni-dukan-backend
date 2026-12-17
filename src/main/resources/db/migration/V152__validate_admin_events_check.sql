-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The check added NOT VALID in V151, now checked for the existing rows too (it only allows more than before, so all
-- pass). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock, in its own transaction.
ALTER TABLE admin_events VALIDATE CONSTRAINT admin_events_event_check;
