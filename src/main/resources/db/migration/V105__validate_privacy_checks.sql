-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The check added NOT VALID in V103, now checked for the existing rows too (none is retired yet, so all pass).
-- VALIDATE reads every row but takes only a SHARE UPDATE EXCLUSIVE lock: reads and writes of shops go on meanwhile.
ALTER TABLE shops VALIDATE CONSTRAINT ck_shops_retired_only_closed;
-- The same for the leads' checks (no lead is forgotten yet, and every event's field is one of the old ones).
ALTER TABLE leads VALIDATE CONSTRAINT ck_leads_forgotten;
ALTER TABLE lead_events VALIDATE CONSTRAINT lead_events_field_check;
