-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Salon level and brands (docs/round-2026-12/api.md, part 5). Null until the owner picks one: every salon from before, every
-- kirana, and one registered from an older app. Nullable columns without a default: no rewrite.
--
-- level: what customers see and filter by. level_requested: a brand level the owner asked for, waiting for our team.
-- brand_name, branch_name: the owner's words for it, for our team. brand_id: the brand our team linked; customers see that
-- brand's name, never the owner's words for it.
CREATE TABLE brands (
    id          UUID          PRIMARY KEY,
    name        VARCHAR(60)   NOT NULL,
    name_key    VARCHAR(60)   NOT NULL UNIQUE,  -- the name in small letters with single spaces: one row per brand
    created_by  UUID,
    created_at  TIMESTAMPTZ   NOT NULL
);

ALTER TABLE shops ADD COLUMN level VARCHAR(20);
ALTER TABLE shops ADD COLUMN level_requested VARCHAR(20);
ALTER TABLE shops ADD COLUMN brand_name VARCHAR(60);
ALTER TABLE shops ADD COLUMN branch_name VARCHAR(60);
ALTER TABLE shops ADD COLUMN brand_id UUID;
-- The front photo customers see while a newer one waits for our team; null: shop_photo_file_id (every shop from before).
ALTER TABLE shops ADD COLUMN shown_photo_file_id UUID;
-- Added without reading the table; V265 validates them
ALTER TABLE shops ADD CONSTRAINT fk_shops_brand FOREIGN KEY (brand_id) REFERENCES brands (id) NOT VALID;
ALTER TABLE shops ADD CONSTRAINT ck_shops_level
    CHECK (level IN ('NEIGHBOURHOOD', 'PREMIUM', 'CITY_BRAND', 'BIG_BRAND')) NOT VALID;
ALTER TABLE shops ADD CONSTRAINT ck_shops_level_requested
    CHECK (level_requested IN ('CITY_BRAND', 'BIG_BRAND')) NOT VALID;

-- The approver said the owner's photo is the same person as on our call or video (an APPROVED row); null: not asked.
ALTER TABLE shop_events ADD COLUMN owner_checked BOOLEAN;
