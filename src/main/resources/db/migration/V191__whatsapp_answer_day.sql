-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Neha's L3: the plain replies to a number's own STOP and START (kinds STOPPED and STARTED) go at most once an India
-- day. The day they are for, so a unique index (V192) holds that even when two replies arrive at once on two servers.
-- NULL for every other message, and for those queued before this (the index leaves them out). A column with no
-- default: no table rewrite.
ALTER TABLE whatsapp_messages ADD COLUMN answer_day DATE;
