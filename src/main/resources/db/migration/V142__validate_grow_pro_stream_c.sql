-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The checks added NOT VALID in V140, now checked for the existing rows too (all pass: no row has a list price without
-- an offer, no summary kind but MORNING and EVENING, no call-back yet). Its own migration, as V106 -> V108: in V140's
-- transaction the scan would run under the ACCESS EXCLUSIVE lock its ALTERs took, with bookings waiting. VALIDATE
-- alone takes only a SHARE UPDATE EXCLUSIVE lock: reads and writes go on while appointment_services is scanned.
ALTER TABLE appointment_services VALIDATE CONSTRAINT ck_appointment_services_offer;
ALTER TABLE salon_summary_sent VALIDATE CONSTRAINT salon_summary_sent_kind_check;
ALTER TABLE salon_summary_done VALIDATE CONSTRAINT salon_summary_done_kind_check;
ALTER TABLE tickets VALIDATE CONSTRAINT ck_tickets_callback;
