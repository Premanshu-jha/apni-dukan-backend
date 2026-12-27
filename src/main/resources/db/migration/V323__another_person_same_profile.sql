-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Bookings of customers who chose a woman, when the owner gives the person's profile another name and doesn't say that it is the same
-- person (SalonSetupService.updateStaff): the booking counts as given to somebody else.
--
-- asked_name: whom they chose, once her profile (requested_staff_id) is somebody else's; NULL: she is still there. other_person_id: the
-- one it is with became somebody else after it came to them; like woman_yes_id only ever compared with staff_id. Two nullable columns: no
-- rewrite, no reading. Neither is looked up by: no index. An older server ignores them.
ALTER TABLE appointments ADD COLUMN asked_name VARCHAR(60);
ALTER TABLE appointments ADD COLUMN other_person_id UUID;
