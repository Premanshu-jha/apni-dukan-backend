-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- A walk-in the salon wrote down for somebody who phoned (README "Booked by phone"). A constant default: no rewrite. The check is
-- added NOT VALID and validated in V329 (see V22 and V23). An older server writes none of them and reads them as walk-ins kept for later.
ALTER TABLE appointments
    ADD COLUMN by_phone BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_appointments_by_phone CHECK (NOT by_phone OR kind = 'WALK_IN') NOT VALID;

-- V325's function, now that the column is there: taking one of these off (also to write it down for another time) treats the caller's
-- loyalty reward as the salon's cancel of an online booking does: after its last day it is good for 30 more days.
CREATE OR REPLACE FUNCTION loyalty_give_back() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM loyalty_return(r.id, (NEW.kind = 'BOOKING' OR NEW.by_phone) AND NEW.status = 'CANCELLED_BY_SALON', NEW.updated_at)
    FROM loyalty_rewards r WHERE r.appointment_id = NEW.id AND r.status = 'HELD';
    RETURN NULL;
END $$;
