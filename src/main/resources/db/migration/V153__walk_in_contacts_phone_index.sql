-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: walk-ins go on
-- being added while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets the file
-- run again).
SET lock_timeout = 0;

-- M11: support finds the salons holding one walk-in number (POST /admin/salon/walk-in-numbers/lookup), across salons
-- (ix_walk_in_contacts_shop_phone starts with the salon, so it can't serve this).
DROP INDEX CONCURRENTLY IF EXISTS ix_walk_in_contacts_phone;
CREATE INDEX CONCURRENTLY ix_walk_in_contacts_phone ON walk_in_contacts (phone);
