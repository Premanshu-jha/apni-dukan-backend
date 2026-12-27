-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- The public copies of work photos, for the salon's web page (PublicPhotosJob, V288): one that comes on, is hidden, refused or taken away
-- is looked at in the next round, whoever changed it. The owner's yes to the policy that says the web page shows them, too.
CREATE TRIGGER tr_salon_work_photos_public_put AFTER UPDATE ON salon_work_photos
    FOR EACH ROW WHEN ((OLD.state, OLD.removed_at) IS DISTINCT FROM (NEW.state, NEW.removed_at)) EXECUTE FUNCTION public_photo_check_photo();
CREATE TRIGGER tr_salon_work_photos_public_new AFTER INSERT ON salon_work_photos
    FOR EACH ROW WHEN (NEW.state = 'ON') EXECUTE FUNCTION public_photo_check_photo();
CREATE TRIGGER tr_salon_work_photos_public_del AFTER DELETE ON salon_work_photos
    FOR EACH ROW WHEN (OLD.state = 'ON') EXECUTE FUNCTION public_photo_check_photo();

CREATE FUNCTION public_photo_check_consent() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM public_photo_check(p.shop_id) FROM (SELECT DISTINCT shop_id FROM salon_work_photos WHERE shop_id IN (SELECT m.shop_id FROM
        shop_members m WHERE m.user_id = NEW.user_id AND m.role = 'OWNER') AND removed_at IS NULL) p;
    RETURN NULL;
END $$;
CREATE TRIGGER tr_policy_consents_public_photos AFTER INSERT ON policy_consents
    FOR EACH ROW WHEN (NEW.side = 'PARTNER') EXECUTE FUNCTION public_photo_check_consent();
