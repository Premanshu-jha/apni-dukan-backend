-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Bookings whose customer chose a woman (SalonDayService.reassign): the salon gives one to somebody else only after asking the customer.
--
-- woman_chosen: who was asked for (requested_staff_id) was told to customers as a woman then. Kept here, because that can be taken back
-- or hidden later. woman_yes_id: the one the salon gave it to, saying that the customer agreed; like barber_kept_id only ever compared
-- with staff_id. A constant default and a nullable column: no rewrite, no reading. Neither is looked up by: no index.
ALTER TABLE appointments ADD COLUMN woman_chosen BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE appointments ADD COLUMN woman_yes_id UUID;
