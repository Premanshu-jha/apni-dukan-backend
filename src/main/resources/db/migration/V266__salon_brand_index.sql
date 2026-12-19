-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- A brand's branches: how many are live (a salon's page), and the key to brands.
DROP INDEX CONCURRENTLY IF EXISTS ix_shops_brand;
CREATE INDEX CONCURRENTLY ix_shops_brand ON shops (brand_id, status) WHERE brand_id IS NOT NULL;
-- Whether a file is the photo customers see of some shop.
DROP INDEX CONCURRENTLY IF EXISTS ix_shops_shown_photo;
CREATE INDEX CONCURRENTLY ix_shops_shown_photo ON shops (shown_photo_file_id) WHERE shown_photo_file_id IS NOT NULL;
