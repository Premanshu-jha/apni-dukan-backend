-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Support chat (docs/round-2026-12/api.md, part 1): one conversation per person, over the tickets there are. Nullable
-- columns without a default (no rewrite); the checks are added NOT VALID here and validated in V259.
--
-- Locked in the order the app locks them (a ticket, its messages, their files), so neither waits for the other.
--
-- 1. The ticket's topic: the last one picked on it (the team's list shows it without reading its messages).
ALTER TABLE tickets ADD COLUMN topic VARCHAR(20);
ALTER TABLE tickets ADD CONSTRAINT ck_tickets_topic
    CHECK (topic IN ('BOOKING', 'SALON_PROBLEM', 'MY_SALON', 'OTHER')) NOT VALID;

-- Whose reading support_seen_seq is (the holder's, who opened it last; a super admin's while nobody held it): a ticket
-- given to someone is told to them unless they have read it. Null: read before this was kept. Not looked up by.
ALTER TABLE tickets ADD COLUMN support_seen_by UUID;

-- 2. client_message_id: the app's own id of a message, so the same send twice (a lost answer, a double tap) is one
--    message; its unique index is built in V258. topic: the quick choice the person tapped. booking_id: the visit they
--    picked, one of their own bookings (the salon module's row: no foreign key across modules, as ref_ticket_id).
ALTER TABLE ticket_messages ADD COLUMN client_message_id UUID;
ALTER TABLE ticket_messages ADD COLUMN topic VARCHAR(20);
ALTER TABLE ticket_messages ADD COLUMN booking_id UUID;
ALTER TABLE ticket_messages ADD CONSTRAINT ck_ticket_messages_topic
    CHECK (topic IN ('BOOKING', 'SALON_PROBLEM', 'MY_SALON', 'OTHER')) NOT VALID;

-- 3. How long a voice message plays, read from the file when it came in (a browser's recording doesn't say); null for
--    every other file. Kept on the message too, as its type and size are.
ALTER TABLE files ADD COLUMN duration_seconds INTEGER;
ALTER TABLE ticket_message_files ADD COLUMN duration_seconds INTEGER;
