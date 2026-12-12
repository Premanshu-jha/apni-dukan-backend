-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The checks added NOT VALID in V106, now checked for the existing tickets too (all EMAIL, CUSTOMER or PARTNER with
-- no WhatsApp number, so all pass). VALIDATE takes only a SHARE UPDATE EXCLUSIVE lock: reads and writes go on.
ALTER TABLE tickets VALIDATE CONSTRAINT tickets_source_check;
ALTER TABLE tickets VALIDATE CONSTRAINT ck_tickets_requester_phone;
ALTER TABLE retained_personal_data VALIDATE CONSTRAINT retained_personal_data_subject_kind_check;
