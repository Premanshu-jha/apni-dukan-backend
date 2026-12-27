SET LOCAL lock_timeout = '3s';

-- A small copy (640 px wide) of a shop's photo for the salon list, beside the big one in R2 under a name made from its key
-- (SmallPhotos.keyOf). Constant defaults: no rewrite. small_tries: how often SmallPhotoJob tried one it couldn't make.
ALTER TABLE files ADD COLUMN has_small BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE files ADD COLUMN small_tries SMALLINT NOT NULL DEFAULT 0;
