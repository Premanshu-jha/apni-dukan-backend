-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- Walk-ins' rating requests due (VisitFollowUpJob), and an account's (its deletion, a rating of that visit).
DROP INDEX CONCURRENTLY IF EXISTS ix_walk_in_follow_ups_prompt;
CREATE INDEX CONCURRENTLY ix_walk_in_follow_ups_prompt ON walk_in_follow_ups (prompt_at) WHERE prompt_at IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS ix_walk_in_follow_ups_prompt_to;
CREATE INDEX CONCURRENTLY ix_walk_in_follow_ups_prompt_to ON walk_in_follow_ups (prompt_to) WHERE prompt_to IS NOT NULL;
