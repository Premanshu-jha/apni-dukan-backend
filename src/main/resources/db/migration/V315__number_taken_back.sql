-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The owner wrote to us that he wants no number for customers any more, and our team took it off (SalonChecksDesk). The row stays without
-- any number, so that he isn't asked for one again (NumberNotices) and an old "Show my number" doesn't bring it back; it goes as every
-- answer does, with the owner or the salon, or once he chooses one.
ALTER TABLE salon_public_numbers ADD COLUMN taken_back_at TIMESTAMPTZ;
ALTER TABLE salon_public_numbers ADD CONSTRAINT ck_salon_public_numbers_taken_back
    CHECK (taken_back_at IS NULL OR (NOT same AND number IS NULL AND next_number IS NULL));
