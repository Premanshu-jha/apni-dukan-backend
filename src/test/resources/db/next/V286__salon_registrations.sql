-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- What a salon's owner answered to "Do you have any of these?": one paper, none, or not sure. No row: not answered.
-- Customers see it on the salon's page, a GST, Udyam or company number included. The row goes when the salon closes or
-- gets another owner (SalonRegistrationStore.forgetOwner).
--
--   number        only for the three papers whose number is shown; its form was checked, not whose it is
--   answered_by   the owner who said so
--   ask_again_at  only for "not sure": 30 days after the answer
--
-- A new, empty table: its keys take a short lock on shops and users.
CREATE TABLE salon_registrations (
    shop_id       UUID         PRIMARY KEY REFERENCES shops (id),
    kind          VARCHAR(20)  NOT NULL,
    number        VARCHAR(21),
    answered_by   UUID         NOT NULL REFERENCES users (id),
    answered_at   TIMESTAMPTZ  NOT NULL,
    ask_again_at  TIMESTAMPTZ,
    CONSTRAINT ck_salon_registrations_kind CHECK (kind IN ('GST', 'UDYAM', 'COMPANY', 'SHOP_REGISTRATION',
        'TRADE_LICENCE', 'NONE', 'NOT_SURE')),
    CONSTRAINT ck_salon_registrations_number CHECK ((kind IN ('GST', 'UDYAM', 'COMPANY')) = (number IS NOT NULL)),
    CONSTRAINT ck_salon_registrations_ask CHECK ((kind = 'NOT_SURE') = (ask_again_at IS NOT NULL))
);
