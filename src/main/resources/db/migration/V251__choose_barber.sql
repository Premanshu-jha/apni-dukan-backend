-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Choose a barber (docs/round-2026-12/api.md, part 2). This file locks appointments and nothing else; the key to
-- salon_staff is V252's. The app locks a barber and then reads his bookings, and a booking being made locks his row
-- first: with both tables in one file, one of them would meet it in the other order and the two wait for each other.
--
-- requested_staff_id: the barber the customer asked for when booking; null = "Any barber" (every booking before this,
-- and every one from an older app). It stays when the salon gives the booking to someone else (staff_id is who it is
-- with now). barber_kept_id: given to another barber, and the customer answered "keep it": the barber they said it
-- about. Cleared whenever the booking goes to another barber or another is asked for, so they are asked again; only ever
-- compared with staff_id, so no key. Nullable columns without a default: no rewrite. The check is added NOT VALID, so this short lock isn't held
-- while every appointment is read; V254 validates it. Neither is looked up by: no index.
ALTER TABLE appointments ADD COLUMN requested_staff_id UUID;
ALTER TABLE appointments ADD COLUMN barber_kept_id UUID;
ALTER TABLE appointments ADD CONSTRAINT ck_appointments_requested_booking
    CHECK (requested_staff_id IS NULL OR kind = 'BOOKING') NOT VALID;
