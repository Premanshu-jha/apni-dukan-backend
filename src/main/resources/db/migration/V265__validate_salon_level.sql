SET LOCAL lock_timeout = '3s';

-- V263's key and checks, validated on their own (SHARE UPDATE EXCLUSIVE: shops go on being changed while it reads).
ALTER TABLE shops VALIDATE CONSTRAINT fk_shops_brand;
ALTER TABLE shops VALIDATE CONSTRAINT ck_shops_level;
ALTER TABLE shops VALIDATE CONSTRAINT ck_shops_level_requested;
