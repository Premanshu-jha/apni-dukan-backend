-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Each service's prices in an offer, fixed in rupees when the offer is published, with the lowest price it was offered
-- at in the 30 days before (the Consumer Protection (E-Commerce) Rules want that one shown beside a price cut from
-- 1 January 2027). Written once and never changed. Offers from before this migration that still run or are to come are
-- filled once by OfferPricesJob, with the same sum as a new offer's (LowestPrice); ended ones never get rows.
--
-- As in V37: the new table first, then the short locks on the existing ones, just before the commit.
CREATE TABLE salon_offer_prices (
    offer_id            UUID     NOT NULL,            -- salon_offers (key added below)
    service_id          UUID     NOT NULL,            -- salon_services (key added below)
    list_price_paise    BIGINT   NOT NULL CHECK (list_price_paise >= 0),    -- when it was published
    offer_price_paise   BIGINT   NOT NULL CHECK (offer_price_paise >= 0),
    price_is_from       BOOLEAN  NOT NULL,
    lowest_price_paise  BIGINT   CHECK (lowest_price_paise >= 0),           -- NULL: never offered before the offer
    lowest_is_from      BOOLEAN  NOT NULL,
    full_30_days        BOOLEAN  NOT NULL,            -- false: offered for less than 30 days before the offer
    PRIMARY KEY (offer_id, service_id),
    CONSTRAINT ck_salon_offer_prices_cut CHECK (offer_price_paise <= list_price_paise),
    CONSTRAINT ck_salon_offer_prices_lowest CHECK (lowest_price_paise IS NOT NULL
        OR NOT (lowest_is_from OR full_30_days))
);

-- The new table is empty, so its keys are checked at once; each waits (at most 3 s) for writes in progress
ALTER TABLE salon_offer_prices ADD CONSTRAINT fk_salon_offer_prices_service
    FOREIGN KEY (service_id) REFERENCES salon_services (id);
ALTER TABLE salon_offer_prices ADD CONSTRAINT fk_salon_offer_prices_offer
    FOREIGN KEY (offer_id) REFERENCES salon_offers (id);

-- When the offer's prices were fixed: when it was published, or later for one from before this migration (until then
-- its prices moved with the list prices). NULL: not fixed. Setting it moves the salon's setup_version (V37's trigger),
-- so every server reads the fixed prices.
ALTER TABLE salon_offers ADD COLUMN prices_fixed_at TIMESTAMPTZ;

-- The offers OfferPricesJob still has to fix (a small table: built in a moment)
CREATE INDEX ix_salon_offers_unfixed ON salon_offers (ends_on) WHERE prices_fixed_at IS NULL AND ended_at IS NULL;
