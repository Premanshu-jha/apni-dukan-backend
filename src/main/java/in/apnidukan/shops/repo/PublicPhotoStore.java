package in.apnidukan.shops.repo;

import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.shops.domain.PhotoKind;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** public_photos and public_photo_checks (V288). Every time here is the database's own. */
@Repository
public class PublicPhotoStore {

    /** A copy in the public store. @param up it is there */
    public record Copy(UUID fileId, String key, boolean up) {
    }

    /** Where a photo of the salon is seen. */
    public enum Place {
        FRONT, INSIDE,
        /** The owner's own picture, on his card for the next visit; never among the salon's photos. */
        CARD,
        /** One of its work, on its page. */
        WORK
    }

    /** A copy the salon's page may show now. */
    public record Shown(UUID fileId, Place place, String key) {
    }

    /** A salon to look at. @param version as the change that asked for it left it */
    public record Check(UUID shopId, long version, int attempts) {
    }

    /**
     * What customers see of a live salon now: the front photo a person approved last, then the inside ones they approved. A
     * front photo from before photos were checked one by one counts unless it waits for a person or was sent back.
     * And his own picture while it is on the card for the next visit: checked, on, in the plan, not taken off, and
     * its present owner's (an older server may have handed the salon over) (V291).
     * And the photos of its work that are on, its present owner's, once he agreed to the policy that says the web page has them (V313).
     * Parameters: the shop's id, four times, and that policy's version; null: none.
     */
    private static final String SEEN = "SELECT x.file_id, x.place, x.position, x.in_use FROM ("
            + "SELECT " + ShopDirectory.FRONT_PHOTO + " AS file_id, 'FRONT' AS place, 0 AS position, "
            + "true AS in_use FROM shops s WHERE s.id = ? AND s.status = 'APPROVED' AND s.type = 'SALON' "
            + "AND (s.shown_photo_file_id IS NOT NULL OR NOT EXISTS (SELECT 1 FROM shop_photos w WHERE w.shop_id = s.id "
            + "AND w.kind = 'FRONT' AND w.file_id = s.shop_photo_file_id AND w.state <> 'OK')) "
            + "UNION ALL (SELECT p.file_id, 'INSIDE', p.position, p.in_use FROM shop_photos p JOIN shops s ON s.id = p.shop_id "
            + "WHERE p.shop_id = ? AND s.status = 'APPROVED' AND s.type = 'SALON' AND p.kind = 'INSIDE' AND p.shown "
            + "ORDER BY p.position, p.in_use DESC, p.file_id LIMIT " + PhotoKind.INSIDE_MAX + ") "
            + "UNION ALL (SELECT c.photo_file_id, 'CARD', 0, true FROM salon_cards c JOIN shops s ON s.id = c.shop_id "
            + "WHERE c.shop_id = ? AND s.status = 'APPROVED' AND s.type = 'SALON' AND c.is_current AND c.is_on "
            + "AND c.kind = 'NEXT_VISIT' AND c.design = 0 AND c.check_state = 'OK' AND c.taken_off_at IS NULL AND c.hidden_at IS NULL "
            + "AND c.in_plan AND EXISTS (SELECT 1 FROM shop_members m WHERE m.shop_id = c.shop_id AND m.user_id = c.owner_id "
            + "AND m.role = 'OWNER')) "
            + "UNION ALL (SELECT p.file_id, 'WORK', p.place, true FROM salon_work_photos p JOIN shops s ON s.id = p.shop_id JOIN shop_members m "
            + "ON m.shop_id = p.shop_id AND m.user_id = p.owner_id AND m.role = 'OWNER' WHERE p.shop_id = ? AND s.status = 'APPROVED' "
            + "AND s.type = 'SALON' AND p.state = 'ON' AND p.removed_at IS NULL AND EXISTS (SELECT 1 FROM policy_consents pc WHERE "
            + "pc.user_id = p.owner_id AND pc.side = 'PARTNER' AND pc.version >= ?))) x "
            + "WHERE x.file_id IS NOT NULL";

    private static final String SHOWN = "SELECT v.file_id, v.place, c.object_key FROM (" + SEEN + ") v JOIN public_photos c "
            + "ON c.file_id = v.file_id AND c.put_at IS NOT NULL "
            + "ORDER BY CASE v.place WHEN 'FRONT' THEN 0 WHEN 'INSIDE' THEN 1 ELSE 2 END, v.position, v.in_use DESC, v.file_id";

    private final JdbcTemplate jdbc;
    private final NumberNeeded policy;

    /** @param policy the version that names the number names the rest of the web page too */
    public PublicPhotoStore(JdbcTemplate jdbc, NumberNeeded policy) {
        this.jdbc = jdbc;
        this.policy = policy;
    }

    private String version() {
        return policy.version().isEmpty() ? null : policy.version();
    }

    /** The files customers see of this salon now (none unless it is live); one may be in it twice. */
    public List<UUID> seen(UUID shopId) {
        return jdbc.query(SEEN, (rs, i) -> rs.getObject("file_id", UUID.class), shopId, shopId, shopId, shopId, version());
    }

    /**
     * Salons with a work photo that belongs on the web page and has no copy there are looked at again: an older server, which knows no work
     * photos, deleted the copies and called the salon done. Returns how many.
     */
    public int missingWorkPhotos() {
        return jdbc.update("INSERT INTO public_photo_checks (shop_id, due_at) SELECT DISTINCT p.shop_id, now() FROM salon_work_photos p JOIN shops s "
                + "ON s.id = p.shop_id JOIN shop_members m ON m.shop_id = p.shop_id AND m.user_id = p.owner_id AND m.role = 'OWNER' WHERE "
                + "p.state = 'ON' AND p.removed_at IS NULL AND s.status = 'APPROVED' AND s.type = 'SALON' AND EXISTS (SELECT 1 FROM "
                + "policy_consents pc WHERE pc.user_id = p.owner_id AND pc.side = 'PARTNER' AND pc.version >= ?) AND NOT EXISTS (SELECT 1 FROM "
                + "public_photos c WHERE c.file_id = p.file_id AND c.put_at IS NOT NULL) ON CONFLICT (shop_id) DO NOTHING", version());
    }

    /** Of those, the ones whose copy is up, the front one first. */
    public List<Shown> shown(UUID shopId) {
        return jdbc.query(SHOWN, (rs, i) -> new Shown(rs.getObject("file_id", UUID.class),
                Place.valueOf(rs.getString("place")), rs.getString("object_key")), shopId, shopId, shopId, shopId, version());
    }

    public List<Copy> copies(UUID shopId) {
        return jdbc.query("SELECT file_id, object_key, put_at IS NOT NULL AS up FROM public_photos WHERE shop_id = ? "
                + "ORDER BY file_id", (rs, i) -> new Copy(rs.getObject("file_id", UUID.class), rs.getString("object_key"),
                rs.getBoolean("up")), shopId);
    }

    /** Writes the copy's name down before it is made; one written down earlier keeps its name. Returns the name. */
    public String plan(UUID fileId, UUID shopId, String key) {
        jdbc.update("INSERT INTO public_photos (file_id, shop_id, object_key) VALUES (?, ?, ?) ON CONFLICT (file_id) DO "
                + "NOTHING", fileId, shopId, key);
        return jdbc.queryForObject("SELECT object_key FROM public_photos WHERE file_id = ?", String.class, fileId);
    }

    public void up(UUID fileId) {
        jdbc.update("UPDATE public_photos SET put_at = now() WHERE file_id = ?", fileId);
    }

    public void forget(UUID fileId) {
        jdbc.update("DELETE FROM public_photos WHERE file_id = ?", fileId);
    }

    /** Up to {@code max} salons due now, those with copies first (one may have to go), then the newest, taken for {@code minutes}: no other server takes them. */
    public List<Check> claim(int max, int minutes) {
        return jdbc.query("UPDATE public_photo_checks c SET attempts = c.attempts + 1, due_at = now() + make_interval("
                + "mins => ?) FROM (SELECT shop_id FROM public_photo_checks q WHERE due_at <= now() ORDER BY EXISTS (SELECT 1 FROM "
                + "public_photos p WHERE p.shop_id = q.shop_id) DESC, due_at DESC, shop_id "
                + "LIMIT ? FOR UPDATE SKIP LOCKED) d WHERE c.shop_id = d.shop_id RETURNING c.shop_id, c.version, c.attempts",
                (rs, i) -> new Check(rs.getObject("shop_id", UUID.class), rs.getLong("version"), rs.getInt("attempts")),
                minutes, max);
    }

    /** Looked at; one changed meanwhile stays, due at once. */
    public void done(Check c) {
        jdbc.update("DELETE FROM public_photo_checks WHERE shop_id = ? AND version = ?", c.shopId(), c.version());
    }

    public void again(Check c, long minutes) {
        jdbc.update("UPDATE public_photo_checks SET due_at = now() + make_interval(mins => ?) WHERE shop_id = ? "
                + "AND version = ?", (int) minutes, c.shopId(), c.version());
    }
}
