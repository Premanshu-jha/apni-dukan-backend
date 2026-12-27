-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A walk-in the salon wrote down for somebody who phoned (README "Booked by phone"). A constant default: no rewrite. The check is
-- added NOT VALID and validated in V329 (see V22 and V23). An older server writes none of them and reads them as walk-ins kept for later.
ALTER TABLE appointments
    ADD COLUMN by_phone BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_appointments_by_phone CHECK (NOT by_phone OR kind = 'WALK_IN') NOT VALID;
