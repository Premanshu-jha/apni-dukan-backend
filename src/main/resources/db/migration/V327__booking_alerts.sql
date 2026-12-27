-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Whether an online booking reached a phone of its salon (BookingAlerts; README "A booking that reached no phone"). One row for each new
-- or moved booking, written with it; gone as soon as one phone got it or somebody of the salon saw the booking, so it holds only those
-- being watched and those our team was told of (kept 45 days).
--
--   message_ids  the salon's messages about it, in notification_jobs
--   queued_at    when they were written
--   decided      every one of them ended: nothing more to hear from them
--   missed_at    none reached a phone: our team is told. NO_PHONE: nobody there has a device; NOT_SENT: a push service refused
--   over         why our team needn't call any more
CREATE TABLE booking_alerts (
    appointment_id  UUID         PRIMARY KEY REFERENCES appointments (id) ON DELETE CASCADE,
    shop_id         UUID         NOT NULL,
    message_ids     UUID[]       NOT NULL,
    queued_at       TIMESTAMPTZ  NOT NULL,
    moved           BOOLEAN      NOT NULL DEFAULT false,
    decided         BOOLEAN      NOT NULL DEFAULT false,
    missed_at       TIMESTAMPTZ,
    why             VARCHAR(8)   CHECK (why IN ('NO_PHONE', 'NOT_SENT')),
    emailed_at      TIMESTAMPTZ,
    over            VARCHAR(8)   CHECK (over IN ('REACHED', 'SEEN', 'CALLED')),
    over_at         TIMESTAMPTZ,
    called_by       UUID         REFERENCES users (id),
    CONSTRAINT ck_booking_alerts_missed CHECK ((missed_at IS NULL) = (why IS NULL)),
    CONSTRAINT ck_booking_alerts_over CHECK ((over IS NULL) = (over_at IS NULL) AND (over IS NULL OR missed_at IS NOT NULL)),
    CONSTRAINT ck_booking_alerts_called CHECK ((over IS NOT DISTINCT FROM 'CALLED') = (called_by IS NOT NULL))
);
CREATE INDEX ix_booking_alerts_check ON booking_alerts (queued_at, appointment_id) WHERE NOT decided AND over IS NULL;
CREATE INDEX ix_booking_alerts_shop ON booking_alerts (shop_id) WHERE over IS NULL;
CREATE INDEX ix_booking_alerts_missed ON booking_alerts (missed_at) WHERE missed_at IS NOT NULL;
CREATE INDEX ix_booking_alerts_old ON booking_alerts (queued_at);
