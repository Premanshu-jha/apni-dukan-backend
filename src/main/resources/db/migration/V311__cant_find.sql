-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- "I can't find the salon" (CantFind): one row for each time a booking has. Every change of a row is made while the booking's own row is
-- locked, so sending, answering, starting, cancelling and the no-show are one after the other.
--
--   starts_at     the booking's start then: one moved to another time may send again
--   sent_at       first; last_sent_at: again, once, when nobody answered
--   seen_at       the salon had it on a screen
--   moved_at      it was moved to a later time although it was too late for that; once a booking
--   not_counted   missed, or cancelled late, and it doesn't count, because nobody answered
-- Kept 90 days, and no longer than the account (SalonPageCleanupJob, SalonAccountDeletion).
CREATE TABLE salon_cant_find (
    appointment_id  UUID         NOT NULL REFERENCES appointments (id),
    starts_at       TIMESTAMPTZ  NOT NULL,
    shop_id         UUID         NOT NULL REFERENCES shops (id),
    customer_id     UUID         NOT NULL REFERENCES users (id),
    sent_at         TIMESTAMPTZ  NOT NULL,
    last_sent_at    TIMESTAMPTZ  NOT NULL,
    times           SMALLINT     NOT NULL DEFAULT 1 CHECK (times IN (1, 2)),
    seen_at         TIMESTAMPTZ,
    answer          VARCHAR(10)  CHECK (answer IN ('COMING_OUT', 'WILL_CALL')),
    answered_at     TIMESTAMPTZ,
    answered_by     UUID         REFERENCES users (id),
    moved_at        TIMESTAMPTZ,
    not_counted     BOOLEAN      NOT NULL DEFAULT false,
    PRIMARY KEY (appointment_id, starts_at),
    CONSTRAINT ck_salon_cant_find_answer CHECK ((answer IS NULL) = (answered_at IS NULL)),
    CONSTRAINT ck_salon_cant_find_free CHECK (NOT not_counted OR answer IS NULL)
);
CREATE INDEX ix_salon_cant_find_shop ON salon_cant_find (shop_id, starts_at);
CREATE INDEX ix_salon_cant_find_customer ON salon_cant_find (customer_id);
CREATE INDEX ix_salon_cant_find_starts ON salon_cant_find (starts_at);

-- The booking that last didn't count for a customer: one in 90 days. One row a customer, so two at once can't both have it.
CREATE TABLE salon_cant_find_free (
    customer_id     UUID         PRIMARY KEY REFERENCES users (id),
    appointment_id  UUID         NOT NULL REFERENCES appointments (id),
    starts_at       TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_salon_cant_find_free_starts ON salon_cant_find_free (starts_at);
