-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A salon's own line, added to its in-app come-back reminders (COME_BACK) and birthday wishes (BIRTHDAY), Grow and
-- Pro. Read when each message goes, so a change counts for every message not sent yet. One row per salon and kind.
CREATE TABLE salon_message_lines (
    shop_id     UUID          NOT NULL REFERENCES shops (id),
    kind        VARCHAR(10)   NOT NULL CHECK (kind IN ('COME_BACK', 'BIRTHDAY')),
    line        VARCHAR(100)  NOT NULL,
    updated_by  UUID,
    updated_at  TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (shop_id, kind)
);
