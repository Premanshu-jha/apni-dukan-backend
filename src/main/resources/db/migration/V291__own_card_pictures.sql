-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- An owner's own picture and own words on his card, checked before any customer sees them (CardCheckJob).
--
-- A card that waits for its check, or was refused, is the salon's next one: beside the card it has now, which goes on.
--
--   is_next   the card he chose last, not checked yet or refused; one a kind
--   next_on   it goes with the messages as soon as it is checked
--   in_plan   the salon's plan sends its cards (set for an own picture only, by SalonCardCleanupJob): its public copy goes
--             with it
--   replaced_at  when it stopped being the salon's card, or its next one
--   ai_found  "Made with AI" was found by us (the file says so, the check, our team), not only ticked by him
ALTER TABLE salon_cards
    ADD COLUMN is_next   BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN next_on   BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN ai_found  BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN in_plan   BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN replaced_at TIMESTAMPTZ,
    -- Our team looked at what was reported up to fine_to and found nothing wrong: a later report counts again
    ADD COLUMN fine_to   TIMESTAMPTZ,
    ADD COLUMN fine_at   TIMESTAMPTZ,
    ADD COLUMN fine_by   UUID,
    ADD CONSTRAINT ck_salon_cards_fine CHECK ((fine_to IS NULL) = (fine_by IS NULL) AND (fine_to IS NULL) = (fine_at IS NULL)),
    -- Whatever the code does: what isn't checked is never the salon's card
    ADD CONSTRAINT ck_salon_cards_unchecked CHECK (check_state = 'OK' OR NOT is_current),
    ADD CONSTRAINT ck_salon_cards_next CHECK (NOT is_next OR (check_state <> 'OK' AND ended_at IS NULL)),
    ADD CONSTRAINT ck_salon_cards_next_on CHECK (is_next OR NOT next_on),
    ADD CONSTRAINT ck_salon_cards_own CHECK (design <> 0 OR photo_file_id IS NOT NULL OR ended_at IS NOT NULL);
CREATE UNIQUE INDEX uq_salon_cards_next ON salon_cards (shop_id, kind) WHERE is_next;
-- Whether a picture is on any card (its file goes when it is on none)
CREATE INDEX ix_salon_cards_picture ON salon_cards (photo_file_id) WHERE design = 0;

-- One row a check. Holds no picture and no words, only which and what came of it; kept about 40 days for the limits.
--
--   card_id      the version it is about (no key: that goes earlier)
--   picture      the picture's file, when the picture has to be checked; NULL: only the words
--   words_print  the words' fingerprint (SHA-256), when they have to be; NULL: only the picture
--   state        WAITING for the AI, PERSON (our team decides), PASSED, REFUSED, DROPPED (he changed his mind)
--   why_person   ASKED (he says the refusal is a mistake), NO_ANSWER (no answer we could use), SPEAKS (the picture or the
--                words talk to the checker), TAKEN_OFF (fine for the AI, but we took one of his off lately)
--   ready_at     when the AI may look: at once, or for a salon never approved once it is; the 24 hours count from here
--   begun        tries a server started and never ended (it stopped, or hangs)
--   doubt        the smaller model said "a sexual picture of a child"; the bigger one alone can't say it is fine then
--   second       the bigger model's turn
--   tries        moves each time a server takes the check: an answer counts only for the try it was asked in
--   failures     times in a row the AI didn't answer; unusable: answers we couldn't use
--   part         of a refusal; CARD: nothing was found on the picture or the words, but our team took the same link (picture,
--                words, card) off meanwhile: no verdict on them. A refusal he asked about keeps its part and reason, and stays
--                one, until our team says yes
--   counts       the refusal counts towards stopping the salon's own pictures (never an honest bad photo)
CREATE TABLE salon_card_checks (
    id            UUID          PRIMARY KEY,
    card_id       UUID          NOT NULL UNIQUE,
    shop_id       UUID          NOT NULL REFERENCES shops (id),
    owner_id      UUID          NOT NULL REFERENCES users (id),
    kind          VARCHAR(10)   NOT NULL,
    picture       UUID,
    words_print   VARCHAR(64),
    state         VARCHAR(10)   NOT NULL,
    why_person    VARCHAR(10),
    second        BOOLEAN       NOT NULL DEFAULT false,
    tries         INTEGER       NOT NULL DEFAULT 0,
    begun         INTEGER       NOT NULL DEFAULT 0,
    failures      INTEGER       NOT NULL DEFAULT 0,
    unusable      INTEGER       NOT NULL DEFAULT 0,
    doubt         BOOLEAN       NOT NULL DEFAULT false,
    ready_at      TIMESTAMPTZ,
    due_at        TIMESTAMPTZ   NOT NULL,
    created_at    TIMESTAMPTZ   NOT NULL,
    asked_at      TIMESTAMPTZ,
    person_since  TIMESTAMPTZ,
    part          VARCHAR(10),
    reason        VARCHAR(20),
    counts        BOOLEAN       NOT NULL DEFAULT false,
    made_with_ai  BOOLEAN       NOT NULL DEFAULT false,
    decided_at    TIMESTAMPTZ,
    decided_by    VARCHAR(10),
    decided_user  UUID,
    CONSTRAINT ck_salon_card_checks_state CHECK (state IN ('WAITING', 'PERSON', 'PASSED', 'REFUSED', 'DROPPED')),
    CONSTRAINT ck_salon_card_checks_what CHECK (picture IS NOT NULL OR words_print IS NOT NULL),
    CONSTRAINT ck_salon_card_checks_person CHECK (state <> 'PERSON' OR (why_person IS NOT NULL AND person_since IS NOT NULL)),
    CONSTRAINT ck_salon_card_checks_refused CHECK (state <> 'REFUSED' OR (part IS NOT NULL AND reason IS NOT NULL)),
    CONSTRAINT ck_salon_card_checks_part CHECK (part IN ('PICTURE', 'WORDS', 'CARD'))
);
CREATE INDEX ix_salon_card_checks_due ON salon_card_checks (due_at) WHERE state = 'WAITING';
CREATE INDEX ix_salon_card_checks_person ON salon_card_checks (person_since) WHERE state = 'PERSON';
CREATE INDEX ix_salon_card_checks_shop ON salon_card_checks (shop_id, created_at);
CREATE INDEX ix_salon_card_checks_owner ON salon_card_checks (owner_id, created_at);
CREATE INDEX ix_salon_card_checks_created ON salon_card_checks (created_at);
CREATE INDEX ix_salon_card_checks_counting ON salon_card_checks (decided_at) WHERE counts AND state IN ('REFUSED', 'PERSON');
CREATE INDEX ix_salon_cards_taken_off ON salon_cards (taken_off_at) WHERE taken_off_by IS NOT NULL;

-- Reports our team was emailed about (CardReportAlerts)
ALTER TABLE salon_card_sends ADD COLUMN report_told_at TIMESTAMPTZ;

-- Pictures nobody may see: perhaps a sexual picture of a child, one the AI refused to look at, or one our team locked. The
-- lock is on the file: no link to it is given to anyone, whoever asks, and its row can't be deleted, so neither can its bytes
-- (file_deletions leaves alone what still has a row), by a closing, a hand-over, a clean-up or an older server. Only a super
-- admin ends it, by the written procedure. This table says who, when and why; a row is never deleted. storage_key: where the
-- bytes lie, also when the file's row went (a hand-over, a closing) while the AI was still looking: they are kept all the same.
CREATE TABLE salon_card_locks (
    picture        UUID          PRIMARY KEY,
    shop_id        UUID          NOT NULL REFERENCES shops (id),
    owner_id       UUID          NOT NULL REFERENCES users (id),
    why            VARCHAR(10)   NOT NULL,
    storage_key    VARCHAR(500),
    locked_at      TIMESTAMPTZ   NOT NULL,
    locked_by      UUID,
    unlocked_at    TIMESTAMPTZ,
    unlocked_by    UUID,
    unlocked_why   VARCHAR(500),
    CONSTRAINT ck_salon_card_locks_why CHECK (why IN ('CHILD', 'NO_LOOK', 'TEAM')),
    CONSTRAINT ck_salon_card_locks_open CHECK ((unlocked_at IS NULL) = (unlocked_by IS NULL)
        AND (unlocked_at IS NULL) = (unlocked_why IS NULL))
);
CREATE INDEX ix_salon_card_locks_shop ON salon_card_locks (shop_id) WHERE unlocked_at IS NULL;
CREATE INDEX ix_salon_card_locks_owner ON salon_card_locks (owner_id) WHERE unlocked_at IS NULL;

-- What the checks cost, a day (India's date), in millionths of a dollar. Before a question is asked its highest cost is
-- held, in the statement that looks at the limit, so servers asking at once can't go over it together.
CREATE TABLE salon_card_check_days (
    day            DATE         PRIMARY KEY,
    questions      INTEGER      NOT NULL DEFAULT 0,
    held_micros    BIGINT       NOT NULL DEFAULT 0,
    spent_micros   BIGINT       NOT NULL DEFAULT 0,
    limit_reached  BOOLEAN      NOT NULL DEFAULT false,
    limit_told     BOOLEAN      NOT NULL DEFAULT false,
    problem        VARCHAR(10),
    problem_told   BOOLEAN      NOT NULL DEFAULT false
);

-- Our team looked at a salon stopped after too many refusals and allows own pictures and words again: refusals count from
-- then on.
CREATE TABLE salon_card_allowed (
    shop_id     UUID         PRIMARY KEY REFERENCES shops (id),
    allowed_at  TIMESTAMPTZ  NOT NULL,
    allowed_by  UUID         NOT NULL
);

-- The file itself says it was made with AI (read before the photo is drawn again without what is hidden in it)
ALTER TABLE files ADD COLUMN made_with_ai BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN locked BOOLEAN NOT NULL DEFAULT false;
CREATE FUNCTION files_keep_locked() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RETURN NULL;   -- not deleted, and the rest of that transaction goes on
END $$;
CREATE TRIGGER tr_files_keep_locked BEFORE DELETE ON files
    FOR EACH ROW WHEN (OLD.locked) EXECUTE FUNCTION files_keep_locked();
-- Own card pictures on no card (SalonCardCleanupJob): none yet, so built at once
CREATE INDEX ix_files_card_picture ON files (created_at) WHERE purpose = 'CARD_PHOTO';

-- The public copy of an own picture follows the card (see V288): the shops' and photos' triggers don't see it change.
CREATE FUNCTION public_photo_check_card() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM public_photo_check(NEW.shop_id);
    RETURN NULL;
END $$;
CREATE TRIGGER tr_salon_cards_public_new AFTER INSERT ON salon_cards
    FOR EACH ROW WHEN (NEW.design = 0 AND NEW.is_current) EXECUTE FUNCTION public_photo_check_card();
CREATE TRIGGER tr_salon_cards_public_put AFTER UPDATE ON salon_cards
    FOR EACH ROW WHEN (NEW.design = 0 AND (OLD.is_current, OLD.is_on, OLD.taken_off_at, OLD.in_plan)
        IS DISTINCT FROM (NEW.is_current, NEW.is_on, NEW.taken_off_at, NEW.in_plan))
    EXECUTE FUNCTION public_photo_check_card();
