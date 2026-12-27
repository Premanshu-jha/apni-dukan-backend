-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A salon without a number for customers takes no new online bookings (NumberNeeded): a new one from its approval, one that was live
-- before this rule only from the day it was told of. This is the list of the latter: every salon approved before now, and those
-- approved until the policy that says so is in force (SalonShopChanges.approved). It goes with a salon that closes; once the day
-- for everybody has come nobody reads it, and a later release drops it.
CREATE TABLE salon_number_grace (
    shop_id  UUID  PRIMARY KEY REFERENCES shops (id)
);
INSERT INTO salon_number_grace (shop_id) SELECT id FROM shops WHERE type = 'SALON' AND ever_approved AND status <> 'CLOSED';

-- Work photos refused or taken off, which go 30 days after that (SalonPageCleanupJob)
CREATE INDEX ix_salon_work_photos_refused ON salon_work_photos (id) WHERE state = 'REFUSED' AND removed_at IS NULL;
