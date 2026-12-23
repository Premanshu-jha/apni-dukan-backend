-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- salon_offer_messages:
--   last_at   when the last of its messages were queued: salons take turns from round to round (OfferMessageJob)
--   sent_at   now also set when it went and nobody was left to get it (told 0). The owner is told "fewer than 5" then,
--             as for 1 to 4: "nobody" would show that somebody stopped his messages
--
-- A column without a default and a check that is only wider: no row is rewritten.
ALTER TABLE salon_offer_messages ADD COLUMN last_at TIMESTAMPTZ;
ALTER TABLE salon_offer_messages DROP CONSTRAINT ck_salon_offer_messages_sent;
ALTER TABLE salon_offer_messages ADD CONSTRAINT ck_salon_offer_messages_sent CHECK (told = 0 OR sent_at IS NOT NULL);

-- Offers sent in the days before V283 took nobody's turn: they count for "one a week" too.
INSERT INTO salon_message_turns (shop_id, user_id, last_on)
SELECT o.shop_id, j.user_id, max((j.created_at AT TIME ZONE 'Asia/Kolkata')::date)
FROM notification_jobs j
JOIN salon_offers o ON o.id = j.ref_id
JOIN users u ON u.id = j.user_id AND u.deleted_at IS NULL
WHERE j.type = 'BOOKING_OFFER' AND j.status <> 'CANCELLED' AND j.created_at > now() - INTERVAL '8 days'
GROUP BY o.shop_id, j.user_id
ON CONFLICT (shop_id, user_id) DO UPDATE SET last_on = GREATEST(salon_message_turns.last_on, EXCLUDED.last_on);
