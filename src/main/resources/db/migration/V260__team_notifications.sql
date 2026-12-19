-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README). The keys to
-- users lock it for a moment.
SET LOCAL lock_timeout = '3s';

-- Notifications on the admin website (docs/round-2026-12/api.md, part 9). Two new, small tables; nothing else is touched.

-- The team's browsers that allowed notifications. Apart from push_subscriptions, which are the same people's customer and
-- partner apps: a ticket never shows there, nor a booking on the admin website. Used only while its sign-in (session_id)
-- is still good and the person is on the team, so signing out or leaving the team stops it by itself.
CREATE TABLE admin_push_devices (
    id          UUID           PRIMARY KEY,
    user_id     UUID           NOT NULL REFERENCES users (id),
    session_id  UUID           NOT NULL,
    endpoint    VARCHAR(1000)  NOT NULL UNIQUE,
    p256dh      VARCHAR(100)   NOT NULL,
    auth        VARCHAR(50)    NOT NULL,
    created_at  TIMESTAMPTZ    NOT NULL
);
CREATE INDEX ix_admin_push_devices_user ON admin_push_devices (user_id);

-- What each of them was told about and still waits: one row per thing, so it is told once until they read it. mark: how
-- far it had got then (a ticket's newest message, when a salon was sent in, how many payments wait). The row goes when
-- the thing no longer waits for them.
CREATE TABLE team_told (
    user_id  UUID         NOT NULL REFERENCES users (id),
    kind     VARCHAR(30)  NOT NULL,
    item     VARCHAR(60)  NOT NULL,
    mark     BIGINT       NOT NULL,
    told_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (user_id, kind, item)
);
