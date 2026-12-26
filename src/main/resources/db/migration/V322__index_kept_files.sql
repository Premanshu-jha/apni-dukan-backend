-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROPs let the file run again).
SET lock_timeout = 0;

-- Kept pictures whose time is over (KeptPictures), and locked ones whose bytes still lie under the old key (LockedFileMover)
DROP INDEX CONCURRENTLY IF EXISTS ix_files_kept;
CREATE INDEX CONCURRENTLY ix_files_kept ON files (kept_until) WHERE kept_until IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS ix_files_to_move;
CREATE INDEX CONCURRENTLY ix_files_to_move ON files (id) WHERE locked AND NOT key_moved;
