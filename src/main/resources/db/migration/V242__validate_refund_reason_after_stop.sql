SET LOCAL lock_timeout = '3s';

-- V241's check, validated on its own (SHARE UPDATE EXCLUSIVE: refunds go on being queued while it scans).
ALTER TABLE subscription_refunds_due VALIDATE CONSTRAINT subscription_refunds_due_reason_check;
