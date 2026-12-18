SET LOCAL lock_timeout = '3s';

-- Neha's B2: a Razorpay charge made after its subscription's cancel was asked is given back in full (AFTER_STOP).
-- NOT VALID here; V242 validates it.
ALTER TABLE subscription_refunds_due DROP CONSTRAINT subscription_refunds_due_reason_check;
ALTER TABLE subscription_refunds_due ADD CONSTRAINT subscription_refunds_due_reason_check
    CHECK (reason IN ('SAME_MONTH', 'LATE_DIFFERENCE', 'SHOP_CLOSED', 'AFTER_STOP')) NOT VALID;
