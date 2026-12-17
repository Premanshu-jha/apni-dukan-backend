SET LOCAL lock_timeout = '3s';

-- Re-check panel (Siddharth's F1): how far a background job has got, so its next round reads only what is new since
-- then instead of every old row again. One row per job, written only after a round finished (a round that stopped
-- half-way reads its whole stretch again next time).
--   name: the job's mark ("walk-in-keep": WalkInRetentionJob's 12-month delete of walk-in numbers)
--   mark: everything before it is done (for walk-in-keep: every number whose latest walk-in at a salon is older than
--         it went); the next round starts a little before it (WalkInRetentionJob.MARK_OVERLAP says how far)
-- A new, empty table: nothing is rewritten or locked for long.
CREATE TABLE job_marks (
    name        VARCHAR(40)  PRIMARY KEY,
    mark        TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL
);
