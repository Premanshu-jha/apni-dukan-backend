-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "Tell me when one opens" (customer app: a chat message from the screen salons/tell-me): such a request is a ticket of its own, listed
-- for our team with the place she wrote. A fixed default: no row is written, the lock is held for a moment.
ALTER TABLE tickets ADD COLUMN tell_me BOOLEAN NOT NULL DEFAULT false;
