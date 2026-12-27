-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- An email nobody typed: the reply with the ticket's number to a new email to support. Its headers say so (Auto-Submitted), so that
-- another mailbox's automatic reply never answers it. A constant default: no rewrite.
ALTER TABLE ticket_emails ADD COLUMN automatic BOOLEAN NOT NULL DEFAULT false;
