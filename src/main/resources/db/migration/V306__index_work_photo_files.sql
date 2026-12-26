-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- Uploaded work photos, for the clean-up of those that were never sent (SalonPageCleanupJob)
DROP INDEX CONCURRENTLY IF EXISTS ix_files_work_photo;
CREATE INDEX CONCURRENTLY ix_files_work_photo ON files (created_at) WHERE purpose = 'WORK_PHOTO';
