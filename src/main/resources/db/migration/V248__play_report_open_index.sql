-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: writes to
-- play_external_transactions (each in-app payment's report to Google) go on while it builds. If a build fails, see
-- V24 and "Database changes" in the README (the DROP lets it run again).
SET lock_timeout = 0;

-- Siddharth's J3: the by-hand list's Play reports (PaymentAttentionStore: REFUSED, NO_STATE, or PENDING past 20
-- hours) read only the reports not DONE, by when they were made, instead of every report ever sent. Rolled back
-- with: DROP INDEX CONCURRENTLY IF EXISTS ix_play_external_open; (an index only: the old jar never reads it)
DROP INDEX CONCURRENTLY IF EXISTS ix_play_external_open;
CREATE INDEX CONCURRENTLY ix_play_external_open ON play_external_transactions (created_at) WHERE status <> 'DONE';
