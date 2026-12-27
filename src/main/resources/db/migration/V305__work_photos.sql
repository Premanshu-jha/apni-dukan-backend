SET LOCAL lock_timeout = '3s';

-- "Our work": up to 12 photos an owner shows of his salon's own work, each with a service (WorkPhotos). No customer sees one
-- before it was checked (salon_page_checks, V303). Every change is under the salon's calendar lock, then the photo's row; what a
-- customer or our team does with one photo takes only its row.
--
--   print         the uploaded file's fingerprint (SHA-256): one refused, hidden or taken off can't come back as another photo
--   agreed_at     when he ticked "All my own work. Everyone in these photos is 18 or older and agreed to them on Clozest."
--   state         CHECKING, ON, REFUSED (by the check, or taken off by our team: reason), HIDDEN (a customer told us: hidden_for)
--   place         the order to show them in; the smallest is first
--   check_id      its check
--   fine_me, fine_minor  our team looked and put it back: "This is me", or "under 18", can't hide it by itself again
--   removed_at    the owner took it away; its row stays a while (SalonPageCleanupJob), its file goes at once
CREATE TABLE salon_work_photos (
    id           UUID          PRIMARY KEY,
    shop_id      UUID          NOT NULL REFERENCES shops (id),
    owner_id     UUID          NOT NULL REFERENCES users (id),
    file_id      UUID          NOT NULL,
    print        VARCHAR(64)   NOT NULL,
    service_id   UUID          NOT NULL REFERENCES salon_services (id),
    place        INTEGER       NOT NULL,
    state        VARCHAR(10)   NOT NULL,
    reason       VARCHAR(20),
    hidden_for   VARCHAR(20),
    hidden_at    TIMESTAMPTZ,
    fine_me      BOOLEAN       NOT NULL DEFAULT false,
    fine_minor   BOOLEAN       NOT NULL DEFAULT false,
    reply        VARCHAR(500),
    replied_at   TIMESTAMPTZ,
    check_id     UUID          NOT NULL,
    agreed_at    TIMESTAMPTZ   NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL,
    removed_at   TIMESTAMPTZ,
    CONSTRAINT ck_salon_work_photos_state CHECK (state IN ('CHECKING', 'ON', 'REFUSED', 'HIDDEN')),
    CONSTRAINT ck_salon_work_photos_refused CHECK ((state = 'REFUSED') = (reason IS NOT NULL)),
    CONSTRAINT ck_salon_work_photos_hidden CHECK ((state = 'HIDDEN') = (hidden_for IS NOT NULL) AND (hidden_for IS NULL) = (hidden_at IS NULL))
);
-- One file is one photo, however often "Send" is tapped
CREATE UNIQUE INDEX ux_salon_work_photos_file ON salon_work_photos (file_id) WHERE removed_at IS NULL;
CREATE INDEX ix_salon_work_photos_shop ON salon_work_photos (shop_id, place) WHERE removed_at IS NULL;
CREATE INDEX ix_salon_work_photos_print ON salon_work_photos (print) WHERE state IN ('REFUSED', 'HIDDEN');
CREATE INDEX ix_salon_work_photos_removed ON salon_work_photos (removed_at) WHERE removed_at IS NOT NULL;

-- What customers told us of a photo, one row a person and photo. Who it was is for our team only.
--
--   hid       it hid the photo at once
--   verdict   once our team looked: RIGHT, FINE (put back, nobody's fault), FALSE (the next one of this person is looked at first),
--             REMOVED (the owner took the photo away before)
--   was_false stays when the person tells us something worse of the same photo later
--   told_at   when the super admins got an email about it
CREATE TABLE salon_work_photo_reports (
    photo_id    UUID          NOT NULL REFERENCES salon_work_photos (id) ON DELETE CASCADE,
    user_id     UUID          NOT NULL REFERENCES users (id),
    shop_id     UUID          NOT NULL,
    reason      VARCHAR(20)   NOT NULL,
    hid         BOOLEAN       NOT NULL DEFAULT false,
    at          TIMESTAMPTZ   NOT NULL,
    told_at     TIMESTAMPTZ,
    verdict     VARCHAR(10),
    was_false   BOOLEAN       NOT NULL DEFAULT false,
    decided_at  TIMESTAMPTZ,
    PRIMARY KEY (photo_id, user_id),
    CONSTRAINT ck_salon_work_photo_reports_verdict CHECK (verdict IN ('RIGHT', 'FINE', 'FALSE', 'REMOVED')),
    CONSTRAINT ck_salon_work_photo_reports_decided CHECK ((verdict IS NULL) = (decided_at IS NULL))
);
CREATE INDEX ix_salon_work_photo_reports_open ON salon_work_photo_reports (at) WHERE verdict IS NULL;
CREATE INDEX ix_salon_work_photo_reports_untold ON salon_work_photo_reports (at) WHERE told_at IS NULL;
CREATE INDEX ix_salon_work_photo_reports_user ON salon_work_photo_reports (user_id);
CREATE INDEX ix_salon_work_photo_reports_decided ON salon_work_photo_reports (decided_at) WHERE verdict IS NOT NULL;

CREATE TRIGGER tr_salon_work_photos_versions_ins AFTER INSERT ON salon_work_photos REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE TRIGGER tr_salon_work_photos_versions_upd AFTER UPDATE ON salon_work_photos REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE CONSTRAINT TRIGGER tr_salon_work_photos_versions_flush AFTER INSERT OR UPDATE ON salon_work_photos
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION salon_versions_flush();
