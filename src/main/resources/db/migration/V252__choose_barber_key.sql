-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The key of V251's requested_staff_id, NOT VALID (V254 validates it). salon_staff is locked first, as the app locks a
-- barber before his bookings. Neither lock stops a read. No index: a barber is never deleted, only switched off or
-- removed_at. staff_services is changed on its own in V253.
LOCK TABLE salon_staff IN SHARE ROW EXCLUSIVE MODE;
ALTER TABLE appointments ADD CONSTRAINT fk_appointments_requested_staff
    FOREIGN KEY (requested_staff_id) REFERENCES salon_staff (id) NOT VALID;
