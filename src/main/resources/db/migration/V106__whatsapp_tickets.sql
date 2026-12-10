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
--    shown to support for every WhatsApp ticket (an account's or not) and where WhatsApp replies go. Set only on
--    tickets that came by WhatsApp (an app or email ticket never gets one); null once the person deleted their
--    account or asked to be forgotten.
--    whatsapp_last_in_at: their newest WhatsApp message on this ticket (Meta's 24-hour customer-service window is
--    counted from the newest message of that number, over all its tickets).
--    not_acknowledged: the "we've got it" (email or WhatsApp) was skipped (a flood), cancelled or not delivered: the
--    24-hour acknowledgement of the grievance promise didn't happen, so support sees it.
--    Columns added bare (no default to rewrite, no check to read every row under this lock); the phone's check is
--    added NOT VALID below and checked in V108. not_acknowledged's constant default is stored once (no rewrite).
ALTER TABLE tickets ADD COLUMN requester_phone VARCHAR(20);
ALTER TABLE tickets ADD COLUMN whatsapp_last_in_at TIMESTAMPTZ;
ALTER TABLE tickets ADD COLUMN not_acknowledged BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE tickets ADD CONSTRAINT ck_tickets_requester_phone CHECK (requester_phone ~ '^[1-9][0-9]{6,18}$') NOT VALID;

-- 3. A message that came by WhatsApp (IN: Meta's message id, "wamid..."), or that the owner typed in the WhatsApp
--    Business app on the phone (OUT, an echo under coexistence). The same message delivered twice is one: its unique
--    index is built CONCURRENTLY in V107.
ALTER TABLE ticket_messages ADD COLUMN whatsapp_id VARCHAR(128);

-- 4. What Meta's webhook delivered, kept until it is handled (the webhook answers 200 at once; WhatsAppInbox handles
--    it afterwards). One row per message, echo, status or account update: the id makes a webhook Meta sends again
--    (it retries for days) a no-op. The payload (the message's words, the sender's number) is wiped as soon as it is
--    handled (one given up on keeps it until the row goes, to be queued again); the row is kept 8 days so a late
--    retry is still recognised, then deleted. sender_key is an HMAC-SHA256
--    of the number under a server secret (WHATSAPP_SENDER_KEY_SECRET; not a plain hash, which anyone could reverse
--    by trying India's mobile numbers), so one sender's events are handled in order without keeping the number.
--    arrival: the order rows came in, after Meta's timestamp (several messages in the same second).
CREATE TABLE whatsapp_inbox (
    id             VARCHAR(200)  PRIMARY KEY,                -- the wamid (a status: "status:" + wamid + ":" + state)
    arrival        BIGINT        GENERATED ALWAYS AS IDENTITY,
    kind           VARCHAR(10)   NOT NULL CHECK (kind IN ('MESSAGE', 'ECHO', 'STATUS', 'ACCOUNT')),
    sender_key     VARCHAR(64)   NOT NULL,
    sent_at        TIMESTAMPTZ   NOT NULL,                   -- Meta's timestamp: one sender's messages in this order
    payload        TEXT,                                     -- null once handled
    status         VARCHAR(10)   NOT NULL CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    attempts       INTEGER       NOT NULL DEFAULT 0,
    next_try_at    TIMESTAMPTZ   NOT NULL,
    claimed_until  TIMESTAMPTZ,
    received_at    TIMESTAMPTZ   NOT NULL,
    done_at        TIMESTAMPTZ,
    -- A FAILED event keeps its payload until the row goes (8 days), so a super admin can queue it again
    CHECK (status <> 'DONE' OR payload IS NULL)
);
CREATE INDEX ix_whatsapp_inbox_due ON whatsapp_inbox (next_try_at, sent_at) WHERE status = 'PENDING';
CREATE INDEX ix_whatsapp_inbox_sender ON whatsapp_inbox (sender_key, sent_at, arrival) WHERE status = 'PENDING';
CREATE INDEX ix_whatsapp_inbox_received ON whatsapp_inbox (received_at);
-- Events given up on (the admin website shows how many, and a super admin can queue them again)
CREATE INDEX ix_whatsapp_inbox_failed ON whatsapp_inbox (received_at) WHERE status = 'FAILED';

-- 5. WhatsApp messages to send (the "Got it" reply, support's replies and their files), written with the change that
--    made them and sent by WhatsAppSendJob in seq order per number, tried again with backoff, then FAILED (the
--    ticket shows "not delivered", with Try again). HELD: outside Meta's 24-hour window a template went instead;
--    these go once the person writes again, or EXPIRE after 7 days. SENT, DELIVERED, READ: from Meta's status
--    callbacks. window_requeues: how often Meta's "window closed" (131047) sent it back to be sent as the template
--    (at most once).
CREATE TABLE ticket_whatsapp (
    id                   UUID          PRIMARY KEY,
    seq                  BIGINT        GENERATED ALWAYS AS IDENTITY,
    ticket_id            UUID          NOT NULL REFERENCES tickets (id) ON DELETE CASCADE,
    message_id           UUID          REFERENCES ticket_messages (id) ON DELETE SET NULL,   -- support's reply
    to_phone             VARCHAR(20)   NOT NULL,              -- '' once the account was deleted or forgotten
    kind                 VARCHAR(10)   NOT NULL CHECK (kind IN ('ACK', 'REPLY', 'FILE')),
    body                 TEXT          NOT NULL,              -- the text, or a file's caption ('' for none)
    file_id              UUID,                                -- a FILE: the ticket file to send
    language             VARCHAR(5)    NOT NULL,
    ticket_label         VARCHAR(20)   NOT NULL,              -- CLZ-1043, for the template
    status               VARCHAR(10)   NOT NULL
        CHECK (status IN ('PENDING', 'HELD', 'SENT', 'DELIVERED', 'READ', 'FAILED', 'CANCELLED', 'EXPIRED')),
    attempts             INTEGER       NOT NULL DEFAULT 0,
    window_requeues      INTEGER       NOT NULL DEFAULT 0,
    next_try_at          TIMESTAMPTZ   NOT NULL,
    claimed_until        TIMESTAMPTZ,
    held_at              TIMESTAMPTZ,                         -- when it started waiting (HELD expires after 7 days)
    provider_message_id  VARCHAR(128),
    error                VARCHAR(100),                        -- why it failed (a code, never the text)
    sent_at              TIMESTAMPTZ,
    created_at           TIMESTAMPTZ   NOT NULL,
    CHECK (kind <> 'FILE' OR file_id IS NOT NULL)
);
CREATE INDEX ix_ticket_whatsapp_due ON ticket_whatsapp (next_try_at) WHERE status = 'PENDING';
-- What waits for one number (sent in order; released when they write again; cancelled when the number changes)
CREATE INDEX ix_ticket_whatsapp_phone ON ticket_whatsapp (to_phone, seq) WHERE status IN ('PENDING', 'HELD', 'FAILED');
CREATE INDEX ix_ticket_whatsapp_held ON ticket_whatsapp (held_at) WHERE status = 'HELD';
CREATE INDEX ix_ticket_whatsapp_provider ON ticket_whatsapp (provider_message_id) WHERE provider_message_id IS NOT NULL;
CREATE INDEX ix_ticket_whatsapp_ticket ON ticket_whatsapp (ticket_id);
CREATE INDEX ix_ticket_whatsapp_message ON ticket_whatsapp (message_id) WHERE message_id IS NOT NULL;
-- The acknowledgements queued in the last hour (a cap against floods: each costs money once past the free tier)
CREATE INDEX ix_ticket_whatsapp_created ON ticket_whatsapp (created_at) WHERE kind = 'ACK';

-- 6. Numbers that asked not to get WhatsApp messages from us ("STOP", or support set it): replies to them go only in
--    the app (an account), or support calls them. Personal data: removed with the account, or when the number is
--    forgotten.
CREATE TABLE whatsapp_opt_outs (
    phone      VARCHAR(20)  PRIMARY KEY,
    since      TIMESTAMPTZ  NOT NULL,
    set_by     UUID         REFERENCES users (id) ON DELETE SET NULL,   -- null: they wrote STOP
    CHECK (phone ~ '^[1-9][0-9]{6,18}$')
);

-- 7. The support number's link to the API (Meta's account_update webhook): disconnected when Meta reports the partner
--    removed or the account offboarded (under coexistence, also when the WhatsApp Business app wasn't opened for
--    about two weeks); cleared when a message arrives again. One row.
CREATE TABLE whatsapp_connection (
    id                 SMALLINT     PRIMARY KEY CHECK (id = 1),
    disconnected_at    TIMESTAMPTZ,
    disconnect_event   VARCHAR(50)
);
INSERT INTO whatsapp_connection (id) VALUES (1);

-- 8. A WhatsApp number with no account that asked to be forgotten: what is wiped goes into the locked copy (a year, as
--    for an account deleted or a lead forgotten), under the number's sender key, not the number. The check only
--    allows more than the old one; added NOT VALID and checked in V108.
ALTER TABLE retained_personal_data DROP CONSTRAINT retained_personal_data_subject_kind_check;
ALTER TABLE retained_personal_data ADD CONSTRAINT retained_personal_data_subject_kind_check
    CHECK (subject_kind IN ('USER', 'SHOP', 'LEAD', 'WHATSAPP')) NOT VALID;
