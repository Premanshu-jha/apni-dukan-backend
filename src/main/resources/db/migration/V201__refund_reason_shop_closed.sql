SET LOCAL lock_timeout = '3s';

-- Deepak's 5: a charge that lands for a closed shop, or one whose owner deleted their account, is given back in full
-- (SHOP_CLOSED). NOT VALID here; V202 validates it (VALIDATE in this file would scan under this transaction's lock).
ALTER TABLE subscription_refunds_due DROP CONSTRAINT subscription_refunds_due_reason_check;
ALTER TABLE subscription_refunds_due ADD CONSTRAINT subscription_refunds_due_reason_check
    CHECK (reason IN ('SAME_MONTH', 'LATE_DIFFERENCE', 'SHOP_CLOSED')) NOT VALID;
