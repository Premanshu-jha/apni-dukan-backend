SET LOCAL lock_timeout = '3s';

-- The admin website's kirana checks, tied to what the team actually saw.

-- 1. UPI re-checks: when the UPI ID last changed and the one it replaced (the last one the team had checked), so the
--    field agent compares the two with the owner, and the list goes by the change (updated_at also moved when the shop
--    switched orders on or off). The field agent sends the ID they checked; a change meanwhile is refused.
ALTER TABLE kirana_online ADD COLUMN upi_changed_at TIMESTAMPTZ;
ALTER TABLE kirana_online ADD COLUMN upi_previous_id VARCHAR(100);
UPDATE kirana_online SET upi_changed_at = updated_at WHERE upi_recheck;
CREATE INDEX ix_kirana_online_upi_changed ON kirana_online (upi_changed_at, shop_id) WHERE upi_recheck;
DROP INDEX ix_kirana_online_upi_recheck;

-- 2. Refunds Razorpay refused that a super admin then settled by hand (paid back another way): who, when and how.
--    They leave the "Failed refunds" list, and the customer sees the refund as done.
ALTER TABLE kirana_refunds ADD COLUMN settled_at TIMESTAMPTZ;
ALTER TABLE kirana_refunds ADD COLUMN settled_by UUID REFERENCES users (id) ON DELETE SET NULL;
ALTER TABLE kirana_refunds ADD COLUMN settled_note VARCHAR(300);
CREATE INDEX ix_kirana_refunds_unsettled ON kirana_refunds (updated_at DESC, id)
    WHERE status = 'FAILED' AND settled_at IS NULL;
DROP INDEX ix_kirana_refunds_failed;
-- An account deletion sets settled_by to null: found by this index, not a scan of every refund
CREATE INDEX ix_kirana_refunds_settled_by ON kirana_refunds (settled_by) WHERE settled_by IS NOT NULL;
