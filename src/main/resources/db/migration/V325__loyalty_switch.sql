-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The owner switches loyalty off and on (README "Loyalty off and on"). Nullable columns, no default: no table is rewritten.
-- off_from: when he last switched it off; off_until: when he switched it on again. Off now: the first without the second.
-- Both are kept: a visit done between them never counts, also when it is read after "on".
-- pro_until stays the one start of the 30 days, whatever ended loyalty: his switch, or the end of Pro.
ALTER TABLE loyalty_settings
    ADD COLUMN off_from  TIMESTAMPTZ,
    ADD COLUMN off_until TIMESTAMPTZ,
    ADD CONSTRAINT ck_loyalty_settings_off CHECK (off_from IS NULL AND off_until IS NULL
        OR off_from IS NOT NULL AND pro_from IS NOT NULL AND (off_until IS NULL OR off_until >= off_from));

-- From now on the 30 days start at the India midnight that closes the day (Loyalty.endOfDay), so "until {day}" is true all that
-- day. Those running now get the same: at most a day more. One row a salon that left Pro in the last 30 days.
UPDATE loyalty_settings
SET pro_until = (date_trunc('day', (pro_until AT TIME ZONE 'Asia/Kolkata') - interval '1 microsecond') + interval '1 day')
    AT TIME ZONE 'Asia/Kolkata'
WHERE pro_until > now() - interval '720 hours';

-- good_until: this reward's own end, before every other rule. The salon cancelled the booking made with it after its last day.
-- ends_told_at: when its customer was told the last day (LoyaltyEndsJob), or wasn't to be told. Once each time loyalty ends.
ALTER TABLE loyalty_rewards
    ADD COLUMN good_until   TIMESTAMPTZ,
    ADD COLUMN ends_told_at TIMESTAMPTZ;

-- When a reward stops being good (null: no end is set). The one rule in SQL, for every read; Loyalty.end in Java.
CREATE FUNCTION loyalty_reward_end(p_good_until timestamptz, p_earned_at timestamptz, p_expired_before timestamptz,
                                   p_pro_until timestamptz) RETURNS timestamptz LANGUAGE sql STABLE AS $$
    SELECT CASE WHEN p_good_until IS NOT NULL THEN p_good_until
                WHEN p_earned_at < p_expired_before THEN p_expired_before
                ELSE p_pro_until + interval '720 hours' END
$$;

-- A held reward back (its visit was cancelled or missed, or priced again without it), at p_at. True when it was held.
--   the salon cancelled the booking after the reward's last day: good again, to the end of the 30th day from then;
--   expired while loyalty is on again (V245's F2): deleted with the visits that earned it;
--   else EARNED, with the end it had.
-- Rewards, then visits: the one lock order.
CREATE FUNCTION loyalty_return(p_reward uuid, p_by_salon boolean, p_at timestamptz) RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE
    r record;
BEGIN
    SELECT x.shop_id, x.who, x.earned_at, x.good_until, s.expired_before,
           loyalty_reward_end(x.good_until, x.earned_at, s.expired_before, s.pro_until) AS ends
    INTO r FROM loyalty_rewards x LEFT JOIN loyalty_settings s ON s.shop_id = x.shop_id
    WHERE x.id = p_reward AND x.status = 'HELD' FOR UPDATE OF x;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    IF p_by_salon AND r.ends <= p_at THEN
        UPDATE loyalty_rewards SET status = 'EARNED', appointment_id = NULL, staff_id = NULL, off_paise = NULL,
            good_until = (date_trunc('day', (p_at AT TIME ZONE 'Asia/Kolkata') - interval '1 microsecond') + interval '31 days')
                AT TIME ZONE 'Asia/Kolkata'
        WHERE id = p_reward;
    ELSIF r.earned_at < r.expired_before AND r.ends <= p_at THEN
        DELETE FROM loyalty_rewards WHERE id = p_reward;
        DELETE FROM loyalty_visits WHERE shop_id = r.shop_id AND who = r.who AND counted_at <= r.earned_at;
    ELSE
        UPDATE loyalty_rewards SET status = 'EARNED', appointment_id = NULL, staff_id = NULL, off_paise = NULL
        WHERE id = p_reward;
    END IF;
    RETURN true;
END $$;

-- As V143 and V245: in the same transaction as every cancel and no-show, whatever made it. updated_at is the moment of the
-- cancel (every statement that changes the status writes it). A walk-in the salon takes off is no salon's cancel (one booked by phone is: V328).
CREATE OR REPLACE FUNCTION loyalty_give_back() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM loyalty_return(r.id, NEW.kind = 'BOOKING' AND NEW.status = 'CANCELLED_BY_SALON', NEW.updated_at)
    FROM loyalty_rewards r WHERE r.appointment_id = NEW.id AND r.status = 'HELD';
    RETURN NULL;
END $$;
