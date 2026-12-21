-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- READY: a message waiting to go, as this code writes it (Siddharth's M2, Sneha's M2). A server from before this round
-- claims only WAITING rows and would skip this round's kinds for good (THANK_YOU, APP_WISH, in-app COME_BACK); it never
-- sees READY. This code takes both. The list only grows (V267's values all stay); NOT VALID, validated in V279.
ALTER TABLE whatsapp_messages DROP CONSTRAINT ck_whatsapp_messages_status;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_status
    CHECK (status IN ('WAITING', 'READY', 'SENDING', 'SENT', 'SKIPPED', 'FAILED', 'CANCELLED', 'UNKNOWN', 'IN_APP'))
    NOT VALID;
