SET LOCAL lock_timeout = '3s';

-- V272's check, validated on its own (SHARE UPDATE EXCLUSIVE: messages go on being queued while it reads).
ALTER TABLE whatsapp_messages VALIDATE CONSTRAINT ck_whatsapp_messages_delivery;
