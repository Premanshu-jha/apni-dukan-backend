-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- late_booking_id: a walk-in added for a customer who came late, from her missed online booking (its missed mark was taken
-- back in the same transaction). Null for every other appointment. The column is new and empty: no rewrite, nothing to check.
ALTER TABLE appointments ADD COLUMN late_booking_id UUID REFERENCES appointments (id);
