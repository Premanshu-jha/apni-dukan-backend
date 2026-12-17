-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: walk-ins go on
-- being added while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets the file
-- run again).
SET lock_timeout = 0;

-- F4: the own gap of a walk-in's number reads its latest visits at the salon (VisitFollowUpStore.WALK_IN_VISITS,
-- latest first, at most 50) in this index's order (ix_walk_in_contacts_shop_phone has no order: every row of the
-- number was read and sorted).
DROP INDEX CONCURRENTLY IF EXISTS ix_walk_in_contacts_shop_phone_created;
CREATE INDEX CONCURRENTLY ix_walk_in_contacts_shop_phone_created ON walk_in_contacts (shop_id, phone, created_at DESC)
    INCLUDE (appointment_id);
