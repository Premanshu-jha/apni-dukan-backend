SET LOCAL lock_timeout = '3s';

-- V255's checks, validated on their own (SHARE UPDATE EXCLUSIVE: messages go on being written while it reads).
ALTER TABLE ticket_messages VALIDATE CONSTRAINT ck_ticket_messages_topic;
ALTER TABLE tickets VALIDATE CONSTRAINT ck_tickets_topic;
