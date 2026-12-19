-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A shop's photos one by one (docs/round-2026-12/api.md, part 5): the salon's inside photos, and what our team said of each
-- photo. The owner's and the front photo stay in shops too (older apps and every reader of them); a shop from before has no
-- rows here until a photo changes or our team decides.
--
-- in_use: the owner's photo now. shown: a person approved it (customers see an inside one). Both false: never kept. Shown and
-- no longer in use: it stays up until the one that replaced it is approved. from_camera: what the app said; null: it didn't.
-- VIDEO: only for from_camera.
CREATE TABLE shop_photos (
    shop_id      UUID          NOT NULL REFERENCES shops (id),
    kind         VARCHAR(10)   NOT NULL CHECK (kind IN ('OWNER', 'FRONT', 'INSIDE', 'VIDEO')),
    file_id      UUID          NOT NULL REFERENCES files (id),
    position     SMALLINT      NOT NULL DEFAULT 0,
    state        VARCHAR(10)   NOT NULL CHECK (state IN ('CHECKING', 'OK', 'SENT_BACK')),
    reasons      TEXT[],
    from_camera  BOOLEAN,
    in_use       BOOLEAN       NOT NULL,
    shown        BOOLEAN       NOT NULL DEFAULT false,
    added_at     TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (shop_id, kind, file_id)
);
-- Whether a file is some shop's photo, and the key to files
CREATE INDEX ix_shop_photos_file ON shop_photos (file_id);
