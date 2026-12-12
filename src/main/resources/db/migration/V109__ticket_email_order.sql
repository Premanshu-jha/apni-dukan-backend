-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Ticket emails go out first in, first out. An acknowledgement and a reply queued at the same moment have the same
-- next try and creation time, and the id is random, so the order between them was left to chance. seq is the order
-- they were queued in (TicketEmailJob claims by next try, then seq; the index is built in V110).
-- Added without a default first (no rewrite of the table: existing rows keep NULL, sorted after a new one queued at
-- the same moment, which only matters at an exact tie); the default then numbers every new row.
CREATE SEQUENCE ticket_email_seq;
ALTER TABLE ticket_emails ADD COLUMN seq BIGINT;
ALTER TABLE ticket_emails ALTER COLUMN seq SET DEFAULT nextval('ticket_email_seq');
ALTER SEQUENCE ticket_email_seq OWNED BY ticket_emails.seq;
