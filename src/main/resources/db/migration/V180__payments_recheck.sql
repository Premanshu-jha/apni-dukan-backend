SET LOCAL lock_timeout = '3s';

-- M1: a refund a super admin paid back by hand (Admin > Payments > Refunds failing) is a minus row of the ledger like
-- Razorpay's, marked by_hand (external id "hand:" + the payment), so revenue and the salon's history show it.
ALTER TABLE subscription_payments ADD COLUMN by_hand BOOLEAN NOT NULL DEFAULT false;

-- M3: a cancel Razorpay hasn't confirmed: how many tries failed and the last one; after 3 tries or an hour it is an
-- ERROR each try and on the admin's alert count (it may still charge).
ALTER TABLE razorpay_cancellations
    ADD COLUMN tries         INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN last_tried_at TIMESTAMPTZ;
