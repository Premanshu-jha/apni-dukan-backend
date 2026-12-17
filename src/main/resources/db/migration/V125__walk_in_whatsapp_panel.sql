-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Backend review panel (N4, A3, S1): walk-in WhatsApp messages.
-- UNKNOWN: the provider was asked and never answered (a claim that ran out after the ask, or no answer to the call):
-- it may have gone, so it is never sent again and its month count stays. asked_at: when the provider was asked
-- (set in the transaction that decided to send), so a claim that ran out before the ask is safely taken again.
-- STOPPED: the plain reply to STOP (A3; no salon, never counted against a salon's month).
ALTER TABLE whatsapp_messages ADD COLUMN asked_at TIMESTAMPTZ;

-- The checks V123 made, replaced (found by what they check, as V123 left their names to PostgreSQL), NOT VALID: the
-- table isn't scanned under the lock; V126 checks the rows already there.
DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'whatsapp_messages'::regclass AND contype = 'c'
             AND (pg_get_constraintdef(oid) LIKE '%kind%' OR pg_get_constraintdef(oid) LIKE '%status%') LOOP
        EXECUTE format('ALTER TABLE whatsapp_messages DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_kind
    CHECK (kind IN ('REMINDER', 'COME_BACK', 'BIRTHDAY', 'STARTED', 'STOPPED')) NOT VALID;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_status
    CHECK (status IN ('WAITING', 'SENDING', 'SENT', 'SKIPPED', 'FAILED', 'CANCELLED', 'UNKNOWN')) NOT VALID;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_salon
    CHECK ((shop_id IS NULL) = (kind IN ('STARTED', 'STOPPED'))) NOT VALID;
-- F3's per salon and number count (1 a day, 4 a month across T1 to T3) and N5's one START answer a day
CREATE INDEX ix_whatsapp_messages_shop_phone ON whatsapp_messages (shop_id, phone, updated_at)
    WHERE status IN ('SENT', 'UNKNOWN');
-- N4: claims that ran out (a few at most)
CREATE INDEX ix_whatsapp_messages_sending ON whatsapp_messages (claimed_at) WHERE status = 'SENDING';
