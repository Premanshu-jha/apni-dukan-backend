-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: bookings go on
-- being made and completed while it builds. If a build fails, see V24 and "Database changes" in the README (the DROP
-- lets the file run again).
SET lock_timeout = 0;

-- F4: the own gap reads an online customer's latest completed visits at the salon (VisitFollowUpStore.BOOKING_VISITS,
-- latest start first, at most 50) in this index's order, so its LIMIT limits the reads (ix_appointments_customer
-- has neither the salon nor the status: every visit of the customer was read and sorted).
DROP INDEX CONCURRENTLY IF EXISTS ix_appointments_customer_done;
CREATE INDEX CONCURRENTLY ix_appointments_customer_done ON appointments (shop_id, customer_id, starts_at DESC)
    WHERE status = 'COMPLETED' AND customer_id IS NOT NULL;
