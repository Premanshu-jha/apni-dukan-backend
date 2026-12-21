-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The safety brake (Nikhil's M3, Neha's N5; not a plan cap): more than WHATSAPP_YESES_A_DAY (50) new WhatsApp yeses at one
-- salon in one India day hold that salon's thank-yous until a super admin has looked (POST /admin/whatsapp/holds/{shop}/
-- release). One row per salon and day; what waits keeps its date and is dropped by its own rule (3 days).
CREATE TABLE whatsapp_salon_holds (
    shop_id      UUID         NOT NULL,
    day          DATE         NOT NULL,
    yeses        INTEGER      NOT NULL,
    held_at      TIMESTAMPTZ  NOT NULL,
    released_by  UUID         REFERENCES users (id) ON DELETE SET NULL,
    released_at  TIMESTAMPTZ,
    PRIMARY KEY (shop_id, day)
);
CREATE INDEX ix_whatsapp_salon_holds_open ON whatsapp_salon_holds (held_at) WHERE released_at IS NULL;
