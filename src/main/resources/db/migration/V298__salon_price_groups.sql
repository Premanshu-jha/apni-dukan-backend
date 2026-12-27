-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- ============ 1. Which city a pincode is in ============
--
-- One place for it: the salon list, the price ranges and the customer's city all read it. A place is a city of
-- india_cities, else a district (as the Leads page's PincodeDirectory says: the smallest city a district is part of, so
-- Gurugram is not Delhi NCR). Filled by R__Salon_city_list, which runs after R__India_places and again when that data changes.
CREATE TABLE list_cities (
    id     INTEGER      PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    kind   VARCHAR(10)  NOT NULL CHECK (kind IN ('CITY', 'DISTRICT')),
    name   VARCHAR(80)  NOT NULL,
    state  VARCHAR(80)  NOT NULL,
    UNIQUE (kind, name, state)
);

CREATE TABLE city_pincodes (
    pincode   VARCHAR(6)              PRIMARY KEY,
    city_id   INTEGER                 NOT NULL REFERENCES list_cities (id),
    location  geography(Point, 4326)            -- NULL: India Post's point is missing or doubtful, never used to place a salon
);
CREATE INDEX ix_city_pincodes_city ON city_pincodes (city_id);
CREATE INDEX ix_city_pincodes_location ON city_pincodes USING gist (location) WHERE location IS NOT NULL;

-- A salon's city: its pincode's; for a pincode nobody knows, the nearest known one's, so no salon silently disappears.
-- NULL only while city_pincodes is empty.
CREATE FUNCTION salon_city(its_pincode VARCHAR, its_location geography) RETURNS INTEGER LANGUAGE sql STABLE AS $$
    SELECT COALESCE((SELECT p.city_id FROM city_pincodes p WHERE p.pincode = its_pincode),
        (SELECT p.city_id FROM city_pincodes p WHERE p.location IS NOT NULL ORDER BY p.location <-> its_location LIMIT 1));
$$;

-- ============ 2. Price groups: worked out from the salon's own list prices (PriceGroupRule) ============
--
-- Where each group starts, for each common service (CommonService): below mid_from_paise is the first group, from
-- higher_from_paise the third. city_id NULL: everywhere without its own row. Data, so it changes without a release: a salon
-- that a change moves gets its 30 days like after a new price.
CREATE TABLE price_group_ranges (
    city_id            INTEGER      REFERENCES list_cities (id),
    service            VARCHAR(20)  NOT NULL,
    mid_from_paise     BIGINT       NOT NULL CHECK (mid_from_paise > 0),
    higher_from_paise  BIGINT       NOT NULL,
    changed_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CHECK (higher_from_paise > mid_from_paise)
);
CREATE UNIQUE INDEX ux_price_group_ranges ON price_group_ranges (COALESCE(city_id, 0), service);

-- Hyderabad's, for every city until it has its own (plan-profile-padma.md, section 9)
INSERT INTO price_group_ranges (city_id, service, mid_from_paise, higher_from_paise) VALUES
    (NULL, 'MENS_HAIRCUT', 20000, 50000),
    (NULL, 'WOMENS_HAIRCUT', 40000, 100000),
    (NULL, 'BEARD_TRIM', 15000, 25000),
    (NULL, 'THREADING', 5000, 10000),
    (NULL, 'CLEAN_UP', 50000, 100000),
    (NULL, 'FACIAL', 100000, 250000),
    (NULL, 'MASSAGE', 150000, 300000);

-- A live salon's group: 1, 2, 3 (PriceGroup), or NULL without one. No fixed check on the numbers: their names and how many
-- there are come from the code. Written by SalonPriceGroups only.
-- This table and the next have no key to shops: a price is saved under the salon's price lock, and a key's check would then wait
-- for whoever holds the shop's row (an approval), who waits for that lock.
CREATE TABLE salon_price_groups (
    shop_id        UUID         PRIMARY KEY,
    price_group    SMALLINT,
    follows_until  TIMESTAMPTZ  NOT NULL,   -- it follows the prices at once until then: 7 days from when it was first worked out
    moving         BOOLEAN      NOT NULL DEFAULT false,   -- the prices give another group, next_group, since next_since
    next_group     SMALLINT,
    next_since     TIMESTAMPTZ,
    held           BOOLEAN      NOT NULL DEFAULT false,   -- our team set it, though the prices give held_against
    held_against   SMALLINT,
    level_card     BOOLEAN      NOT NULL DEFAULT false,   -- the owner chose a level before and wasn't told yet that levels are gone
    checked_at     TIMESTAMPTZ  NOT NULL,
    CHECK (moving = (next_since IS NOT NULL)),
    CHECK (moving OR next_group IS NULL),
    CHECK (held OR held_against IS NULL)
);
CREATE INDEX ix_salon_price_groups_next ON salon_price_groups (next_since) WHERE moving;

-- What happened to it, and who did it: FIRST, FOLLOWED (in the 7 days), MOVED (after the 30), CORRECTED (our team: by, reason)
CREATE TABLE salon_price_group_events (
    id          BIGINT        PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    shop_id     UUID          NOT NULL,
    kind        VARCHAR(10)   NOT NULL CHECK (kind IN ('FIRST', 'FOLLOWED', 'MOVED', 'CORRECTED')),
    from_group  SMALLINT,
    to_group    SMALLINT,
    by_user     UUID          REFERENCES users (id),
    reason      VARCHAR(300),
    at          TIMESTAMPTZ   NOT NULL,
    CHECK ((kind = 'CORRECTED') = (by_user IS NOT NULL))
);
CREATE INDEX ix_salon_price_group_events_shop ON salon_price_group_events (shop_id, id);

-- "Is this wrong? Tell us": the owner's words, one waiting for each salon, and what our team decided
CREATE TABLE salon_price_group_notes (
    id          UUID          PRIMARY KEY,
    shop_id     UUID          NOT NULL REFERENCES shops (id),
    words       VARCHAR(500)  NOT NULL,
    by_user     UUID          NOT NULL REFERENCES users (id),
    at          TIMESTAMPTZ   NOT NULL,
    answer      VARCHAR(10)   CHECK (answer IN ('RIGHT', 'CORRECTED')),
    reason      VARCHAR(300),
    decided_by  UUID          REFERENCES users (id),
    decided_at  TIMESTAMPTZ,
    CHECK ((answer IS NULL) = (decided_at IS NULL)),
    CHECK ((answer IS NULL) = (decided_by IS NULL))
);
CREATE UNIQUE INDEX ux_salon_price_group_notes_open ON salon_price_group_notes (shop_id) WHERE answer IS NULL;
CREATE INDEX ix_salon_price_group_notes_open ON salon_price_group_notes (at, id) WHERE answer IS NULL;
CREATE INDEX ix_salon_price_group_notes_shop ON salon_price_group_notes (shop_id, at);

-- Our team thinks a price is typed wrong. Only the owner's yes changes it (design-direction-changes-1.md, item 11).
CREATE TABLE salon_price_suggestions (
    id            UUID         PRIMARY KEY,
    shop_id       UUID         NOT NULL REFERENCES shops (id),
    service_id    UUID         NOT NULL REFERENCES salon_services (id),
    old_paise     BIGINT       NOT NULL,             -- the price then: once it is another one, there is nothing to ask
    new_paise     BIGINT       NOT NULL CHECK (new_paise BETWEEN 1 AND 10000000 AND new_paise <> old_paise),
    suggested_by  UUID         NOT NULL REFERENCES users (id),
    suggested_at  TIMESTAMPTZ  NOT NULL,
    answer        VARCHAR(10)  CHECK (answer IN ('YES', 'NO', 'REPLACED')),   -- REPLACED: a newer one took its place
    answered_by   UUID         REFERENCES users (id),
    answered_at   TIMESTAMPTZ,
    CHECK ((answer IS NULL) = (answered_at IS NULL))
);
CREATE UNIQUE INDEX ux_salon_price_suggestions_open ON salon_price_suggestions (service_id) WHERE answer IS NULL;
CREATE INDEX ix_salon_price_suggestions_shop ON salon_price_suggestions (shop_id, suggested_at);
