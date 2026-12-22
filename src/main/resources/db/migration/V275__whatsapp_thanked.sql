-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "One thank-you per salon and number, ever" (Siddharth's and Pooja's H1): a lasting mark, with no message text, that
-- outlives the 90-day clean-up of whatsapp_messages. Written in the transaction that marks the thank-you as being sent,
-- taken back on a clear refusal. Personal data (a phone): goes with the number at that salon (support's delete, the
-- salon's closing, the 12-month retention of its walk-in rows).
CREATE TABLE whatsapp_thanked (
    shop_id    UUID         NOT NULL,
    phone      VARCHAR(10)  NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    thanked_at TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (shop_id, phone)
);
CREATE INDEX ix_whatsapp_thanked_phone ON whatsapp_thanked (phone);

-- The thank-yous that went (or may have) before this
INSERT INTO whatsapp_thanked (shop_id, phone, thanked_at)
SELECT shop_id, phone, min(updated_at) FROM whatsapp_messages
WHERE kind = 'THANK_YOU' AND shop_id IS NOT NULL AND status IN ('SENT', 'UNKNOWN')
GROUP BY shop_id, phone
ON CONFLICT DO NOTHING;
