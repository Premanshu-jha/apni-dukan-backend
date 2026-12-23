-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- What became of a report on a salon's card (CardHideStore), and telling us again.
--
--   found_fine_at  our team looked at this "isn't right to show" and found nothing wrong. It never counts for hiding again, nor
--                  does anything else this person says of the same picture, words or link
--   hid_at         it hid an own picture by itself, an hour after it came: one person can do that once a day
--   told_at        when they last told us of this card, and told_times how often
ALTER TABLE salon_card_sends
    ADD COLUMN found_fine_at TIMESTAMPTZ,
    ADD COLUMN hid_at        TIMESTAMPTZ,
    ADD COLUMN told_at       TIMESTAMPTZ,
    ADD COLUMN told_times    SMALLINT NOT NULL DEFAULT 0;

UPDATE salon_card_sends d SET told_at = d.reported_at, told_times = 1,
    found_fine_at = CASE WHEN d.report_reason = 'NOT_RIGHT' AND d.reported_at <= c.fine_to THEN c.fine_at END
FROM salon_cards c WHERE c.id = d.card_id AND d.reported_at IS NOT NULL;

-- Seen, opened and tapped are counted for the owner up to the last midnight: what a row said before today's, as
-- seen_before_at says it for the showing
ALTER TABLE salon_ad_seen
    ADD COLUMN opened_before_at TIMESTAMPTZ,
    ADD COLUMN link_before_at   TIMESTAMPTZ,
    ADD COLUMN called_before_at TIMESTAMPTZ;

-- Our team's list of hidden cards
CREATE INDEX ix_salon_cards_hidden ON salon_cards (hidden_at) WHERE hidden_at IS NOT NULL;
