package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.ListedSalon;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The salon_saves table (V285): the salons a customer saved. Every read and write here is one person's own; the
 * salon's total is DashboardStore.savedBy.
 */
@Repository
public class SalonSaveStore {

    private final JdbcTemplate jdbc;

    public SalonSaveStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether they saved this salon. */
    public boolean saved(UUID userId, UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_saves WHERE user_id = ? "
                + "AND shop_id = ?)", Boolean.class, userId, shopId));
    }

    /** Saved already: nothing changes, its place in the list included. */
    public void save(UUID userId, UUID shopId, Instant now) {
        jdbc.update("INSERT INTO salon_saves (user_id, shop_id, saved_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                userId, shopId, AppointmentStore.at(now));
    }

    public void remove(UUID userId, UUID shopId) {
        jdbc.update("DELETE FROM salon_saves WHERE user_id = ? AND shop_id = ?", userId, shopId);
    }

    public int count(UUID userId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_saves WHERE user_id = ?", Integer.class, userId);
        return n == null ? 0 : n;
    }

    /** The last saved first, at most {@code limit}; after {@code after} (the last one of the page before; null: first). */
    public List<ListedSalon> page(UUID userId, ListedSalon after, int limit) {
        if (after == null) {
            return jdbc.query("SELECT shop_id, saved_at FROM salon_saves WHERE user_id = ? "
                    + "ORDER BY saved_at DESC, shop_id DESC LIMIT ?", (rs, i) -> listed(rs), userId, limit);
        }
        return jdbc.query("SELECT shop_id, saved_at FROM salon_saves WHERE user_id = ? AND (saved_at, shop_id) < (?, ?) "
                        + "ORDER BY saved_at DESC, shop_id DESC LIMIT ?", (rs, i) -> listed(rs), userId,
                AppointmentStore.at(after.at()), after.shopId(), limit);
    }

    static ListedSalon listed(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ListedSalon(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class).toInstant());
    }

    /** A deleted account: its list goes. */
    public void forget(UUID userId) {
        jdbc.update("DELETE FROM salon_saves WHERE user_id = ?", userId);
    }
}
