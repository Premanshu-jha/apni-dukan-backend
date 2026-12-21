-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24. If it fails, see V24 and
-- "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- The job's due messages, READY ones included (V278). ix_whatsapp_messages_due (WAITING, SENDING) stays for older servers.
DROP INDEX CONCURRENTLY IF EXISTS ix_whatsapp_messages_due_ready;
CREATE INDEX CONCURRENTLY ix_whatsapp_messages_due_ready ON whatsapp_messages (send_at)
    WHERE status IN ('WAITING', 'READY', 'SENDING');
