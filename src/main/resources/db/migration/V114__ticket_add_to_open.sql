-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "Write to us" adds to the person's open request (apps), and support can move a message to a new ticket.
-- New nullable columns only: no default, so nothing existing is rewritten and the lock is brief.

-- When the person (or support) last opened a resolved ticket again: its 15-day "Due by" counts from here (a message
-- after a resolve is a new complaint received then); null = never reopened (it counts from created_at)
ALTER TABLE tickets ADD COLUMN reopened_at TIMESTAMPTZ;

-- The newest message seq a support person has opened the ticket at: a newer message from the person is "unread" in
-- the admin list; null = nobody in support has opened it yet
ALTER TABLE tickets ADD COLUMN support_seen_seq BIGINT;

-- The app screen a message was written from ("bookings", "salon/day"): a key, never translated text; null for
-- emails, WhatsApp, support's replies and app versions that don't send it
ALTER TABLE ticket_messages ADD COLUMN about VARCHAR(60);
