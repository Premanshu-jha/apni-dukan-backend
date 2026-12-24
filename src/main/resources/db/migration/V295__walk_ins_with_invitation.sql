-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- walk_ins: the owner's choice with the invitation, that this person may add walk-ins. Given when they accept
-- (walk_in_access); means nothing after that. Never true in a kirana.
ALTER TABLE shop_invites ADD COLUMN walk_ins BOOLEAN NOT NULL DEFAULT false;
