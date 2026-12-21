SET LOCAL lock_timeout = '3s';

-- V267's checks, validated on their own (SHARE UPDATE EXCLUSIVE: messages go on being queued while it reads).
ALTER TABLE whatsapp_messages VALIDATE CONSTRAINT ck_whatsapp_messages_kind;
ALTER TABLE whatsapp_messages VALIDATE CONSTRAINT ck_whatsapp_messages_status;
