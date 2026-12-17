SET LOCAL lock_timeout = '3s';

-- A refund that doesn't go through (Razorpay failed it, or it was tried 3 times) is on the admin website's list
-- (Admin > Payments > Refunds failing, super admins); one paid back by hand there is settled: who, and how.
ALTER TABLE subscription_refunds_due
    ADD COLUMN settled_by   UUID,
    ADD COLUMN settled_note VARCHAR(200);
