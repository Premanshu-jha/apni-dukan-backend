-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- What kind of salon it is and how many people work there, as the owner says (docs/round-2026-12/api.md, part 5). Null
-- until he picks one: every salon from before, every kirana, and one registered from an older app. Columns without a
-- default (no rewrite); the checks are added NOT VALID and validated in V255. The list is filtered by category among
-- the salons already found by place, so it needs no index of its own.
ALTER TABLE shops ADD COLUMN category VARCHAR(20);
ALTER TABLE shops ADD COLUMN staff_count VARCHAR(20);
ALTER TABLE shops ADD CONSTRAINT ck_shops_category
    CHECK (category IN ('MENS_SALON', 'BEAUTY_PARLOUR', 'UNISEX_SALON', 'SPA_WELLNESS', 'OTHER')) NOT VALID;
ALTER TABLE shops ADD CONSTRAINT ck_shops_staff_count
    CHECK (staff_count IN ('FROM_1_TO_2', 'FROM_3_TO_5', 'FROM_6_TO_10', 'OVER_10')) NOT VALID;
ALTER TABLE shops_aud ADD COLUMN category VARCHAR(20);
ALTER TABLE shops_aud ADD COLUMN staff_count VARCHAR(20);
