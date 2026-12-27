-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- 30 more free days, given by a super admin (FreeDays): once a salon, which the primary key holds to also when two give them at the same
-- moment. new_customers: how many people had booked it for the first time through Clozest; above 0 a second reason is needed.
CREATE TABLE salon_free_days (
    shop_id          UUID          PRIMARY KEY REFERENCES shops (id),
    given_at         TIMESTAMPTZ   NOT NULL,
    given_by         UUID          NOT NULL REFERENCES users (id),
    reason           VARCHAR(300)  NOT NULL,
    override_reason  VARCHAR(300),
    new_customers    INTEGER       NOT NULL CHECK (new_customers >= 0),
    trial_before     TIMESTAMPTZ   NOT NULL,
    trial_until      TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_salon_free_days_override CHECK (new_customers = 0 OR override_reason IS NOT NULL),
    CONSTRAINT ck_salon_free_days_until CHECK (trial_until > trial_before)
);
