SET LOCAL lock_timeout = '3s';

-- "How to find us" (V303) that our team took off a salon's page: the same words aren't taken again (SalonPages.landmark)
ALTER TABLE salon_pages ADD COLUMN landmark_off VARCHAR(60);
