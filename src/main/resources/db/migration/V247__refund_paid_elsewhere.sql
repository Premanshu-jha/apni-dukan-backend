SET LOCAL lock_timeout = '3s';

-- Imran's round, the part refund (scenario 30.6): what Razorpay already refunds of a payment we keep to refund (a refund
-- made in its dashboard, processed or on its way), when it is less than the amount due: the failing list shows the row
-- part-paid with what remains, to refund in the dashboard. A nullable column with no default: no rewrite. Rollback:
-- the old jar never reads it; it stays.
ALTER TABLE subscription_refunds_due ADD COLUMN paid_elsewhere_paise BIGINT;
