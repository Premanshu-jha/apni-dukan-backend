-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROPs let the file run again).
SET lock_timeout = 0;

-- LoyaltyEndsJob, every minute from 10 AM: the salons whose loyalty ended, and their customers not told yet. A reward told
-- since loyalty ended lies behind the part looked at, so a month's ended salons cost one look each.
DROP INDEX CONCURRENTLY IF EXISTS ix_loyalty_settings_ended;
CREATE INDEX CONCURRENTLY ix_loyalty_settings_ended ON loyalty_settings (pro_until) WHERE pro_until IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS ix_loyalty_rewards_to_tell;
CREATE INDEX CONCURRENTLY ix_loyalty_rewards_to_tell ON loyalty_rewards
    (shop_id, coalesce(ends_told_at, '-infinity'::timestamptz)) WHERE status = 'EARNED' AND who LIKE 'U%';
