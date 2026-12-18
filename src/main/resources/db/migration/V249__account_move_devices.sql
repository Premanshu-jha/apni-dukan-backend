SET LOCAL lock_timeout = '3s';

-- Nikhil's F1 (security check of #160): a device trimmed off the account's ten (a newer one registered) or signed out
-- everywhere is kept here for 30 days, so the account-moved message still reaches the owner's own phone when someone
-- who took the number over registers devices to push it out, then moves the account. `id` is the push_subscriptions
-- id it had. A device registered again (by anyone) leaves this table; one whose push service says it is gone too.
-- The secrets (endpoint, keys) are as in push_subscriptions; rows go after 30 days (MessageCleanupJob).
CREATE TABLE push_devices_retired (
    id          UUID           PRIMARY KEY,
    user_id     UUID           NOT NULL REFERENCES users (id),
    endpoint    VARCHAR(1000)  NOT NULL,
    p256dh      VARCHAR(100),
    auth        VARCHAR(50),
    kind        VARCHAR(8)     NOT NULL,
    created_at  TIMESTAMPTZ    NOT NULL,
    retired_at  TIMESTAMPTZ    NOT NULL,
    CONSTRAINT ck_push_devices_retired_kind CHECK (
        (kind = 'WEB' AND p256dh IS NOT NULL AND auth IS NOT NULL)
        OR (kind = 'APP' AND p256dh IS NULL AND auth IS NULL))
);
CREATE INDEX ix_push_devices_retired_user ON push_devices_retired (user_id, retired_at);
CREATE INDEX ix_push_devices_retired_endpoint ON push_devices_retired (endpoint);
CREATE INDEX ix_push_devices_retired_at ON push_devices_retired (retired_at);

-- Nikhil's F2: a push for exactly these devices (push_subscriptions or push_devices_retired ids), written in the move's
-- own transaction and sent by NotificationSendJob with its retries; null: the person's devices when it is sent.
-- A nullable column with no default: no rewrite. Rollback: the old jar never reads either; both stay.
ALTER TABLE notification_jobs ADD COLUMN to_devices UUID[];
