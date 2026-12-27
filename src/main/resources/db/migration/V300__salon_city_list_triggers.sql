SET LOCAL lock_timeout = '3s';

-- salon_list follows every change in the transaction that makes it, at commit, by one path: a change moves the salon's
-- setup_version (V17, V21: a deferred trigger, after every other lock), and that makes the row anew. A change of the shop itself
-- (its name, place, status, kind, brand) and of its price group now moves setup_version too, instead of making the row by a
-- trigger of its own: two ways in would take the counter's row and the list's lock in either order, and could deadlock.
-- If the row can't be made, the change isn't saved either: the list is never quietly wrong.

-- The new table first: nobody else holds it
CREATE TRIGGER tr_salon_price_groups_versions_ins AFTER INSERT ON salon_price_groups REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE TRIGGER tr_salon_price_groups_versions_upd AFTER UPDATE ON salon_price_groups REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new('true');
CREATE CONSTRAINT TRIGGER tr_salon_price_groups_versions_flush AFTER INSERT OR UPDATE ON salon_price_groups
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION salon_versions_flush();

CREATE FUNCTION salon_list_from_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM salon_list_refresh(NEW.shop_id);
    RETURN NULL;
END $$;

-- Transition tables: only what the list shows counts (most changes of a shop are something else), and only salons
CREATE FUNCTION salon_versions_from_new_shops() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM salon_versions_touch(ARRAY(SELECT n.id FROM new_rows n WHERE n.type = 'SALON' AND n.status = 'APPROVED'), true);
    RETURN NULL;
END $$;

CREATE FUNCTION salon_versions_from_changed_shops() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM salon_versions_touch(ARRAY(SELECT n.id FROM new_rows n JOIN old_rows o ON o.id = n.id
        WHERE (n.type = 'SALON' OR o.type = 'SALON') AND (n.status = 'APPROVED' OR o.status = 'APPROVED')
            AND (n.name, n.pincode, n.latitude, n.longitude, n.status, n.type, n.category, n.level, n.brand_id)
            IS DISTINCT FROM (o.name, o.pincode, o.latitude, o.longitude, o.status, o.type, o.category, o.level, o.brand_id)),
        true);
    RETURN NULL;
END $$;

CREATE FUNCTION salon_list_forget_shops() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM salon_list WHERE shop_id IN (SELECT id FROM old_rows);
    RETURN NULL;
END $$;

-- The two busy tables last: each lock is held only until the commit right after
CREATE TRIGGER tr_shops_versions_ins AFTER INSERT ON shops REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_new_shops();
CREATE TRIGGER tr_shops_versions_upd AFTER UPDATE ON shops REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_versions_from_changed_shops();
CREATE TRIGGER tr_shops_salon_list_del AFTER DELETE ON shops REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION salon_list_forget_shops();
CREATE CONSTRAINT TRIGGER tr_shops_versions_flush AFTER INSERT OR UPDATE ON shops
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.type = 'SALON') EXECUTE FUNCTION salon_versions_flush();

CREATE TRIGGER tr_salon_versions_list_ins AFTER INSERT ON salon_versions
    FOR EACH ROW EXECUTE FUNCTION salon_list_from_version();
CREATE TRIGGER tr_salon_versions_list_upd AFTER UPDATE ON salon_versions
    FOR EACH ROW WHEN (NEW.setup_version <> OLD.setup_version) EXECUTE FUNCTION salon_list_from_version();
