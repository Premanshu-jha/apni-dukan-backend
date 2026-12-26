-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Which person a profile is. The number goes up when the owner says that somebody else has the profile now (SalonSetupService.updateStaff);
-- customers' apps send back the one they showed, and another one now is refused (409 PERSON_CHANGED). salon_staff_former: who it was
-- before, for the bookings and visits of that time. A constant default and nullable columns: no rewrite. An older server ignores them.
CREATE TABLE salon_staff_former (
    staff_id    UUID         NOT NULL REFERENCES salon_staff (id),
    person_no   INTEGER      NOT NULL,
    name        VARCHAR(60)  NOT NULL,
    until       TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (staff_id, person_no)
);

-- With asked_name (V323): that person's number.
ALTER TABLE appointments ADD COLUMN asked_person INTEGER;

ALTER TABLE salon_staff ADD COLUMN person_no INTEGER NOT NULL DEFAULT 1;
ALTER TABLE salon_staff_aud ADD COLUMN person_no INTEGER;
