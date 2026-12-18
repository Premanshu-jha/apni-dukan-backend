SET LOCAL lock_timeout = '3s';

-- Nikhil's re-check of #162. F1b: when a device was first registered for its person, kept when it registers again
-- (the apps send theirs after every sign-in, which moves created_at): the account-moved message always goes to
-- every device registered before the moving sign-in. Null on rows from before this: created_at stands in.
ALTER TABLE push_subscriptions ADD COLUMN first_registered_at TIMESTAMPTZ;
ALTER TABLE push_devices_retired ADD COLUMN first_registered_at TIMESTAMPTZ;
-- F1c: why it was retired. TRIMMED (pushed off the ten by newer devices) is kept 90 days, SIGNED_OUT (signed out
-- everywhere) 30 (MessageCleanupJob). The table is new in this release (V249): its few rows count as signed out.
ALTER TABLE push_devices_retired ADD COLUMN reason VARCHAR(10) NOT NULL DEFAULT 'SIGNED_OUT'
    CONSTRAINT ck_push_devices_retired_reason CHECK (reason IN ('TRIMMED', 'SIGNED_OUT'));
-- Rollback: the old jar reads none of these; they stay.
