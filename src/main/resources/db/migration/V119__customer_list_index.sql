-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: bookings and
-- walk-ins go on being written while it builds. If a build fails, see V24 and "Database changes" in the README (the
-- DROP lets the file run again).
SET lock_timeout = 0;

-- Customers (SalonCustomers): a salon's completed visits, read as one index range of the salon instead of every
-- booking, walk-in and break it ever had. It carries who came (customer_id for a booking, the typed guest_name for
-- a walk-in) and the barber, so the list's scan of the visits reads the index alone (an index-only scan, once
-- vacuum has marked the pages; Postgres's autovacuum does that by itself). Only COMPLETED rows: a small part of the
-- table, and a visit becomes COMPLETED once and stays so.
DROP INDEX CONCURRENTLY IF EXISTS ix_appointments_shop_completed;
CREATE INDEX CONCURRENTLY ix_appointments_shop_completed ON appointments (shop_id, starts_at)
    INCLUDE (id, kind, customer_id, guest_name, staff_id) WHERE status = 'COMPLETED';
