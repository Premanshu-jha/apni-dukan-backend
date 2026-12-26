SET LOCAL lock_timeout = '3s';

-- "Which number can customers call?" (GET /salon/public-number, SalonPublicNumbers): the owner's answer, one a salon.
--
-- Only the answer. That he agreed to customers seeing it is his consent to the policy that says so (policy_consents, from
-- POLICY_PUBLIC_NUMBER_VERSION on), kept there as every consent is: when, from where, which version. The number is on the salon's
-- page only with both.
--
--   same         the number he signs in with, whichever that is at the moment: not copied here
--   number       another one, as it is dialled: 10 digits of a mobile, 0 and 10 digits of a landline
--   next_number  the one he wants instead, until it is confirmed: by a code sent there, or for a landline by our team's call.
--                What customers see stays until then
CREATE TABLE salon_public_numbers (
    shop_id        UUID         PRIMARY KEY REFERENCES shops (id),
    owner_id       UUID         NOT NULL REFERENCES users (id),    -- whose answer: it goes with him
    same           BOOLEAN      NOT NULL DEFAULT false,
    number         VARCHAR(11),
    landline       BOOLEAN      NOT NULL DEFAULT false,
    confirmed_at   TIMESTAMPTZ,
    confirmed_by   UUID         REFERENCES users (id),             -- who of our team called; NULL: a code
    next_number    VARCHAR(11),
    next_landline  BOOLEAN      NOT NULL DEFAULT false,
    next_at        TIMESTAMPTZ,
    refused        BOOLEAN      NOT NULL DEFAULT false,            -- our team called the last landline and it wasn't the salon's
    answered_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_salon_public_numbers_one CHECK (NOT (same AND number IS NOT NULL)),
    CONSTRAINT ck_salon_public_numbers_confirmed CHECK ((number IS NULL) = (confirmed_at IS NULL)),
    CONSTRAINT ck_salon_public_numbers_next CHECK ((next_number IS NULL) = (next_at IS NULL))
);
-- The landlines our team must call, the longest waiting first
CREATE INDEX ix_salon_public_numbers_call ON salon_public_numbers (next_at) WHERE next_landline AND next_number IS NOT NULL;
CREATE INDEX ix_salon_public_numbers_owner ON salon_public_numbers (owner_id);
