SET LOCAL lock_timeout = '3s';

-- "Your booking was ₹250. Did you pay more?", asked with the rating of a visit (PriceAnswers). For our team only: the salon never
-- sees an answer, nor that somebody answered; we ask it, without names, when several people say yes. Kept 90 days
-- (SalonPageCleanupJob), and no longer than the account.
CREATE TABLE salon_price_answers (
    appointment_id  UUID         PRIMARY KEY REFERENCES appointments (id),
    shop_id         UUID         NOT NULL REFERENCES shops (id),
    customer_id     UUID         NOT NULL REFERENCES users (id),
    answer          VARCHAR(15)  NOT NULL CHECK (answer IN ('NO', 'YES', 'ADDED_SERVICE')),
    at              TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_salon_price_answers_at ON salon_price_answers (at);
CREATE INDEX ix_salon_price_answers_shop ON salon_price_answers (shop_id, at);
CREATE INDEX ix_salon_price_answers_customer ON salon_price_answers (customer_id);

-- What our team did last about a salon's answers: ASKED the owner, EXPLAINED (answers up to then don't count any more), LATER (not
-- shown again until then). Every step is in salon_page_decisions.
CREATE TABLE salon_price_checks (
    shop_id  UUID         PRIMARY KEY REFERENCES shops (id),
    what     VARCHAR(10)  NOT NULL CHECK (what IN ('ASKED', 'EXPLAINED', 'LATER')),
    by_user  UUID         NOT NULL REFERENCES users (id),
    at       TIMESTAMPTZ  NOT NULL
);
