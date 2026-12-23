-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Public copies of the photos customers see of a live salon, for the salon web page (PublicPhotosJob): a copy lies in a
-- public store of its own, under a random name, and its link never runs out. The store of all other files stays closed.
--
--   object_key  its name in the public store; written down before the copy is made, so none is ever left behind there
--   put_at      when it was there; NULL: not yet
--
-- No key to files: a closed salon's files rows go first, and the copy still has to be deleted.
CREATE TABLE public_photos (
    file_id     UUID         PRIMARY KEY,
    shop_id     UUID         NOT NULL REFERENCES shops (id),
    object_key  VARCHAR(80)  NOT NULL UNIQUE,
    put_at      TIMESTAMPTZ
);
CREATE INDEX ix_public_photos_shop ON public_photos (shop_id);

-- Salons whose copies must be compared with the photos customers see now. Written by the triggers below in the same
-- transaction as the change, so no way of approving, changing, suspending or closing can miss it.
--
--   version   moves with every change: a change made while the job works on the salon is looked at again
--   attempts  tries since the last change; due_at: the next one
CREATE TABLE public_photo_checks (
    shop_id   UUID         PRIMARY KEY REFERENCES shops (id),
    version   BIGINT       NOT NULL DEFAULT 0,
    attempts  INTEGER      NOT NULL DEFAULT 0,
    due_at    TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_public_photo_checks_due ON public_photo_checks (due_at, shop_id);

CREATE FUNCTION public_photo_check(shop UUID) RETURNS void LANGUAGE sql AS $$
    INSERT INTO public_photo_checks AS c (shop_id, due_at) VALUES (shop, now())
    ON CONFLICT (shop_id) DO UPDATE SET version = c.version + 1, attempts = 0, due_at = EXCLUDED.due_at
$$;

CREATE FUNCTION public_photo_check_shop() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM public_photo_check(NEW.id);
    RETURN NULL;
END $$;

CREATE FUNCTION public_photo_check_photo() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        PERFORM public_photo_check(OLD.shop_id);
    ELSE
        PERFORM public_photo_check(NEW.shop_id);
    END IF;
    RETURN NULL;
END $$;

-- The salons live now (before the triggers: nothing is locked yet)
INSERT INTO public_photo_checks (shop_id, due_at)
SELECT id, now() FROM shops WHERE type = 'SALON' AND status = 'APPROVED';

-- The short link of a salon (clozest.in/s/k7m2q9x): 7 random letters and digits, without those that look alike (0 o 1 l).
-- 32 of them, so a byte picks each equally often; 34 thousand million codes, so they can't be counted or guessed through.
-- The backend makes a new shop's code itself (LinkCode); the default is for the shops already here and for an older
-- server during the deploy. The bytes are the last seven of a random UUID (the first ones hold its version).
CREATE FUNCTION new_link_code() RETURNS VARCHAR LANGUAGE sql VOLATILE AS $$
    SELECT string_agg(substr('23456789abcdefghijkmnpqrstuvwxyz', get_byte(r.bytes, 8 + i) % 32 + 1, 1), '')
    FROM (SELECT uuid_send(gen_random_uuid()) AS bytes) r, generate_series(1, 7) AS i
$$;

-- From here on, locks: shops is written once anew (each row gets its own code), a small table
ALTER TABLE shops ADD COLUMN link_code VARCHAR(7) NOT NULL DEFAULT new_link_code();
ALTER TABLE shops ADD CONSTRAINT uq_shops_link_code UNIQUE (link_code);

CREATE TRIGGER tr_shop_photos_public_put AFTER INSERT OR UPDATE ON shop_photos
    FOR EACH ROW WHEN (NEW.kind IN ('FRONT', 'INSIDE')) EXECUTE FUNCTION public_photo_check_photo();
CREATE TRIGGER tr_shop_photos_public_del AFTER DELETE ON shop_photos
    FOR EACH ROW WHEN (OLD.kind IN ('FRONT', 'INSIDE')) EXECUTE FUNCTION public_photo_check_photo();
CREATE TRIGGER tr_shops_public_photos AFTER UPDATE ON shops
    FOR EACH ROW WHEN (NEW.type = 'SALON' AND (OLD.status, OLD.shown_photo_file_id, OLD.shop_photo_file_id)
        IS DISTINCT FROM (NEW.status, NEW.shown_photo_file_id, NEW.shop_photo_file_id))
    EXECUTE FUNCTION public_photo_check_shop();
