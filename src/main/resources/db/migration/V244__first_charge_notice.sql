SET LOCAL lock_timeout = '3s';

-- Pooja's M3 (legal round, 18 Dec 2026): a notice 3 days before an approved AutoPay's first charge, once per Razorpay
-- subscription. The subscription it was sent for, written in the same transaction as the notice by a conditional
-- update (first_charge_told_for IS DISTINCT FROM the subscription), so two servers or a second round never send it
-- twice, and a new subscription (a new checkout, a plan change's AutoPay) gets its own.
-- A nullable column with no default: a catalogue change only, no table rewrite. Rollback: the old jar never reads it;
-- it stays (nothing to undo).
ALTER TABLE salon_subscriptions ADD COLUMN first_charge_told_for VARCHAR(40);
