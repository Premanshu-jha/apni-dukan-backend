-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: rewards go on
-- being earned and used while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets
-- the file run again).
SET lock_timeout = 0;

-- F2: LoyaltyStore.forgetOld finds a visit counted before a later reward of the same customer (EXISTS) by this, for
-- each old visit, instead of grouping every reward each round; also the count's lastEarned (max(earned_at)).
DROP INDEX CONCURRENTLY IF EXISTS ix_loyalty_rewards_shop_who_earned;
CREATE INDEX CONCURRENTLY ix_loyalty_rewards_shop_who_earned ON loyalty_rewards (shop_id, who, earned_at);
