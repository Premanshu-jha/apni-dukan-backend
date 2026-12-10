-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- WhatsApp as a second way into the support tickets (see "Support tickets on WhatsApp" in the README). Off until
-- WHATSAPP_ENABLED=true: nothing writes these columns or tables before then.

-- 1. A ticket can come from WhatsApp. The new check only allows more than the old one; it is added NOT VALID (this
--    short lock isn't held while every ticket is read) and checked for the existing rows in V108.
ALTER TABLE tickets DROP CONSTRAINT tickets_source_check;
ALTER TABLE tickets ADD CONSTRAINT tickets_source_check
    CHECK (source IN ('EMAIL', 'CUSTOMER', 'PARTNER', 'WHATSAPP')) NOT VALID;

-- 2. The WhatsApp number the person wrote from (wa_id: country code and number, digits only, e.g. 919848012345),
--    shown to support for every WhatsApp ticket (an account's or not) and where WhatsApp replies go. Null for tickets
--    nobody wrote on from WhatsApp, and once the person deleted their account (as requester_email).
--    whatsapp_last_in_at: their newest WhatsApp message on this ticket (Meta's 24-hour customer-service window is
--    counted from the newest message of that number, over all its tickets). Nullable, no default: no table rewrite.
ALTER TABLE tickets ADD COLUMN requester_phone VARCHAR(20) CHECK (requester_phone ~ '^[1-9][0-9]{6,18}$');
ALTER TABLE tickets ADD COLUMN whatsapp_last_in_at TIMESTAMPTZ;

-- 3. A message that came by WhatsApp (IN: Meta's message id, "wamid..."), or that the owner typed in the WhatsApp
--    Business app on the phone (OUT, an echo under coexistence). The same message delivered twice is one: its unique
--    index is built CONCURRENTLY in V107.
ALTER TABLE ticket_messages ADD COLUMN whatsapp_id VARCHAR(128);

-- 4. What Meta's webhook delivered, kept until it is handled (the webhook answers 200 at once; WhatsAppInbox handles
--    it afterwards). One row per message, echo or status: the id makes a webhook Meta sends again (it retries for days)
--    a no-op. The payload (the message's words, the sender's number) is wiped as soon as it is handled; the row (no
--    personal data: sender_key is a SHA-256 of the number, so one sender's messages are handled in order) is kept
--    8 days so a late retry is still recognised, then deleted.
CREATE TABLE whatsapp_inbox (
    id             VARCHAR(200)  PRIMARY KEY,                -- the wamid (a status: "status:" + wamid + ":" + state)
    kind           VARCHAR(10)   NOT NULL CHECK (kind IN ('MESSAGE', 'ECHO', 'STATUS')),
    sender_key     VARCHAR(64)   NOT NULL,
    sent_at        TIMESTAMPTZ   NOT NULL,                   -- Meta's timestamp: one sender's messages in this order
    payload        TEXT,                                     -- null once handled
    status         VARCHAR(10)   NOT NULL CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    attempts       INTEGER       NOT NULL DEFAULT 0,
    next_try_at    TIMESTAMPTZ   NOT NULL,
    claimed_until  TIMESTAMPTZ,
    received_at    TIMESTAMPTZ   NOT NULL,
    done_at        TIMESTAMPTZ,
    CHECK (status = 'PENDING' OR payload IS NULL)
);
CREATE INDEX ix_whatsapp_inbox_due ON whatsapp_inbox (next_try_at, sent_at) WHERE status = 'PENDING';
CREATE INDEX ix_whatsapp_inbox_sender ON whatsapp_inbox (sender_key, sent_at) WHERE status = 'PENDING';
CREATE INDEX ix_whatsapp_inbox_received ON whatsapp_inbox (received_at);

-- 5. WhatsApp messages to send (the "Got it" reply, support's replies and their files), written with the change that
--    made them and sent by WhatsAppSendJob in seq order per number, tried again with backoff, then FAILED (the
--    ticket shows "not delivered", with Try again). HELD: outside Meta's 24-hour window a template went instead;
--    these go once the person writes again. SENT, DELIVERED, READ: from Meta's status callbacks.
CREATE TABLE ticket_whatsapp (
    id                   UUID          PRIMARY KEY,
    seq                  BIGINT        GENERATED ALWAYS AS IDENTITY,
    ticket_id            UUID          NOT NULL REFERENCES tickets (id) ON DELETE CASCADE,
    message_id           UUID          REFERENCES ticket_messages (id) ON DELETE SET NULL,   -- support's reply
    to_phone             VARCHAR(20)   NOT NULL,              -- '' once the account was deleted
    kind                 VARCHAR(10)   NOT NULL CHECK (kind IN ('ACK', 'REPLY', 'FILE')),
    body                 TEXT          NOT NULL,              -- the text, or a file's caption ('' for none)
    file_id              UUID,                                -- a FILE: the ticket file to send
    language             VARCHAR(5)    NOT NULL,
    ticket_label         VARCHAR(20)   NOT NULL,              -- CLZ-1043, for the template
    status               VARCHAR(10)   NOT NULL
        CHECK (status IN ('PENDING', 'HELD', 'SENT', 'DELIVERED', 'READ', 'FAILED', 'CANCELLED')),
    attempts             INTEGER       NOT NULL DEFAULT 0,
    next_try_at          TIMESTAMPTZ   NOT NULL,
    claimed_until        TIMESTAMPTZ,
    provider_message_id  VARCHAR(128),
    error                VARCHAR(100),                        -- why it failed (a code, never the text)
    sent_at              TIMESTAMPTZ,
    created_at           TIMESTAMPTZ   NOT NULL,
    CHECK (kind <> 'FILE' OR file_id IS NOT NULL)
);
CREATE INDEX ix_ticket_whatsapp_due ON ticket_whatsapp (next_try_at) WHERE status = 'PENDING';
-- What waits for one number (sent in order; released when they write again)
CREATE INDEX ix_ticket_whatsapp_phone ON ticket_whatsapp (to_phone, seq) WHERE status IN ('PENDING', 'HELD');
CREATE INDEX ix_ticket_whatsapp_provider ON ticket_whatsapp (provider_message_id) WHERE provider_message_id IS NOT NULL;
CREATE INDEX ix_ticket_whatsapp_ticket ON ticket_whatsapp (ticket_id);
CREATE INDEX ix_ticket_whatsapp_message ON ticket_whatsapp (message_id) WHERE message_id IS NOT NULL;
-- The acknowledgements queued in the last hour (a cap against floods: each costs money once past the free tier)
CREATE INDEX ix_ticket_whatsapp_created ON ticket_whatsapp (created_at) WHERE kind = 'ACK';
