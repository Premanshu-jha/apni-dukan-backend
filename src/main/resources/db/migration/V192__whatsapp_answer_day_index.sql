-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: messages go on
-- being queued while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP lets the file
-- run again).
SET lock_timeout = 0;

-- Neha's L3: one STOPPED and one STARTED reply a number an India day (WalkInWhatsAppStore.queueOncePerDay inserts
-- with ON CONFLICT DO NOTHING). A cancelled or skipped one doesn't count, as before. Only rows with answer_day (V191),
-- so the rows already there can't make the build fail.
DROP INDEX CONCURRENTLY IF EXISTS ux_whatsapp_messages_answer_day;
CREATE UNIQUE INDEX CONCURRENTLY ux_whatsapp_messages_answer_day ON whatsapp_messages (phone, kind, answer_day)
    WHERE answer_day IS NOT NULL AND status NOT IN ('CANCELLED', 'SKIPPED');
