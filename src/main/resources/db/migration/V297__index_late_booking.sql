-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- One walk-in a missed booking; and which booking was followed by one (V296).
DROP INDEX CONCURRENTLY IF EXISTS uq_appointments_late_booking;
CREATE UNIQUE INDEX CONCURRENTLY uq_appointments_late_booking ON appointments (late_booking_id)
    WHERE late_booking_id IS NOT NULL;
