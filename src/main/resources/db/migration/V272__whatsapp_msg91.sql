-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The walk-ins' thank-you through MSG91 (round 2026-12, docs/round-2026-12/api.md part 3). New tables, and nullable or
-- constant-default columns only, so nothing is rewritten; the one new check is NOT VALID (V273 validates it).

-- 250 different people in any 24 hours, all salons together, as Meta counts (WHATSAPP_DAILY_PEOPLE). One row per phone:
-- when it was last counted and by which message (null: given back to an earlier time). Counted under one advisory lock
-- (WalkInWhatsAppStore.DAY_LOCK), never while MSG91 is asked. Personal data: a phone; gone 25 hours after its last message.
CREATE TABLE whatsapp_day_people (
    phone       VARCHAR(10)  PRIMARY KEY CHECK (phone ~ '^[6-9][0-9]{9}$'),
    counted_at  TIMESTAMPTZ  NOT NULL,
    message_id  UUID
);
CREATE INDEX ix_whatsapp_day_people_counted ON whatsapp_day_people (counted_at);

-- On each message: whether it counted a person for the day and the time it replaced (null: the phone had no row), so a
-- clear refusal gives back exactly that; and what MSG91's delivery report said (forward only), with Meta's code on a
-- failure and the report's own time.
ALTER TABLE whatsapp_messages ADD COLUMN day_counted BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE whatsapp_messages ADD COLUMN day_prev_at TIMESTAMPTZ;
ALTER TABLE whatsapp_messages ADD COLUMN delivery VARCHAR(10);
ALTER TABLE whatsapp_messages ADD COLUMN delivery_code VARCHAR(20);
ALTER TABLE whatsapp_messages ADD COLUMN delivery_at TIMESTAMPTZ;
ALTER TABLE whatsapp_messages ADD CONSTRAINT ck_whatsapp_messages_delivery
    CHECK (delivery IN ('SENT', 'DELIVERED', 'READ', 'FAILED')) NOT VALID;

-- MSG91's webhook events, kept once each (by MSG91's message id, the status and the event's type) and handled after the
-- webhook has answered. Only what is used: our message id, the phone and Meta's user id (BSUID) while it waits, the
-- status or the word (STOP, START), a failure's code and the event's own time. Done rows lose phone and user id at once
-- and go after 8 days.
CREATE TABLE whatsapp_events (
    key          VARCHAR(300)  PRIMARY KEY,
    kind         VARCHAR(10)   NOT NULL CHECK (kind IN ('STATUS', 'WORD')),
    our_id       UUID,
    phone        VARCHAR(10)   CHECK (phone ~ '^[6-9][0-9]{9}$'),
    bsuid        VARCHAR(128),
    state        VARCHAR(10)   NOT NULL CHECK (state IN ('SENT', 'DELIVERED', 'READ', 'FAILED', 'STOP', 'START')),
    code         VARCHAR(20),
    event_at     TIMESTAMPTZ   NOT NULL,
    received_at  TIMESTAMPTZ   NOT NULL,
    status       VARCHAR(10)   NOT NULL CHECK (status IN ('PENDING', 'DONE')),
    attempts     SMALLINT      NOT NULL DEFAULT 0,
    next_try_at  TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_whatsapp_events_due ON whatsapp_events (next_try_at) WHERE status = 'PENDING';
CREATE INDEX ix_whatsapp_events_received ON whatsapp_events (received_at);

-- The newest STOP or START each phone sent, by the event's own time: an older START never undoes a newer STOP however late
-- it arrives. Personal data: the phone, the word and the time only; gone after 8 days (later events are refused anyway).
CREATE TABLE whatsapp_words (
    phone    VARCHAR(10)  PRIMARY KEY CHECK (phone ~ '^[6-9][0-9]{9}$'),
    word     VARCHAR(5)   NOT NULL CHECK (word IN ('STOP', 'START')),
    said_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_whatsapp_words_said ON whatsapp_words (said_at);

-- Meta's business-scoped user id (BSUID) of a phone we messaged, learned only from a delivery report of our own message
-- that carried both: so a later STOP that carries only the user id still finds the phone. Gone 90 days after last seen.
CREATE TABLE whatsapp_user_ids (
    bsuid    VARCHAR(128)  PRIMARY KEY,
    phone    VARCHAR(10)   NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    seen_at  TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_whatsapp_user_ids_seen ON whatsapp_user_ids (seen_at);
CREATE INDEX ix_whatsapp_user_ids_phone ON whatsapp_user_ids (phone);

-- Our team's one stop (POST /admin/whatsapp/pause and /resume, super admins): every pause and resume, who and why. The
-- newest row says whether WhatsApp is paused.
CREATE TABLE whatsapp_pauses (
    seq      BIGSERIAL     PRIMARY KEY,
    paused   BOOLEAN       NOT NULL,
    reason   VARCHAR(200),
    by_user  UUID          REFERENCES users (id) ON DELETE SET NULL,
    at       TIMESTAMPTZ   NOT NULL
);
