SET LOCAL lock_timeout = '3s';

-- Siddharth's database review and Nikhil's security check of 18 Dec 2026 (fix/db-review). Two nullable columns with no
-- default, a function replaced and two CHECKs: catalogue changes only, no table is rewritten (each CHECK is validated
-- at once: one table is new in this release, the other has a row per dropped purchase). Rollback: docs/release/2026-12-18.md §7.

-- F1/F6: back on Pro after the 30 days that followed leaving it, every EARNED reward then open has expired. The
-- request that sees the salon on Pro again (LoyaltyStore.onPro) only moves this up to the moment those 30 days
-- closed (pro_until + 30 days), O(1); every read treats an EARNED reward earned before it as expired; LoyaltyJob
-- deletes them with the visits that earned them, 5,000 a transaction, then clears it (NULL: nothing left to delete).
ALTER TABLE loyalty_settings ADD COLUMN expired_before TIMESTAMPTZ;

-- F2: a booking priced with a reward that expired meanwhile, then cancelled or missed, never gives the reward back:
-- it is deleted with the visits that earned it (rewards, then visits: the one lock order). Any other held reward goes
-- back to EARNED, as before (V143). The same rule as LoyaltyStore.giveBack (LoyaltyJob's safety net).
CREATE OR REPLACE FUNCTION loyalty_give_back() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    WITH gone AS (
        DELETE FROM loyalty_rewards r USING loyalty_settings s
        WHERE r.appointment_id = NEW.id AND r.status = 'HELD' AND s.shop_id = r.shop_id
          AND r.earned_at < s.expired_before
        RETURNING r.shop_id, r.who, r.earned_at
    )
    DELETE FROM loyalty_visits v USING gone g
    WHERE v.shop_id = g.shop_id AND v.who = g.who AND v.counted_at <= g.earned_at;
    UPDATE loyalty_rewards SET status = 'EARNED', appointment_id = NULL, staff_id = NULL, off_paise = NULL
    WHERE appointment_id = NEW.id AND status = 'HELD';
    RETURN NULL;
END $$;

-- G3: a refund report Google never answers is given up after its last try (PlayReports.MAX_REFUND_ATTEMPTS): FAILED,
-- an ERROR logged, reported by hand in Play Console. V243's table, new in this release: validated at once.
ALTER TABLE play_external_refunds DROP CONSTRAINT play_external_refunds_status_check,
    ADD CONSTRAINT play_external_refunds_status_check
        CHECK (status IN ('PENDING', 'DONE', 'REFUSED', 'FAILED')) NOT VALID;
ALTER TABLE play_external_refunds VALIDATE CONSTRAINT play_external_refunds_status_check;

-- Nikhil's F2: why a Google Play purchase was dropped (SubscriptionStore.DropReason). A purchase Google replaced (a
-- plan change in Play: REPLACED) is never refunded with revoke when Google charges it later (that could stop the
-- owner's new plan); the others are (PlaySubscriptions.recoveredAfterDrop). NULL: dropped before this (unknown: an
-- ERROR, checked by hand, never refunded on its own). A small table (one row per dropped purchase).
ALTER TABLE play_dropped_purchases ADD COLUMN reason VARCHAR(20);
ALTER TABLE play_dropped_purchases ADD CONSTRAINT ck_play_dropped_purchases_reason
    CHECK (reason IN ('SWITCHED_TO_RAZORPAY', 'CLOSED', 'REPLACED', 'SUPERSEDED')) NOT VALID;
ALTER TABLE play_dropped_purchases VALIDATE CONSTRAINT ck_play_dropped_purchases_reason;
