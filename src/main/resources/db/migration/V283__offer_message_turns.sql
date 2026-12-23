-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Offer messages go between 9:00 and 20:35 (India), and at most one a week from a salon to a person (OfferMessageJob).
--
-- Two new, empty tables; their keys take a short lock on users, shops and salon_offers.

-- An offer's message: when it is due, and how many got it. No row: none was to go, or the offer is from before this
-- migration (its message went when it was published, to salon_offers.notified people).
CREATE TABLE salon_offer_messages (
    offer_id  UUID         PRIMARY KEY REFERENCES salon_offers (id),
    shop_id   UUID         NOT NULL REFERENCES shops (id),
    due_at    TIMESTAMPTZ,                     -- NULL: done (gone to everybody it could, or dropped)
    told      INTEGER      NOT NULL DEFAULT 0 CHECK (told >= 0),   -- so far
    sent_at   TIMESTAMPTZ,                     -- when the first ones went
    CONSTRAINT ck_salon_offer_messages_sent CHECK ((told > 0) = (sent_at IS NOT NULL))
);
CREATE INDEX ix_salon_offer_messages_due ON salon_offer_messages (due_at, offer_id) WHERE due_at IS NOT NULL;
CREATE INDEX ix_salon_offer_messages_waiting ON salon_offer_messages (shop_id) WHERE due_at IS NOT NULL;

-- The last India day a salon's offer message went to a person: the next may go 7 days later. Taken as the message is
-- queued, so nobody gets two however many servers or offers there are. Rows go after those 7 days, and with the account.
CREATE TABLE salon_message_turns (
    shop_id  UUID  NOT NULL REFERENCES shops (id),
    user_id  UUID  NOT NULL REFERENCES users (id),
    last_on  DATE  NOT NULL,
    PRIMARY KEY (shop_id, user_id)
);
CREATE INDEX ix_salon_message_turns_user ON salon_message_turns (user_id);
CREATE INDEX ix_salon_message_turns_last ON salon_message_turns (last_on);
