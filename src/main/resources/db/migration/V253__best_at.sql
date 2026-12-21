-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "Best at": up to 3 of the services a barber does, ticked by the owner. Kept on the row that says he does it, so it
-- goes by itself when he no longer does. The constant default is stored once (no rewrite), and an older copy of the
-- backend still running inserts rows without it. Not in the history table (StaffSkill.bestAt is @NotAudited).
ALTER TABLE staff_services ADD COLUMN best_at BOOLEAN NOT NULL DEFAULT false;
