-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Which person a profile is. The number goes up when the owner says that somebody else has the profile now (SalonSetupService.updateStaff);
-- customers' apps send back the one they showed, and another one now is refused (409 PERSON_CHANGED). salon_staff_former: who it was
-- before, for the bookings and visits of that time. A constant default and nullable columns: no rewrite. An older server ignores them.
-- Both busy tables at once, or neither: a booking reads salon_staff and writes appointments, so waiting for one while holding the other, or
-- three seconds behind somebody's open read, would hold every booking up. Each try waits a fifth of a second at most, then lets go of
-- everything and rests, up to 20 times.
DO $$
BEGIN
    FOR i IN 1..20 LOOP
        BEGIN
            SET LOCAL lock_timeout = '200ms';
            LOCK TABLE salon_staff IN ACCESS EXCLUSIVE MODE;
            LOCK TABLE appointments IN ACCESS EXCLUSIVE MODE;
            SET LOCAL lock_timeout = '3s';
            RETURN;
        EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
            PERFORM pg_sleep(0.5);
        END;
    END LOOP;
    RAISE EXCEPTION 'lock timeout: salon_staff or appointments is being read all the time. Close open windows and run this again'
        USING ERRCODE = 'lock_not_available';
END $$;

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
