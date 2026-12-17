-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Rows from before V123 with a yes said yes to the first words ("reminders" only): they get 'V1', which covers
-- visit reminders only (CustomerStore.WORDS_REMINDERS_ONLY; a null is read as 'V1' meanwhile). Row locks only.
UPDATE walk_in_contacts SET wa_words = 'V1' WHERE whatsapp_ok AND wa_words IS NULL;

-- The check added NOT VALID in V123, now checked for the existing walk-ins too (every yes has its words now, so all
-- pass). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock, in its own transaction: walk-ins go on being added.
ALTER TABLE walk_in_contacts VALIDATE CONSTRAINT ck_walk_in_contacts_words;
