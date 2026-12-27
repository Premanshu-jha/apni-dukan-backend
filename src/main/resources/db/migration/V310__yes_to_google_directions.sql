SET LOCAL lock_timeout = '3s';

-- "To show the way, your location and the salon's go to Google." → "Show the way" (Directions): a customer's yes, and since when. Taken
-- back, the row goes; so it does with the account. Never where they were, nor which salon they looked for.
CREATE TABLE directions_yes (
    user_id  UUID         PRIMARY KEY REFERENCES users (id),
    since    TIMESTAMPTZ  NOT NULL
);
