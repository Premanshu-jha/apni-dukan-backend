SET LOCAL lock_timeout = '3s';

-- V254's checks, validated on their own (SHARE UPDATE EXCLUSIVE: shops go on being changed while it reads).
ALTER TABLE shops VALIDATE CONSTRAINT ck_shops_category;
ALTER TABLE shops VALIDATE CONSTRAINT ck_shops_staff_count;
