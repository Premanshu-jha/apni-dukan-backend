-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- The photos still without a small copy (SmallPhotoJob): empty once the old ones are done.
DROP INDEX CONCURRENTLY IF EXISTS ix_files_small_due;
CREATE INDEX CONCURRENTLY ix_files_small_due ON files (small_tries, id)
    WHERE purpose = 'SHOP_PHOTO' AND NOT has_small AND small_tries < 10;
