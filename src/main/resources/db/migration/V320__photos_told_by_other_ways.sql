SET LOCAL lock_timeout = '3s';

-- What our team was told of a work photo by email, phone or chat stands beside what customers tell us in the app (V305):
--
--   how      APP, EMAIL, PHONE or CHAT. Only APP has a user_id: of the others we keep no name
--   by_user  who of our team wrote it down; at is when we were told, so the due time runs from there
--   note     a ticket's number
ALTER TABLE salon_work_photo_reports ADD COLUMN id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE salon_work_photo_reports DROP CONSTRAINT salon_work_photo_reports_pkey;
ALTER TABLE salon_work_photo_reports ADD PRIMARY KEY (id);
ALTER TABLE salon_work_photo_reports ALTER COLUMN user_id DROP NOT NULL;
ALTER TABLE salon_work_photo_reports
    ADD COLUMN how     VARCHAR(5)  NOT NULL DEFAULT 'APP',
    ADD COLUMN by_user UUID        REFERENCES users (id),
    ADD COLUMN note    VARCHAR(300),
    ADD CONSTRAINT ck_salon_work_photo_reports_how CHECK (how IN ('APP', 'EMAIL', 'PHONE', 'CHAT') AND (how = 'APP') = (user_id IS NOT NULL)
        AND (how = 'APP') = (by_user IS NULL));
-- One report a person and photo, as before; and the same way and reason once until we decided
CREATE UNIQUE INDEX ux_salon_work_photo_reports_person ON salon_work_photo_reports (photo_id, user_id);
CREATE UNIQUE INDEX ux_salon_work_photo_reports_told ON salon_work_photo_reports (photo_id, how, reason) WHERE user_id IS NULL AND verdict IS NULL;
