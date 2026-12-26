SET LOCAL lock_timeout = '3s';

-- "Which number can customers call?" (NumberNotices): what an owner without one was told, so that each goes once, whichever server is
-- first. A salon's next owner is told again. It goes when he leaves the salon, and with the salon.
--
--   kind   NOTICE, on the day the policy that says so is in force; REMINDER, 2 days before the salon stops taking bookings
--   about  the policy's version, or the day it stops: another day set later has a reminder of its own
CREATE TABLE salon_number_notices (
    shop_id   UUID         NOT NULL REFERENCES shops (id),
    owner_id  UUID         NOT NULL REFERENCES users (id),
    kind      VARCHAR(10)  NOT NULL CHECK (kind IN ('NOTICE', 'REMINDER')),
    about     DATE         NOT NULL,
    sent_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (shop_id, owner_id, kind, about)
);
