-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- Thank-yous sent whose delivery report hasn't come (the hourly check: none for 6 hours is an alert).
DROP INDEX CONCURRENTLY IF EXISTS ix_whatsapp_messages_no_report;
CREATE INDEX CONCURRENTLY ix_whatsapp_messages_no_report ON whatsapp_messages (updated_at)
    WHERE status = 'SENT' AND delivery IS NULL;
