-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Two nullable columns (no default, no rewrite: instant on a big table).
--
-- 1. The app a message was written in, beside the screen it came from (about): a customer can add to a partner
--    ticket of theirs, so the ticket's source doesn't say which app's screen "about" names. CUSTOMER or PARTNER (set
--    by TicketService only when about is set); null for older rows, which the admin names from the ticket's source.
ALTER TABLE ticket_messages ADD COLUMN about_app VARCHAR(10);

-- 2. The other ticket an event is about (MOVED_OUT: the new ticket the messages went to), so the person's app links it
--    without reading the event's words; null for older events, which still name it in the text ("… moved to CLZ-1050").
ALTER TABLE ticket_events ADD COLUMN ref_ticket_id UUID;
