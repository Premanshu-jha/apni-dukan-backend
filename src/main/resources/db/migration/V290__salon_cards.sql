-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A salon's own cards for its come-back reminders (NEXT_VISIT) and birthday wishes (BIRTHDAY) in the app. The apps draw
-- them: here are only the design's number (the same in both apps), the words, a photo of the salon and a social media link.
--
-- A row is one version and its content never changes, so a message keeps the card it was sent with
-- (salon_card_sends.card_id): a change makes a new row and is_current moves to it.
--
--   owner_id      who chose it; read only while that person owns the salon
--   line, words   a ready line's code (the apps have it in every language), or his own words as typed; neither: a design
--                 without words
--   made_with_ai  he says so of the photo: it is shown with "Made with AI"
--   link          the clean address we built, never what was typed; with its site and kind of page
--   check_state   his own words and pictures may one day be checked first; OK for now
--   taken_off_*   our team took it off: no customer sees it any more, in no message
--   ended_at      the salon closed or has another owner: the same, and words and link are emptied
--
-- No key to files: a photo the salon took down goes from there, and the card is then shown without it.
CREATE TABLE salon_cards (
    id                UUID          PRIMARY KEY,
    shop_id           UUID          NOT NULL REFERENCES shops (id),
    kind              VARCHAR(10)   NOT NULL,
    owner_id          UUID          NOT NULL REFERENCES users (id),
    design            SMALLINT      NOT NULL,
    line              VARCHAR(20),
    words             VARCHAR(100),
    photo_file_id     UUID,
    made_with_ai      BOOLEAN       NOT NULL,
    show_phone        BOOLEAN       NOT NULL,
    link              VARCHAR(300),
    link_site         VARCHAR(20),
    link_page         VARCHAR(10),
    check_state       VARCHAR(10)   NOT NULL DEFAULT 'OK',
    is_current        BOOLEAN       NOT NULL,
    is_on             BOOLEAN       NOT NULL,
    on_since          TIMESTAMPTZ,
    created_at        TIMESTAMPTZ   NOT NULL,
    taken_off_at      TIMESTAMPTZ,
    taken_off_by      UUID,
    taken_off_reason  VARCHAR(10),
    ended_at          TIMESTAMPTZ,
    CONSTRAINT ck_salon_cards_kind CHECK (kind IN ('NEXT_VISIT', 'BIRTHDAY')),
    CONSTRAINT ck_salon_cards_words CHECK (line IS NULL OR words IS NULL),
    CONSTRAINT ck_salon_cards_design CHECK (design >= 0),
    CONSTRAINT ck_salon_cards_ai CHECK (photo_file_id IS NOT NULL OR NOT made_with_ai),
    CONSTRAINT ck_salon_cards_link CHECK ((link IS NULL) = (link_site IS NULL) AND (link IS NULL) = (link_page IS NULL)
        AND (link IS NULL OR link LIKE 'https://%')),
    CONSTRAINT ck_salon_cards_birthday CHECK (kind <> 'BIRTHDAY' OR (link IS NULL AND NOT show_phone)),
    CONSTRAINT ck_salon_cards_check CHECK (check_state IN ('OK', 'CHECKING', 'REFUSED')),
    CONSTRAINT ck_salon_cards_on CHECK (is_on = (on_since IS NOT NULL) AND (is_current OR NOT is_on)),
    CONSTRAINT ck_salon_cards_off CHECK ((taken_off_at IS NULL) = (taken_off_reason IS NULL)),
    CONSTRAINT ck_salon_cards_ended CHECK (ended_at IS NULL OR NOT is_current)
);
-- One card a kind now, whatever two phones do
CREATE UNIQUE INDEX uq_salon_cards_current ON salon_cards (shop_id, kind) WHERE is_current;
CREATE INDEX ix_salon_cards_shop ON salon_cards (shop_id, created_at);
-- Versions nobody sees any more (SalonCardCleanupJob)
CREATE INDEX ix_salon_cards_old ON salon_cards (created_at) WHERE NOT is_current;

-- One row a person and message that went with a card: what the card said as it went (its photo, and the services named
-- in the line), and what the person did with it, once each. The owner sees only totals, rounded. Goes after 90 days, or
-- with the person's account.
CREATE TABLE salon_card_sends (
    id             UUID         PRIMARY KEY,
    card_id        UUID         NOT NULL REFERENCES salon_cards (id),
    user_id        UUID         NOT NULL REFERENCES users (id),
    shop_id        UUID         NOT NULL,
    kind           VARCHAR(10)  NOT NULL,
    line           VARCHAR(20),
    services       TEXT[]       NOT NULL DEFAULT '{}',
    photo_file_id  UUID,
    sent_at        TIMESTAMPTZ  NOT NULL,
    shown_at       TIMESTAMPTZ,
    opened_at      TIMESTAMPTZ,
    link_at        TIMESTAMPTZ,
    called_at      TIMESTAMPTZ,
    reported_at    TIMESTAMPTZ,
    report_reason  VARCHAR(20),
    CONSTRAINT ck_salon_card_sends_order CHECK ((opened_at IS NULL OR shown_at IS NOT NULL)
        AND (link_at IS NULL OR opened_at IS NOT NULL) AND (called_at IS NULL OR opened_at IS NOT NULL)),
    CONSTRAINT ck_salon_card_sends_report CHECK ((reported_at IS NULL) = (report_reason IS NULL))
);
CREATE INDEX ix_salon_card_sends_user ON salon_card_sends (user_id, sent_at);
CREATE INDEX ix_salon_card_sends_card ON salon_card_sends (card_id);
CREATE INDEX ix_salon_card_sends_shown ON salon_card_sends (shop_id, shown_at) WHERE shown_at IS NOT NULL;
CREATE INDEX ix_salon_card_sends_sent ON salon_card_sends (sent_at);
CREATE INDEX ix_salon_card_sends_reported ON salon_card_sends (reported_at) WHERE reported_at IS NOT NULL;
