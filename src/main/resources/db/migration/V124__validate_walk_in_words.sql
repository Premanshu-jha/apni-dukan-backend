-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The check added NOT VALID in V123, now checked for the existing walk-ins too (V123 gave every yes its words, so all
-- pass). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock, in its own transaction: walk-ins go on being added.
ALTER TABLE walk_in_contacts VALIDATE CONSTRAINT ck_walk_in_contacts_words;
