-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "Featured nearby" is gone: the card for new people (NEW_PEOPLE), who saw which salon's ad, and who hid one. So are the link
-- and the "Call" on a salon's cards. What was kept of them goes here; the pictures that only an ad had go with the next round
-- of the clean-up (SalonCardCleanupJob), like any own picture on no card.
--
-- A server of the version before still reads and writes salon_ad_seen, salon_ad_hides, the link columns, link_at and called_at
-- while the new one starts, or after a rollback: they stay, empty, until the next release drops them.
TRUNCATE salon_ad_seen, salon_ad_hides;

DELETE FROM salon_card_sends WHERE kind = 'NEW_PEOPLE';

-- A refusal of an ad's picture or words goes on counting against the salon, and one of a picture that is locked away stays
DELETE FROM salon_card_checks k WHERE k.kind = 'NEW_PEOPLE' AND NOT k.counts
    AND NOT EXISTS (SELECT 1 FROM salon_card_locks l WHERE l.picture = k.picture AND l.unlocked_at IS NULL);
UPDATE salon_card_checks SET kind = 'NEXT_VISIT', state = CASE WHEN state IN ('WAITING', 'PERSON')
    THEN CASE WHEN part IS NOT NULL AND reason IS NOT NULL THEN 'REFUSED' ELSE 'DROPPED' END ELSE state END
    WHERE kind = 'NEW_PEOPLE';

-- First not shown any more, so the public copy of an own picture goes too (tr_salon_cards_public_put)
UPDATE salon_cards SET is_current = false, is_on = false, on_since = NULL WHERE kind = 'NEW_PEOPLE' AND is_current;
DELETE FROM salon_cards WHERE kind = 'NEW_PEOPLE';

-- None can come back: not from a server of the version before either (a save of an ad there fails; its cards don't)
ALTER TABLE salon_cards
    DROP CONSTRAINT ck_salon_cards_kind,
    ADD CONSTRAINT ck_salon_cards_kind CHECK (kind IN ('NEXT_VISIT', 'BIRTHDAY'));

UPDATE salon_cards SET link = NULL, link_site = NULL, link_page = NULL WHERE link IS NOT NULL;
UPDATE salon_card_sends SET link_at = NULL, called_at = NULL WHERE link_at IS NOT NULL OR called_at IS NOT NULL;
