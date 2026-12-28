-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- V328's check, for the rows of before it: reads every row, but reads and writes go on meanwhile (see V23).
ALTER TABLE appointments VALIDATE CONSTRAINT ck_appointments_by_phone;
