-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- WalkInContactPurgeJob, every hour: phone bookings nobody came for, by their day (they were written down days before it).
DROP INDEX CONCURRENTLY IF EXISTS ix_appointments_by_phone;
CREATE INDEX CONCURRENTLY ix_appointments_by_phone ON appointments (starts_at) WHERE by_phone;
