-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "New ticket by hand" on the admin website (see "New ticket by hand" in the README), extra to the automatic email
-- tickets (which stay): support makes a ticket for a complaint by phone, letter, in person, or an email that didn't
-- arrive as a ticket.

-- 1. A ticket can be EMAIL_MANUAL. The check goes first, so the column's type can be widened without it (VARCHAR(10)
--    to (20) is only a change of limit: no rewrite of the table or its indexes). The new check only allows more than
--    the old one; it is added NOT VALID (this short lock isn't held while every ticket is read) and checked for the
--    existing rows in V111. EMAIL stays allowed: the automatic email tickets.
ALTER TABLE tickets DROP CONSTRAINT tickets_source_check;
ALTER TABLE tickets ALTER COLUMN source TYPE VARCHAR(20);
ALTER TABLE tickets ADD CONSTRAINT tickets_source_check
    CHECK (source IN ('EMAIL', 'CUSTOMER', 'PARTNER', 'WHATSAPP', 'EMAIL_MANUAL')) NOT VALID;

-- 2. The admin website's own id for one "Create ticket" (a UUID made when the form opens): the same form sent twice
--    (a double tap, a retry after a lost answer, two tabs) is one ticket. Null on every other ticket. Its unique index
--    is built CONCURRENTLY in V110. Added bare: no default, no rewrite.
ALTER TABLE tickets ADD COLUMN request_id UUID;

-- 3. Whether support confirmed that the phone typed from the email is the sender's own ("I've confirmed this is the
--    sender's own number"). Off (false, the default), the ticket is never linked to an account by that phone and
--    nothing goes to it on WhatsApp, until a WhatsApp message from that number names the ticket's CLZ number (only then
--    does it join the ticket). A constant default: no rewrite (PostgreSQL 11+).
ALTER TABLE tickets ADD COLUMN phone_confirmed BOOLEAN NOT NULL DEFAULT false;

-- 4. A fingerprint (SHA-256, hex) of what that form sent: the same request id sent again with edited fields is
--    refused (409 REQUEST_REUSED) instead of silently answering with the first ticket. Null on every other ticket.
ALTER TABLE tickets ADD COLUMN request_hash VARCHAR(64);

-- 5. Support's internal note on a ticket (NOTE): an email about a ticket from an address that isn't the one on it.
--    Never shown in the person's app nor sent anywhere. VARCHAR(3) to (4) is only a change of limit (no rewrite); the
--    wider check is added NOT VALID and checked for the existing rows in V111.
ALTER TABLE ticket_messages DROP CONSTRAINT ticket_messages_direction_check;
ALTER TABLE ticket_messages ALTER COLUMN direction TYPE VARCHAR(4);
ALTER TABLE ticket_messages ADD CONSTRAINT ticket_messages_direction_check
    CHECK (direction IN ('IN', 'OUT', 'NOTE')) NOT VALID;
