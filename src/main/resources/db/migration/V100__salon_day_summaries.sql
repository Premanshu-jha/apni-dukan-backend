SET LOCAL lock_timeout = '3s';

-- The salon's day summaries: "Today: 6 bookings, first at 10:30 AM" in the morning, "Tomorrow: 4 bookings, first at
-- 9:30 AM" in the evening (SalonDaySummaryJob), to the owner, the helpers and each barber with a sign-in.

-- Which salons got which summary for which day: a row is written in the same transaction that queues the salon's
-- messages, so two servers, a restart or a slow round never send one twice. Kept 14 days (the job removes older ones).
CREATE TABLE salon_summary_sent (
    day      DATE        NOT NULL,
    kind     VARCHAR(8)  NOT NULL CHECK (kind IN ('MORNING', 'EVENING')),
    shop_id  UUID        NOT NULL REFERENCES shops (id),
    sent_at  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (day, kind, shop_id)
);

-- A summary's day and kind once a round found no salon left to send it to: the rounds after it (every minute until
-- the window closes) skip the search of the day's bookings. A booking made after that gets no summary that day.
CREATE TABLE salon_summary_done (
    day     DATE       NOT NULL,
    kind    VARCHAR(8) NOT NULL CHECK (kind IN ('MORNING', 'EVENING')),
    done_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (day, kind)
);

-- Someone who switched a summary off (a row only once they changed something: no row = both on).
CREATE TABLE salon_summary_settings (
    user_id    UUID        PRIMARY KEY REFERENCES users (id),
    morning    BOOLEAN     NOT NULL,
    evening    BOOLEAN     NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
