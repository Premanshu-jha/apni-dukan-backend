-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README). The key to
-- users locks it for a moment.
SET LOCAL lock_timeout = '3s';

-- How far each person has read their support chat (docs/round-2026-12/api.md, part 1): the unread count on the home page
-- and the "New" line, the same on every phone they use. One row per person, by its key; no row: nothing read yet.
CREATE TABLE support_chat_reads (
    user_id  UUID         PRIMARY KEY REFERENCES users (id),
    seq      BIGINT       NOT NULL,
    read_at  TIMESTAMPTZ  NOT NULL
);
