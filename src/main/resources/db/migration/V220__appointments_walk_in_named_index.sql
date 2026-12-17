-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: walk-ins go on
-- being added while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets the file
-- run again).
SET lock_timeout = 0;

-- Pooja's G3: WalkInRetentionJob clears the typed name of walk-ins that kept no number 12 months after the visit
-- (CustomerStore.forgetOldNames), reading only the walk-ins whose name is still there, by their start, from its mark.
-- Small: a row leaves it once its name is cleared.
DROP INDEX CONCURRENTLY IF EXISTS ix_appointments_walk_in_named;
CREATE INDEX CONCURRENTLY ix_appointments_walk_in_named ON appointments (starts_at)
    WHERE kind = 'WALK_IN' AND guest_name IS NOT NULL;
