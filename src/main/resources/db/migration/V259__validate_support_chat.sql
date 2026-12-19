SET LOCAL lock_timeout = '3s';

-- V257's checks, validated on their own (SHARE UPDATE EXCLUSIVE: messages go on being written while it reads).
ALTER TABLE tickets VALIDATE CONSTRAINT ck_tickets_topic;
ALTER TABLE ticket_messages VALIDATE CONSTRAINT ck_ticket_messages_topic;
