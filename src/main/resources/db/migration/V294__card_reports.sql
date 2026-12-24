-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- What became of a report on a salon's card (CardHideStore), and telling us again.
--
--   found_fine_at  our team looked at this "isn't right to show" and found nothing wrong. It never counts for hiding again, nor
--                  does anything else this person says of a card with nothing else on it
--   hid_at         it hid an own picture by itself, an hour after it came: one person can do that once a day
--   told_at        when they last told us of this card, with which reason (told_reason), and how often since a day passed
--                  without (told_times)
ALTER TABLE salon_card_sends
    ADD COLUMN found_fine_at TIMESTAMPTZ,
    ADD COLUMN hid_at        TIMESTAMPTZ,
    ADD COLUMN told_at       TIMESTAMPTZ,
    ADD COLUMN told_reason   VARCHAR(20),
    ADD COLUMN told_times    SMALLINT NOT NULL DEFAULT 0;

UPDATE salon_card_sends d SET told_at = d.reported_at, told_reason = d.report_reason, told_times = 1,
    found_fine_at = CASE WHEN d.report_reason = 'NOT_RIGHT' AND d.reported_at <= c.fine_to THEN c.fine_at END
FROM salon_cards c WHERE c.id = d.card_id AND d.reported_at IS NOT NULL;

-- Seen, opened and tapped are counted for the owner up to the last midnight: what a row said before today's, as
-- seen_before_at says it for the showing
ALTER TABLE salon_ad_seen
    ADD COLUMN opened_before_at TIMESTAMPTZ,
    ADD COLUMN link_before_at   TIMESTAMPTZ,
    ADD COLUMN called_before_at TIMESTAMPTZ;

-- The few reports among all the messages a card went with
CREATE INDEX ix_salon_card_sends_reports ON salon_card_sends (card_id) WHERE reported_at IS NOT NULL;

-- hidden_alone: by one person's word about his picture, so only cards with that picture are hidden with it
ALTER TABLE salon_cards ADD COLUMN hidden_alone BOOLEAN NOT NULL DEFAULT false;

-- Our team's list of hidden cards
CREATE INDEX ix_salon_cards_hidden ON salon_cards (hidden_at) WHERE hidden_at IS NOT NULL;
