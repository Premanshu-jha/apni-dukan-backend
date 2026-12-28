-- On a live database: wait at most 3 s for each row's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- From this version the apps' lists also show the messages of these types (Audience: the subscription, a plan's change, "I can't find the
-- salon", a miss that doesn't count, the account). Those sent before it appear in their place by date, as read: nobody opens the app to a
-- pile of old unread ones. One still waiting for its time, or written from now on, is unread as every message.
UPDATE notification_jobs SET read_at = now()
WHERE channel = 'PUSH' AND read_at IS NULL AND send_at <= now()
  AND split_part(type, '_', 1) IN ('SUBSCRIPTION', 'PLAN', 'CANT', 'STRIKE', 'ACCOUNT', 'EMAIL');
