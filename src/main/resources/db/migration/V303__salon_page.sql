-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- ============ 1. What an owner tells customers of his salon ("Your salon's page") ============
--
-- All of it optional, in every plan, and it never moves a salon in the list. One row for each salon whose owner said something.
-- Every save is under the salon's calendar lock (AppointmentStore.lockSalonCalendar), as a change of its services and staff is.
--
--   ready_line    "what we stand for", one of the ready lines: its code, the apps have the words
--   own_words     or the owner's own, found fine
--   next_words    his own words waiting for their check, or refused; what customers see goes on meanwhile
--   next_check    the check they wait for (salon_page_checks); an answer of another one changes nothing
--   next_refused  why they were refused (CardRefusal); NULL while they wait
--   known_for     up to 3 of its services, in his order; one it doesn't offer any more is never shown
--   ticks         "good to know" (GoodToKnow)
--   women_*       salon_women_staff says who; hidden while our team looks at a complaint, stopped once we took it off
--   women_off     who was switched off last, when nobody was left after that
CREATE TABLE salon_pages (
    shop_id          UUID          PRIMARY KEY REFERENCES shops (id),
    ready_line       VARCHAR(20),
    own_words        VARCHAR(80),
    next_words       VARCHAR(80),
    next_check       UUID,
    next_refused     VARCHAR(20),
    known_for        UUID[]        NOT NULL DEFAULT '{}',
    ticks            VARCHAR(20)[] NOT NULL DEFAULT '{}',
    landmark         VARCHAR(60),
    women_hidden_at  TIMESTAMPTZ,
    women_complaint  VARCHAR(500),
    women_reply      VARCHAR(500),
    women_replied_at TIMESTAMPTZ,
    women_stopped    BOOLEAN       NOT NULL DEFAULT false,
    women_off        UUID,
    version          BIGINT        NOT NULL DEFAULT 0,
    updated_by       UUID          NOT NULL REFERENCES users (id),
    updated_at       TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_salon_pages_line CHECK (ready_line IS NULL OR own_words IS NULL),
    CONSTRAINT ck_salon_pages_next CHECK ((next_words IS NULL) = (next_check IS NULL) AND (next_words IS NOT NULL OR next_refused IS NULL)),
    CONSTRAINT ck_salon_pages_known_for CHECK (cardinality(known_for) <= 3),
    CONSTRAINT ck_salon_pages_women CHECK (women_hidden_at IS NOT NULL OR (women_complaint IS NULL AND women_reply IS NULL))
);

CREATE INDEX ix_salon_pages_women ON salon_pages (women_hidden_at) WHERE women_hidden_at IS NOT NULL OR women_stopped;

-- "A woman can serve you": who of the staff, each with the yes the owner says she gave to customers seeing it. A row goes when
-- she is switched off or removed, or he takes it back.
CREATE TABLE salon_women_staff (
    staff_id     UUID         PRIMARY KEY REFERENCES salon_staff (id),
    shop_id      UUID         NOT NULL REFERENCES shops (id),
    said_yes_at  TIMESTAMPTZ  NOT NULL,
    told_by      UUID         NOT NULL REFERENCES users (id)
);
CREATE INDEX ix_salon_women_staff_shop ON salon_women_staff (shop_id);

-- What our team decided on a salon's page, and who: kept with the salon.
CREATE TABLE salon_page_decisions (
    id        BIGINT        PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    shop_id   UUID          NOT NULL REFERENCES shops (id),
    about     VARCHAR(10)   NOT NULL,     -- WOMEN, WORDS, PHOTO, NUMBER, PRICES
    item      UUID,                       -- the photo or the check
    decision  VARCHAR(20)   NOT NULL,
    by_user   UUID          NOT NULL REFERENCES users (id),
    note      VARCHAR(500),
    at        TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_salon_page_decisions_shop ON salon_page_decisions (shop_id, id);

-- ============ 2. The check of own words and work photos (PageCheckJob), by the same rules as own cards' (V291) ============
--
-- Holds no picture and no words, only their fingerprints. photo NULL: it is about salon_pages.next_words; else the work photo. The
-- columns mean what they mean in salon_card_checks.
CREATE TABLE salon_page_checks (
    id            UUID          PRIMARY KEY,
    shop_id       UUID          NOT NULL REFERENCES shops (id),
    owner_id      UUID          NOT NULL REFERENCES users (id),
    photo         UUID,
    words_print   VARCHAR(64),
    state         VARCHAR(10)   NOT NULL,
    why_person    VARCHAR(10),
    second        BOOLEAN       NOT NULL DEFAULT false,
    doubt         BOOLEAN       NOT NULL DEFAULT false,
    tries         INTEGER       NOT NULL DEFAULT 0,
    begun         INTEGER       NOT NULL DEFAULT 0,
    failures      INTEGER       NOT NULL DEFAULT 0,
    unusable      INTEGER       NOT NULL DEFAULT 0,
    ready_at      TIMESTAMPTZ,
    due_at        TIMESTAMPTZ   NOT NULL,
    created_at    TIMESTAMPTZ   NOT NULL,
    person_since  TIMESTAMPTZ,
    asked_at      TIMESTAMPTZ,
    reply         VARCHAR(500),
    reason        VARCHAR(20),
    counts        BOOLEAN       NOT NULL DEFAULT false,
    decided_at    TIMESTAMPTZ,
    decided_by    VARCHAR(10),
    decided_user  UUID,
    CONSTRAINT ck_salon_page_checks_state CHECK (state IN ('WAITING', 'PERSON', 'PASSED', 'REFUSED', 'DROPPED')),
    CONSTRAINT ck_salon_page_checks_what CHECK ((photo IS NULL) <> (words_print IS NULL)),
    CONSTRAINT ck_salon_page_checks_person CHECK (state <> 'PERSON' OR (why_person IS NOT NULL AND person_since IS NOT NULL)),
    CONSTRAINT ck_salon_page_checks_refused CHECK (state <> 'REFUSED' OR reason IS NOT NULL)
);
CREATE INDEX ix_salon_page_checks_due ON salon_page_checks (due_at) WHERE state = 'WAITING';
CREATE INDEX ix_salon_page_checks_person ON salon_page_checks (person_since) WHERE state = 'PERSON';
CREATE INDEX ix_salon_page_checks_shop ON salon_page_checks (shop_id, created_at);
CREATE INDEX ix_salon_page_checks_owner ON salon_page_checks (owner_id, created_at);
CREATE INDEX ix_salon_page_checks_created ON salon_page_checks (created_at);
CREATE INDEX ix_salon_page_checks_counting ON salon_page_checks (decided_at) WHERE counts AND state IN ('REFUSED', 'PERSON');

-- ============ 3. Every change moves the salon's setup_version: each server's copy of it, and its row in the list ============
CREATE TRIGGER tr_salon_pages_versions_ins AFTER INSERT ON salon_pages REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE TRIGGER tr_salon_pages_versions_upd AFTER UPDATE ON salon_pages REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE TRIGGER tr_salon_pages_versions_del AFTER DELETE ON salon_pages REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_old('true');
CREATE CONSTRAINT TRIGGER tr_salon_pages_versions_flush AFTER INSERT OR UPDATE OR DELETE ON salon_pages
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION salon_versions_flush();
CREATE TRIGGER tr_salon_women_staff_versions_ins AFTER INSERT ON salon_women_staff REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE TRIGGER tr_salon_women_staff_versions_del AFTER DELETE ON salon_women_staff REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_old('true');
CREATE CONSTRAINT TRIGGER tr_salon_women_staff_versions_flush AFTER INSERT OR UPDATE OR DELETE ON salon_women_staff
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION salon_versions_flush();

-- ============ 4. The list's "women staff": told, not hidden, and one of them can be booked now ============
CREATE OR REPLACE FUNCTION salon_list_made(shop UUID) RETURNS SETOF salon_list LANGUAGE sql STABLE AS $$
    SELECT s.id, salon_city(s.pincode, s.location), s.location,
        (SELECT g.price_group FROM salon_price_groups g WHERE g.shop_id = s.id),
        s.category, CASE WHEN s.level IN ('CITY_BRAND', 'BIG_BRAND') THEN s.brand_id END,
        EXISTS (SELECT 1 FROM salon_women_staff w JOIN salon_staff st ON st.id = w.staff_id
            JOIN salon_pages p ON p.shop_id = w.shop_id
            WHERE w.shop_id = s.id AND st.active AND p.women_hidden_at IS NULL AND NOT p.women_stopped
                AND EXISTS (SELECT 1 FROM staff_hours h WHERE h.staff_id = st.id)
                AND EXISTS (SELECT 1 FROM staff_services k JOIN salon_services x ON x.id = k.service_id
                    WHERE k.staff_id = st.id AND x.active)),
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

-- As V299's, with women_staff
CREATE OR REPLACE FUNCTION salon_list_refresh(shop UUID) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    r salon_list;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended(shop::text, 299));
    SELECT * INTO r FROM salon_list_made(shop);
    IF r.shop_id IS NULL THEN
        DELETE FROM salon_list WHERE shop_id = shop;
        RETURN;
    END IF;
    INSERT INTO salon_list AS l (shop_id, city_id, location, price_group, category, brand_id, women_staff, words, icons)
    VALUES (r.shop_id, r.city_id, r.location, r.price_group, r.category, r.brand_id, r.women_staff, r.words, r.icons)
    ON CONFLICT (shop_id) DO UPDATE SET city_id = EXCLUDED.city_id, location = EXCLUDED.location,
        price_group = EXCLUDED.price_group, category = EXCLUDED.category, brand_id = EXCLUDED.brand_id,
        women_staff = EXCLUDED.women_staff, words = EXCLUDED.words, icons = EXCLUDED.icons
    WHERE (l.city_id, l.location, l.price_group, l.category, l.brand_id, l.women_staff, l.words, l.icons) IS DISTINCT FROM
        (EXCLUDED.city_id, EXCLUDED.location, EXCLUDED.price_group, EXCLUDED.category, EXCLUDED.brand_id, EXCLUDED.women_staff,
         EXCLUDED.words, EXCLUDED.icons);
    IF FOUND THEN
        INSERT INTO salon_list_words (word)
        SELECT DISTINCT w.word FROM regexp_split_to_table(r.words, '[[:space:][:punct:]]+') AS w(word)
        WHERE char_length(w.word) >= 3 AND NOT EXISTS (SELECT 1 FROM salon_list_words had WHERE had.word = w.word);
    END IF;
END $$;

CREATE OR REPLACE FUNCTION salon_list_compare(after UUID, most INTEGER) RETURNS TABLE (shop_id UUID, wrong BOOLEAN) LANGUAGE sql STABLE AS $$
    SELECT d.id, (m.shop_id IS NULL) <> (l.shop_id IS NULL)
        OR (m.city_id, m.location, m.price_group, m.category, m.brand_id, m.women_staff, m.words, m.icons) IS DISTINCT FROM
           (l.city_id, l.location, l.price_group, l.category, l.brand_id, l.women_staff, l.words, l.icons)
    FROM (SELECT b.id FROM (
            (SELECT s.id FROM shops s WHERE s.id > after AND s.type = 'SALON' ORDER BY s.id LIMIT most)
            UNION
            (SELECT x.shop_id FROM salon_list x WHERE x.shop_id > after ORDER BY x.shop_id LIMIT most)) b
          ORDER BY b.id LIMIT most) d
    LEFT JOIN salon_list l ON l.shop_id = d.id
    LEFT JOIN LATERAL salon_list_made(d.id) m ON true
    ORDER BY d.id;
$$;
COMMENT ON COLUMN salon_list.women_staff IS 'a woman can serve you: salon_women_staff, not hidden, and she can be booked';
