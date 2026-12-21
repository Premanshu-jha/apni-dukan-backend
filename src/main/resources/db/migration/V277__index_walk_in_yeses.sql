-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- A salon's new WhatsApp yeses of the day (the safety brake, V276).
DROP INDEX CONCURRENTLY IF EXISTS ix_walk_in_contacts_yes_at;
CREATE INDEX CONCURRENTLY ix_walk_in_contacts_yes_at ON walk_in_contacts (shop_id, whatsapp_ok_at) WHERE whatsapp_ok;
