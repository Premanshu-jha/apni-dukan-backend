SET LOCAL lock_timeout = '3s';

-- Whether an approved salon is on Google Maps (SalonGoogleListingJob asks Google Places once, and once more a week
-- later when it wasn't): its owner is told "Get found on Google Maps too" only when Google clearly has no such salon
-- near its pin. One row per salon once it was checked.
CREATE TABLE salon_google_listing (
    shop_id        UUID        PRIMARY KEY REFERENCES shops (id),
    -- FOUND: on Google; MISSING: no such salon near its pin; UNSURE: can't tell (nothing is said);
    -- ERROR: Google couldn't answer (asked again the next day, at most 5 times)
    status         VARCHAR(8)  NOT NULL CHECK (status IN ('FOUND', 'MISSING', 'UNSURE', 'ERROR')),
    checks         SMALLINT    NOT NULL,
    checked_at     TIMESTAMPTZ NOT NULL,
    -- When to ask Google again (null: never)
    next_check_at  TIMESTAMPTZ,
    -- The owner was told (and, a week later, reminded once)
    told_at        TIMESTAMPTZ,
    reminded_at    TIMESTAMPTZ,
    -- The owner tapped "I've added it" or "Not now": the card is gone for good
    answered_at    TIMESTAMPTZ,
    answer         VARCHAR(8)  CHECK (answer IN ('ADDED', 'NOT_NOW'))
);
-- The job's next checks, soonest first
CREATE INDEX ix_salon_google_listing_next ON salon_google_listing (next_check_at) WHERE next_check_at IS NOT NULL;
