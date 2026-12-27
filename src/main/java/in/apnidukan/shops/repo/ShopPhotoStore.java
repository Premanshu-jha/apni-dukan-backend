package in.apnidukan.shops.repo;

import in.apnidukan.shops.domain.PhotoKind;
import in.apnidukan.shops.domain.PhotoState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * A shop's photos one by one (shop_photos, V264). Every change is made while the shop's row is locked, so an owner changing a
 * photo and our team deciding on it run one after the other.
 */
@Repository
public class ShopPhotoStore {

    /** @param fromCamera what the app said; null: it didn't */
    public record Photo(PhotoKind kind, UUID fileId, int position, PhotoState state, List<String> reasons,
                        Boolean fromCamera, boolean inUse, boolean shown) {

        public Photo {
            reasons = List.copyOf(reasons);
        }
    }

    private final JdbcTemplate jdbc;

    public ShopPhotoStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** All of a shop's rows, the inside ones in order (the first part of the primary key; at most a dozen). */
    public List<Photo> of(UUID shopId) {
        return jdbc.query("SELECT * FROM shop_photos WHERE shop_id = ? ORDER BY kind, position, in_use DESC, added_at, "
                + "file_id", (rs, i) -> {
                    java.sql.Array reasons = rs.getArray("reasons");
                    return new Photo(PhotoKind.valueOf(rs.getString("kind")), rs.getObject("file_id", UUID.class),
                            rs.getInt("position"), PhotoState.valueOf(rs.getString("state")),
                            reasons == null ? List.of() : List.of((String[]) reasons.getArray()),
                            (Boolean) rs.getObject("from_camera"), rs.getBoolean("in_use"), rs.getBoolean("shown"));
                }, shopId);
    }

    /**
     * The shop's photo of this kind at this place from now on. One that is there already keeps what our team said of it;
     * what the app says of its camera is kept when it says something.
     */
    public void put(UUID shopId, PhotoKind kind, UUID fileId, int position, PhotoState ifNew, Boolean fromCamera,
                    Instant now) {
        jdbc.update("INSERT INTO shop_photos AS p (shop_id, kind, file_id, position, state, from_camera, in_use, shown, "
                        + "added_at) VALUES (?, ?, ?, ?, ?, ?, true, ?, ?) ON CONFLICT (shop_id, kind, file_id) DO UPDATE "
                        + "SET position = EXCLUDED.position, in_use = true, "
                        + "from_camera = COALESCE(EXCLUDED.from_camera, p.from_camera)",
                shopId, kind.name(), fileId, position, ifNew.name(), fromCamera, ifNew == PhotoState.OK,
                Timestamp.from(now));
    }

    /** These are no longer the owner's; what customers see of them is decided by {@link #dropReplaced}. */
    public void notInUse(UUID shopId, PhotoKind kind, Collection<UUID> keep) {
        jdbc.update("UPDATE shop_photos SET in_use = false WHERE shop_id = ? AND kind = ? AND in_use "
                + "AND NOT (file_id = ANY (CAST(? AS uuid[])))", shopId, kind.name(), array(keep));
    }

    /**
     * Replaced photos go: at once those customers never saw; the others when none of the photos now waits for our team or
     * was sent back (then every photo that took their place is approved, or they were only taken away).
     */
    public void dropReplaced(UUID shopId, PhotoKind kind) {
        jdbc.update("DELETE FROM shop_photos d WHERE d.shop_id = ? AND d.kind = ? AND NOT d.in_use AND (NOT d.shown "
                + "OR NOT EXISTS (SELECT 1 FROM shop_photos w WHERE w.shop_id = d.shop_id AND w.kind = d.kind "
                + "AND w.in_use AND w.state <> 'OK'))", shopId, kind.name());
    }

    /** A person said this photo is fine; customers may see it. */
    public void ok(UUID shopId, PhotoKind kind, UUID fileId) {
        jdbc.update("UPDATE shop_photos SET state = 'OK', reasons = NULL, shown = true WHERE shop_id = ? AND kind = ? "
                + "AND file_id = ?", shopId, kind.name(), fileId);
    }

    /** To take again, for these reasons (PhotoReason names). What customers saw already stays up. */
    public void sendBack(UUID shopId, PhotoKind kind, UUID fileId, List<String> reasons) {
        jdbc.update("UPDATE shop_photos SET state = 'SENT_BACK', reasons = CAST(? AS text[]), shown = false WHERE "
                + "shop_id = ? AND kind = ? AND file_id = ?", "{" + String.join(",", reasons) + "}", shopId, kind.name(),
                fileId);
    }

    /** One the owner replaced already, which customers went on seeing until its successor is approved: gone. */
    public void hidden(UUID shopId, PhotoKind kind, UUID fileId) {
        jdbc.update("UPDATE shop_photos SET shown = false WHERE shop_id = ? AND kind = ? AND file_id = ? AND NOT in_use", shopId, kind.name(), fileId);
        dropReplaced(shopId, kind);
    }

    /** The inside photos customers see, in order: approved ones, with a replaced one until its turn is over. */
    public List<UUID> insideShown(UUID shopId, int most) {
        return jdbc.queryForList("SELECT file_id FROM shop_photos WHERE shop_id = ? AND kind = 'INSIDE' AND shown "
                + "ORDER BY position, in_use DESC, file_id LIMIT ?", UUID.class, shopId, most);
    }

    /** Whether this file is some shop's photo (ix_shop_photos_file). */
    public boolean uses(UUID fileId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM shop_photos WHERE file_id = ?)",
                Boolean.class, fileId));
    }

    /** Its file goes. */
    public void forgetFile(UUID shopId, UUID fileId) {
        jdbc.update("DELETE FROM shop_photos WHERE shop_id = ? AND file_id = ?", shopId, fileId);
    }

    /** The shop closed for good, or is no salon any more ({@code kind}: only these; null: all). */
    public void forget(UUID shopId, PhotoKind kind) {
        String only = kind == null ? null : kind.name();
        jdbc.update("DELETE FROM shop_photos WHERE shop_id = ? AND (CAST(? AS varchar) IS NULL OR kind = ?)", shopId, only,
                only);
    }

    private static String array(Collection<UUID> ids) {
        return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
    }
}
