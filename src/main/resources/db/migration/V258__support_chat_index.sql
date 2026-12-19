-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: messages go on being
-- written while it builds. If it fails, see V24 and "Database changes" in the README (the DROP lets the file run again).
SET lock_timeout = 0;

-- A person's message by the app's own id: the same send twice is one, also on two servers at once.
DROP INDEX CONCURRENTLY IF EXISTS ux_ticket_messages_client;
CREATE UNIQUE INDEX CONCURRENTLY ux_ticket_messages_client ON ticket_messages (author_id, client_message_id)
    WHERE client_message_id IS NOT NULL;
