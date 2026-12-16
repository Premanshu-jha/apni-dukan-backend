SET LOCAL lock_timeout = '3s';

-- A walk-in's phone number, typed at the counter when the customer gives it (optional), and whether the customer said
-- it is OK to remind them on WhatsApp: when and who in the salon recorded that (nothing is sent on WhatsApp yet).
-- One row per walk-in that has a number; walk-ins without one have no row.
--   phone: 10 digits, an Indian mobile (as users.phone), checked like the apps' phone inputs (PhoneNumbers).
--   whatsapp_ok: the customer's own yes, asked at the counter; whatsapp_ok_at/_by: when and by whom it was recorded.
--   Only the LATEST row for (shop_id, phone) counts (by created_at, then appointment_id): a yes at one visit and no
--   tick at a later one is a no from then on (CustomerStore.whatsAppYes, as the leads' consent: a changed record ends
--   it). Whatever sends on WhatsApp later must ask there, never read one row alone.
-- Shown to that salon's owner and helpers on Customers (the customer gave it to the salon). Never logged or counted
-- in analytics. A walk-in that ends without becoming a visit takes its number with it: deleted when the salon
-- cancels it, and by WalkInContactPurgeJob once its day is over if it was a no-show or cancelled. Deleting a "no"
-- first turns that salon's older yes rows for the number into no, so a delete never brings a yes back. When the salon closes
-- for good, ShopRetirement moves the numbers to the locked copy and deletes the rows (SalonShopChanges.retiring).
-- No foreign keys: appointments is the busiest table (see V33), and shops and users rows are never deleted.
CREATE TABLE walk_in_contacts (
    appointment_id  UUID         PRIMARY KEY,
    shop_id         UUID         NOT NULL,
    phone           VARCHAR(10)  NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    whatsapp_ok     BOOLEAN      NOT NULL,
    whatsapp_ok_at  TIMESTAMPTZ,
    whatsapp_ok_by  UUID,
    created_by      UUID         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    CHECK (whatsapp_ok = (whatsapp_ok_at IS NOT NULL)),
    CHECK (whatsapp_ok = (whatsapp_ok_by IS NOT NULL))
);

-- A salon's walk-ins with this number (Customers: one walk-in customer's visits, read from the index with their ids;
-- the latest yes); a closing salon's rows
CREATE INDEX ix_walk_in_contacts_shop_phone ON walk_in_contacts (shop_id, phone) INCLUDE (appointment_id);
-- The purge's recent rows (it looks only at the last few days)
CREATE INDEX ix_walk_in_contacts_created ON walk_in_contacts (created_at);
