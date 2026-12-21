-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A day count whose number was deleted within its 24 hours (support's delete, a salon's closing, an account's deletion):
-- Meta still counts that person, so the slot stays, without the number, until 24 hours after it was counted
-- (Siddharth's L5). Counted with whatsapp_day_people; gone after 25 hours.
CREATE TABLE whatsapp_day_slots (
    id          BIGSERIAL    PRIMARY KEY,
    counted_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_whatsapp_day_slots_counted ON whatsapp_day_slots (counted_at);
