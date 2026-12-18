SET LOCAL lock_timeout = '3s';

-- The Grow and Pro features, stream A (docs/grow-pro/split.md): the walk-in WhatsApp, birthdays and the own-gap
-- come-back times (see "Grow and Pro features" in the README; design: partner design/plan-features,
-- design/features/spec.md). New tables, plus new nullable columns and constant defaults on existing ones: no table is
-- rewritten. Everything is always on (no switch); what a salon gets follows its plan in effect (PlanRules).

-- ============ 1. The walk-in WhatsApp yes, and birthdays ============

-- The words the customer said yes to (the app sends their version: Pooja's M2) and the language of whoever ticked
-- (the templates' language). Rows from before V123 with a yes said yes to the first words ("reminders" only): they
-- get 'V1', which covers visit reminders only (CustomerStore.WORDS_REMINDERS_ONLY).
ALTER TABLE walk_in_contacts
    ADD COLUMN wa_words    VARCHAR(20),
    ADD COLUMN wa_language VARCHAR(5);
-- (rows with a yes get 'V1' in V124, outside this file's transaction and its ACCESS EXCLUSIVE lock)
ALTER TABLE walk_in_contacts
    ADD CONSTRAINT ck_walk_in_contacts_words CHECK (wa_words IS NULL OR whatsapp_ok) NOT VALID;
-- (checked for the existing rows in V124, outside this file's transaction, so this short lock isn't held meanwhile)

-- A walk-in's birthday, day and month only (never the year), one per number per salon. Kept only with a yes under
-- the current words: added after the tick, deleted on STOP (every salon), with the number's last row (a cancelled or
-- no-show walk-in, the 12-month delete) and when the salon closes (moved to the locked copy): M5, M10.
CREATE TABLE walk_in_birthdays (
    shop_id    UUID         NOT NULL,
    phone      VARCHAR(10)  NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    month      SMALLINT     NOT NULL CHECK (month BETWEEN 1 AND 12),
    day        SMALLINT     NOT NULL CHECK (day BETWEEN 1 AND 31),
    added_by   UUID         NOT NULL,
    added_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (shop_id, phone)
);
-- STOP deletes a number's birthdays at every salon
CREATE INDEX ix_walk_in_birthdays_phone ON walk_in_birthdays (phone);
-- The 10:00 wishes: today's birthdays
CREATE INDEX ix_walk_in_birthdays_day ON walk_in_birthdays (month, day);

-- An app customer's birthday (customer app, profile), day and month only; deleted with the account. Seen by Grow and
-- Pro salons with a completed visit of theirs in the last 12 months, which wish them in the app (never on WhatsApp).
CREATE TABLE user_birthdays (
    user_id    UUID         PRIMARY KEY,
    month      SMALLINT     NOT NULL CHECK (month BETWEEN 1 AND 12),
    day        SMALLINT     NOT NULL CHECK (day BETWEEN 1 AND 31),
    updated_at TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_user_birthdays_day ON user_birthdays (month, day);

-- A wish sent (or decided not to be sent), once per salon, person and year: two servers or a rerun never wish twice.
--   who: 'P' + the phone (a walk-in) or 'U' + the user id (an app customer)
CREATE TABLE birthday_sent (
    shop_id  UUID         NOT NULL,
    who      VARCHAR(40)  NOT NULL,
    year     SMALLINT     NOT NULL,
    sent_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (shop_id, who, year)
);
-- The hourly cleanup of wishes from before last year (BirthdayStore.forgetOld: year < ?)
CREATE INDEX ix_birthday_sent_year ON birthday_sent (year);

-- ============ 2. WhatsApp to walk-ins (one number, +91 63016 47629) ============

-- A number that replied STOP: the one list is support's whatsapp_opt_outs (V106), the same number's; START removes
-- it. Nothing goes to such a number on WhatsApp from any salon.

-- A number that got its first message (which carries the notice: who we are, the privacy link, STOP and START).
CREATE TABLE whatsapp_noticed (
    phone       VARCHAR(10)  PRIMARY KEY,
    noticed_at  TIMESTAMPTZ  NOT NULL
);

-- The send queue. One row per message; sent at send_at by WalkInWhatsApp, which checks the STOP list, the
-- salon's plan and its monthly cap, and the walk-in's yes just before each send.
--   kind: REMINDER (T1, a kept time, ref_id = the walk-in), COME_BACK (T2, ref_id = the visit), BIRTHDAY (T3),
--     STARTED (T4, the answer to START; no salon, not counted)
--   status: WAITING, SENDING (claimed by a server; back to WAITING after 10 minutes), SENT, SKIPPED (see reason),
--     FAILED (the provider refused it for good), CANCELLED
--   reason: why it wasn't sent (STOPPED, NO_YES, CAP, PLAN, NOT_SET_UP, CHANGED, LATE, ...); never a text or a number
--   params: the template's values, in order (no number in them)
CREATE TABLE whatsapp_messages (
    id           UUID          PRIMARY KEY,
    shop_id      UUID,
    phone        VARCHAR(10)   NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    kind         VARCHAR(10)   NOT NULL CHECK (kind IN ('REMINDER', 'COME_BACK', 'BIRTHDAY', 'STARTED')),
    ref_id       UUID,
    language     VARCHAR(5)    NOT NULL,
    params       TEXT[]        NOT NULL,
    send_at      TIMESTAMPTZ   NOT NULL,
    status       VARCHAR(10)   NOT NULL
        CHECK (status IN ('WAITING', 'SENDING', 'SENT', 'SKIPPED', 'FAILED', 'CANCELLED')),
    reason       VARCHAR(20),
    tries        SMALLINT      NOT NULL DEFAULT 0,
    claimed_at   TIMESTAMPTZ,
    provider_id  VARCHAR(100),
    created_at   TIMESTAMPTZ   NOT NULL,
    updated_at   TIMESTAMPTZ   NOT NULL,
    CHECK ((shop_id IS NULL) = (kind = 'STARTED'))
);
-- The job's due messages
CREATE INDEX ix_whatsapp_messages_due ON whatsapp_messages (send_at) WHERE status IN ('WAITING', 'SENDING');
-- One kind of message per subject (a walk-in's reminder, a visit's come-back): cancelled or checked by it
CREATE UNIQUE INDEX ux_whatsapp_messages_ref ON whatsapp_messages (kind, ref_id) WHERE ref_id IS NOT NULL;
-- A number's messages (STOP cancels the waiting ones; a deleted number's)
CREATE INDEX ix_whatsapp_messages_phone ON whatsapp_messages (phone);
-- Old rows' cleanup
CREATE INDEX ix_whatsapp_messages_created ON whatsapp_messages (created_at);

-- Each salon's WhatsApp messages sent this month (India time), against its plan's cap (Grow 150, Pro 300; the trial
-- has Grow's). Counted when a message goes, under the row's lock, so two servers never go past the cap together.
CREATE TABLE whatsapp_month_counts (
    shop_id  UUID     NOT NULL,
    month    DATE     NOT NULL,   -- the 1st of the month
    sent     INTEGER  NOT NULL CHECK (sent >= 0),
    PRIMARY KEY (shop_id, month)
);

-- A completed walk-in with a number: its come-back reminder (T2), as visit_follow_ups is for online bookings.
--   remind_at: the services' rule (10:00 India time, the shortest come-back interval after the visit's day)
--   own_gap_at: the customer's own usual gap (3+ visits at this salon: the median of the last up to 5 gaps, 7 to 180
--     days), used instead on Grow and Pro; null when they have fewer visits or every service has 0
CREATE TABLE walk_in_follow_ups (
    appointment_id  UUID          PRIMARY KEY,
    shop_id         UUID          NOT NULL,
    phone           VARCHAR(10)   NOT NULL,
    completed_at    TIMESTAMPTZ   NOT NULL,
    remind_at       TIMESTAMPTZ,
    own_gap_at      TIMESTAMPTZ
);
CREATE INDEX ix_walk_in_follow_ups_remind ON walk_in_follow_ups (remind_at) WHERE remind_at IS NOT NULL;
CREATE INDEX ix_walk_in_follow_ups_own_gap ON walk_in_follow_ups (own_gap_at) WHERE own_gap_at IS NOT NULL;
CREATE INDEX ix_walk_in_follow_ups_phone ON walk_in_follow_ups (shop_id, phone, completed_at);

-- The online bookings' come-back reminders get the same own-gap time
ALTER TABLE visit_follow_ups ADD COLUMN own_gap_at TIMESTAMPTZ;
CREATE INDEX ix_visit_follow_ups_own_gap ON visit_follow_ups (own_gap_at) WHERE own_gap_at IS NOT NULL;
