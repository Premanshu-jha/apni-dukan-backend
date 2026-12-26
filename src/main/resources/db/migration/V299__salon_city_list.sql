SET LOCAL lock_timeout = '3s';

-- Every live salon of a city, nearest first, however many there are (GET /salons/list, CityListReads): one short row for each
-- live salon, made from shops, salon_services and the rest by salon_list_refresh. The database walks the first index outward
-- from the customer and stops after a page; it never sorts a city. Measured with 500,000 salons: README, "The city list".
--
-- Paused, lapsed and test salons are in it: those are read live, so a pause works at once. The price group is no part of an
-- index, so another number of groups or a new filter needs none.
CREATE TABLE salon_list (
    shop_id      UUID                    PRIMARY KEY,   -- no key to shops, as salon_versions: written at commit, after everything
    city_id      INTEGER,                               -- NULL only until R__Salon_city_list ran
    location     geography(Point, 4326)  NOT NULL,
    price_group  SMALLINT,
    category     VARCHAR(20),
    brand_id     UUID,                                  -- only a brand our team approved
    women_staff  BOOLEAN                 NOT NULL DEFAULT false,   -- "a woman can serve you": nothing writes it yet
    words        TEXT                    NOT NULL,      -- each on its own line, in small letters: the name, then its bookable services
    icons        TEXT[]                  NOT NULL       -- the pictures of those services
);
CREATE INDEX ix_salon_list_city_location ON salon_list USING gist (city_id, location);
CREATE INDEX ix_salon_list_location ON salon_list USING gist (location);

-- The words in them, for spelling slips. Not unique on purpose: two salons adding the same new word at once would wait for each
-- other, and two such salons in two transactions could deadlock. A word twice changes nothing.
CREATE TABLE salon_list_words (
    word  TEXT NOT NULL
);
CREATE INDEX ix_salon_list_words_word ON salon_list_words (word);
CREATE INDEX ix_salon_list_words_near ON salon_list_words USING gin (word gin_trgm_ops);

-- A salon's row as it must be now; none for one that isn't live. Bookable: as in ShopDirectoryService, a service is one that
-- an active barber with weekly hours does.
CREATE FUNCTION salon_list_made(shop UUID) RETURNS SETOF salon_list LANGUAGE sql STABLE AS $$
    SELECT s.id, salon_city(s.pincode, s.location), s.location,
        (SELECT g.price_group FROM salon_price_groups g WHERE g.shop_id = s.id),
        s.category, CASE WHEN s.level IN ('CITY_BRAND', 'BIG_BRAND') THEN s.brand_id END, false,
        E'\n' || replace(lower(s.name), E'\n', ' ') || E'\n' || COALESCE(v.names, ''), COALESCE(v.icons, '{}')
    FROM shops s LEFT JOIN LATERAL (
        SELECT string_agg(replace(lower(x.name), E'\n', ' ') || E'\n', '' ORDER BY x.sort_order, x.id) AS names,
            array_agg(DISTINCT x.icon::text ORDER BY x.icon::text) FILTER (WHERE x.icon IS NOT NULL) AS icons
        FROM salon_services x
        WHERE x.shop_id = s.id AND x.active AND x.id IN (
            SELECT k.service_id FROM salon_staff st JOIN staff_services k ON k.staff_id = st.id
            WHERE st.shop_id = s.id AND st.active
                AND EXISTS (SELECT 1 FROM staff_hours h WHERE h.staff_id = st.id))
    ) v ON true
    WHERE s.id = shop AND s.type = 'SALON' AND s.status = 'APPROVED';
$$;

-- Makes the salon's row anew. The lock comes before anything is read: of two changes at once, the second reads what the first
-- wrote. (READ COMMITTED: each statement below sees what is committed when it starts.) women_staff is left as it is.
CREATE FUNCTION salon_list_refresh(shop UUID) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    r salon_list;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended(shop::text, 299));
    SELECT * INTO r FROM salon_list_made(shop);
    IF r.shop_id IS NULL THEN
        DELETE FROM salon_list WHERE shop_id = shop;
        RETURN;
    END IF;
    INSERT INTO salon_list AS l (shop_id, city_id, location, price_group, category, brand_id, words, icons)
    VALUES (r.shop_id, r.city_id, r.location, r.price_group, r.category, r.brand_id, r.words, r.icons)
    ON CONFLICT (shop_id) DO UPDATE SET city_id = EXCLUDED.city_id, location = EXCLUDED.location,
        price_group = EXCLUDED.price_group, category = EXCLUDED.category, brand_id = EXCLUDED.brand_id,
        words = EXCLUDED.words, icons = EXCLUDED.icons
    WHERE (l.city_id, l.location, l.price_group, l.category, l.brand_id, l.words, l.icons) IS DISTINCT FROM
        (EXCLUDED.city_id, EXCLUDED.location, EXCLUDED.price_group, EXCLUDED.category, EXCLUDED.brand_id, EXCLUDED.words,
         EXCLUDED.icons);
    IF FOUND THEN
        -- From 3 letters: a word typed with 4 may be one letter longer than the right one
        INSERT INTO salon_list_words (word)
        SELECT DISTINCT w.word FROM regexp_split_to_table(r.words, '[[:space:][:punct:]]+') AS w(word)
        WHERE char_length(w.word) >= 3 AND NOT EXISTS (SELECT 1 FROM salon_list_words had WHERE had.word = w.word);
    END IF;
END $$;

-- The rows that differ from what they must be, among the next `most` salons after this id: for the nightly compare. One
-- statement, one snapshot: a row changes in the same transaction as what it is made from, so a difference is a real one.
CREATE FUNCTION salon_list_compare(after UUID, most INTEGER) RETURNS TABLE (shop_id UUID, wrong BOOLEAN) LANGUAGE sql STABLE AS $$
    SELECT d.id, (m.shop_id IS NULL) <> (l.shop_id IS NULL)
        OR (m.city_id, m.location, m.price_group, m.category, m.brand_id, m.words, m.icons) IS DISTINCT FROM
           (l.city_id, l.location, l.price_group, l.category, l.brand_id, l.words, l.icons)
    FROM (SELECT b.id FROM (
            (SELECT s.id FROM shops s WHERE s.id > after AND s.type = 'SALON' ORDER BY s.id LIMIT most)
            UNION
            (SELECT x.shop_id FROM salon_list x WHERE x.shop_id > after ORDER BY x.shop_id LIMIT most)) b
          ORDER BY b.id LIMIT most) d
    LEFT JOIN salon_list l ON l.shop_id = d.id
    LEFT JOIN LATERAL salon_list_made(d.id) m ON true
    ORDER BY d.id;
$$;

-- Makes the rows of the next `most` salons after this id; the last id, or NULL when there are none left. For
-- R__Salon_city_list, a transaction for each call.
CREATE FUNCTION salon_list_fill(after UUID, most INTEGER) RETURNS UUID LANGUAGE plpgsql AS $$
DECLARE
    s UUID;
    last UUID;
BEGIN
    FOR s IN SELECT id FROM shops WHERE id > after AND type = 'SALON' ORDER BY id LIMIT most LOOP
        PERFORM salon_list_refresh(s);
        last := s;
    END LOOP;
    RETURN last;
END $$;
