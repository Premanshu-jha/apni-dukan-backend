-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The checks added NOT VALID in V125, now checked for the rows already there (every V123 row passes: its kinds and
-- statuses are all still allowed). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock: messages go on being queued.
ALTER TABLE whatsapp_messages VALIDATE CONSTRAINT ck_whatsapp_messages_kind;
ALTER TABLE whatsapp_messages VALIDATE CONSTRAINT ck_whatsapp_messages_status;
ALTER TABLE whatsapp_messages VALIDATE CONSTRAINT ck_whatsapp_messages_salon;
