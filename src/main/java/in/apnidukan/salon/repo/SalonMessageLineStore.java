package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** A salon's own line added to its in-app come-back reminders and birthday wishes (salon_message_lines, V271). */
@Repository
public class SalonMessageLineStore {

    /** The kinds of message a salon can add a line to. */
    public static final String COME_BACK = "COME_BACK";
    public static final String BIRTHDAY = "BIRTHDAY";

    private final JdbcTemplate jdbc;

    public SalonMessageLineStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The salon's lines, by kind (none set: left out). */
    public Map<String, String> of(UUID shopId) {
        Map<String, String> out = new HashMap<>();
        jdbc.query("SELECT kind, line FROM salon_message_lines WHERE shop_id = ?",
                rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                }, shopId);
        return out;
    }

    /** One kind's line of each of these salons, in one read (salons without one are left out). */
    public Map<UUID, String> lines(Collection<UUID> shopIds, String kind) {
        Map<UUID, String> out = new HashMap<>();
        if (shopIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT shop_id, line FROM salon_message_lines WHERE kind = ? AND shop_id = ANY (?)",
                ps -> {
                    ps.setString(1, kind);
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", shopIds.toArray()));
                },
                rs -> {
                    out.put(rs.getObject(1, UUID.class), rs.getString(2));
                });
        return out;
    }

    /** Sets the line (null: removes it). */
    public void put(UUID shopId, String kind, String line, UUID by, Instant now) {
        if (line == null) {
            jdbc.update("DELETE FROM salon_message_lines WHERE shop_id = ? AND kind = ?", shopId, kind);
            return;
        }
        jdbc.update("INSERT INTO salon_message_lines (shop_id, kind, line, updated_by, updated_at) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (shop_id, kind) DO UPDATE SET line = EXCLUDED.line, updated_by = EXCLUDED.updated_by, "
                + "updated_at = EXCLUDED.updated_at", shopId, kind, line, by, Timestamp.from(now));
    }
}
