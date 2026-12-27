-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A customer whose online booking is paused deletes the account, or moves it to another number: the pause stays on the number until it
-- ends (BookingPauses), at most 30 days. number_mark is a keyed hash (HMAC-SHA256 under PRIVACY_VAULT_KEY): nobody reads a number from
-- it, and it names no account. Deleted once it is over (SalonPageCleanupJob).
CREATE TABLE booking_paused_numbers (
    number_mark  VARCHAR(64)  PRIMARY KEY,
    until        TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_booking_paused_numbers_until ON booking_paused_numbers (until);
