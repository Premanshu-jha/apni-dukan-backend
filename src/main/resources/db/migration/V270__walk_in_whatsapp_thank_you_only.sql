-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Decided 21 Dec 2026: the only WhatsApp message to walk-ins is the thank-you. Come-back reminders and birthday wishes
-- go only in the app, to app customers, and the kept time's 1-hour reminder went. Waiting rows of those kinds end here
-- (none was ever sent: WhatsApp has not gone live); a new server never queues them again on WhatsApp.
UPDATE whatsapp_messages SET status = 'SKIPPED', reason = 'RETIRED', claimed_at = NULL, updated_at = now()
WHERE status IN ('WAITING', 'SENDING') AND kind IN ('REMINDER', 'COME_BACK', 'BIRTHDAY');

-- Walk-ins' birthdays, kept only for a WhatsApp wish that no longer goes: their purpose is gone, so they are erased
-- (DPDP s. 8(7)), with the salons' "wished this year" marks for those numbers. App customers' own birthdays
-- (user_birthdays, and the 'U' marks) stay. The table stays too: a server from before this still reads it.
DELETE FROM walk_in_birthdays;
DELETE FROM birthday_sent WHERE who LIKE 'P%';
