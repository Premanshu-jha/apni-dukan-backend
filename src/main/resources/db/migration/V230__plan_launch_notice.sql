SET LOCAL lock_timeout = '3s';

-- The one-time notice to salons about the three plans (Pooja's F5, the backend's G2): PlanLaunchNoticeJob sends it,
-- in batches after start, never here. New tables only: nothing existing is rewritten.

-- When this release went live: the moment this migration ran. Salons created before it get the notice; salons made
-- after it never do (their approval message already names their plan). One row per mark, written once.
CREATE TABLE release_marks (
    name  VARCHAR(40)  PRIMARY KEY,
    at    TIMESTAMPTZ  NOT NULL
);
INSERT INTO release_marks (name, at) VALUES ('plans-launch', now());

-- One row per salon told: the primary key makes it once only, across servers and restarts (the row is written in the
-- same transaction as the notice, and a second insert does nothing).
CREATE TABLE plan_launch_notices (
    shop_id  UUID         PRIMARY KEY,
    sent_at  TIMESTAMPTZ  NOT NULL
);
