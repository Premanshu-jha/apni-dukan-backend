-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Walk-in messages' timing (round 2026-12, docs/round-2026-12/api.md part 3, "When each message goes").
-- THANK_YOU: after a walk-in's services, once per person and salon. APP_WISH: an app customer's birthday wish from a
-- salon they visited, in the same queue so every wish to one person goes in the same order and spacing (in the app).
-- IN_APP: the message went as a notice in the person's Clozest app instead of WhatsApp (their number has an account).
-- The kind and status lists are rewritten once in this round; NOT VALID, so the table isn't read under the lock (V268).
ALTER TABLE whatsapp_messages DROP CONSTRAINT ck_whatsapp_messages_kind;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_kind
    CHECK (kind IN ('REMINDER', 'COME_BACK', 'BIRTHDAY', 'STARTED', 'STOPPED', 'THANK_YOU', 'APP_WISH')) NOT VALID;
ALTER TABLE whatsapp_messages DROP CONSTRAINT ck_whatsapp_messages_status;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_status
    CHECK (status IN ('WAITING', 'SENDING', 'SENT', 'SKIPPED', 'FAILED', 'CANCELLED', 'UNKNOWN', 'IN_APP')) NOT VALID;

-- A walk-in whose number has a Clozest account is asked "How was your visit?" in the app when the visit ends:
-- prompt_at (null once asked, or never), prompt_to (that account; it may rate this visit). Nullable, no default.
ALTER TABLE walk_in_follow_ups ADD COLUMN prompt_at TIMESTAMPTZ;
ALTER TABLE walk_in_follow_ups ADD COLUMN prompt_to UUID;
