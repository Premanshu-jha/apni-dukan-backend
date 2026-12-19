-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Choose a barber (docs/round-2026-12/api.md, part 2).
--
-- 1. The barber the customer asked for when booking; null = "Any barber" (every booking before this, and every one from
--    an older app). It stays when the salon gives the booking to someone else (staff_id is who it is with now). A
--    nullable column without a default: no rewrite. Its key and check are added NOT VALID, so this short lock isn't
--    held while every appointment is read; V252 validates them. Not looked up by: no index (a barber is never
--    deleted, only switched off or removed_at).
ALTER TABLE appointments ADD COLUMN requested_staff_id UUID;
ALTER TABLE appointments ADD CONSTRAINT fk_appointments_requested_staff
    FOREIGN KEY (requested_staff_id) REFERENCES salon_staff (id) NOT VALID;
ALTER TABLE appointments ADD CONSTRAINT ck_appointments_requested_booking
    CHECK (requested_staff_id IS NULL OR kind = 'BOOKING') NOT VALID;

-- 2. "Best at": up to 3 of the services a barber does, ticked by the owner. Kept on the row that says he does it, so it
--    goes by itself when he no longer does. The constant default is stored once (no rewrite), and an older copy of the
--    backend still running inserts rows without it. Not in the history table (StaffSkill.bestAt is @NotAudited).
ALTER TABLE staff_services ADD COLUMN best_at BOOLEAN NOT NULL DEFAULT false;
