SET LOCAL lock_timeout = '3s';

-- V251's check and V252's key, validated on their own (SHARE UPDATE EXCLUSIVE: bookings go on while it reads).
ALTER TABLE appointments VALIDATE CONSTRAINT fk_appointments_requested_staff;
ALTER TABLE appointments VALIDATE CONSTRAINT ck_appointments_requested_booking;
