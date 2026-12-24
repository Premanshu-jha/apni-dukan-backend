-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A third kind of card, NEW_PEOPLE: the salon's ad for people near it who haven't booked it. Made, checked and taken off as
-- the other two, but it goes with no message: people near it get it in turn (SalonAds).
--
--   services  the services whose prices the card shows, in his order; the prices are never here, they are read when it is shown
ALTER TABLE salon_cards
    DROP CONSTRAINT ck_salon_cards_kind,
    ADD CONSTRAINT ck_salon_cards_kind CHECK (kind IN ('NEXT_VISIT', 'BIRTHDAY', 'NEW_PEOPLE')),
    ADD COLUMN services UUID[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT ck_salon_cards_services CHECK (cardinality(services) <= 3
        AND (kind = 'NEW_PEOPLE' OR cardinality(services) = 0));

-- One row a person and salon whose ad was on their screen: what decides whose turn it is for them, and the owner's totals.
-- Nothing else about the person, and no place. Goes 90 days after the ad was last seen, with the account, or with the salon.
--
--   card_id         the version seen last (no key: that goes earlier)
--   shown_at        the first time on the last day (India's) it was seen
--   seen_before_at  the same of the day before that: a page of "See all" read before today's still knows its order
--   opened_at, link_at, called_at   the last time each
--
-- No key to shops: every person who sees an ad would lock the same salon's row for it.
CREATE TABLE salon_ad_seen (
    user_id         UUID         NOT NULL REFERENCES users (id),
    shop_id         UUID         NOT NULL,
    card_id         UUID         NOT NULL,
    shown_at        TIMESTAMPTZ  NOT NULL,
    seen_before_at  TIMESTAMPTZ,
    opened_at       TIMESTAMPTZ,
    link_at         TIMESTAMPTZ,
    called_at       TIMESTAMPTZ,
    PRIMARY KEY (user_id, shop_id),
    CONSTRAINT ck_salon_ad_seen_order CHECK ((link_at IS NULL OR opened_at IS NOT NULL)
        AND (called_at IS NULL OR opened_at IS NOT NULL))
);
-- The owner's totals, and the clean-up salon by salon
CREATE INDEX ix_salon_ad_seen_shop ON salon_ad_seen (shop_id, shown_at);

-- "Don't show me this ad": none of this salon's, until the person undoes it, deletes the account, or the salon closes.
CREATE TABLE salon_ad_hides (
    user_id    UUID         NOT NULL REFERENCES users (id),
    shop_id    UUID         NOT NULL REFERENCES shops (id),
    hidden_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (user_id, shop_id)
);
CREATE INDEX ix_salon_ad_hides_shop ON salon_ad_hides (shop_id);
