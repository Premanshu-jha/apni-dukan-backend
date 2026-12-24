-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The salons a customer saved, at most 100 each (MySalons.MAX_SAVED, checked under the person's lock). Only they see
-- the list; the salon's owner sees a total, never who, and never a number under 5. A row stays when the salon leaves
-- Clozest (the list says so) and goes when they take it off or delete their account (SalonAccountDeletion).
--
-- A new, empty table: its keys take a short lock on users and shops.
CREATE TABLE salon_saves (
    user_id   UUID         NOT NULL REFERENCES users (id),
    shop_id   UUID         NOT NULL REFERENCES shops (id),
    saved_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (user_id, shop_id)          -- also the person's list: at most 100 rows, sorted as read
);

-- How many people saved a salon (the owner's Dashboard)
CREATE INDEX ix_salon_saves_shop ON salon_saves (shop_id, user_id);
