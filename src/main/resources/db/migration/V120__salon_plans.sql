SET LOCAL lock_timeout = '3s';

-- Each salon's plan (Clozest Start, Grow, Pro), which decides the graphs its Dashboard is sent (SalonDashboard). The
-- three plans launch together later: until then nothing writes this table, and a salon without a row has the
-- default plan (app.dashboard.default-plan, START). Prices, Razorpay and Google Play are not touched by it.
--   changed_by: who set it (an admin, later the plan checkout); no foreign key (users rows are never deleted).
-- No foreign key to shops either: a new small table, and shops rows are never deleted.
CREATE TABLE salon_plans (
    shop_id     UUID         PRIMARY KEY,
    plan        VARCHAR(5)   NOT NULL CHECK (plan IN ('START', 'GROW', 'PRO')),
    changed_at  TIMESTAMPTZ  NOT NULL,
    changed_by  UUID
);
