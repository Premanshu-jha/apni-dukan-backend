-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "Stop messages from this salon": its come-back reminders, birthday wishes and offers, for one person. Kept in the
-- table that already held who stopped only a salon's offers (V37), so a row still means "no offers from this salon"
-- to every statement written before, and to an older server during the deploy.
--
--   stopped_at      since when all of them are stopped; NULL: only the offers
--   offers_stopped  the offers were stopped on their own (every row from before, and "Offer messages" off). "Start
--                   again" leaves exactly that; false: the row is only there for the stop, and goes with it
--
-- Two columns with a constant default and a check on a small table: no row is rewritten, a moment's lock.
ALTER TABLE salon_offer_mutes ADD COLUMN stopped_at TIMESTAMPTZ;
ALTER TABLE salon_offer_mutes ADD COLUMN offers_stopped BOOLEAN NOT NULL DEFAULT true;
ALTER TABLE salon_offer_mutes ADD CONSTRAINT ck_salon_offer_mutes_something
    CHECK (offers_stopped OR stopped_at IS NOT NULL);
