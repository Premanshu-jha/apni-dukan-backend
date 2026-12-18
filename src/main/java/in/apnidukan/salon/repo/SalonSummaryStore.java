package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.SummarySettings;
import in.apnidukan.salon.domain.SummarySettings.Kind;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The salons' day summaries (SalonDaySummaryJob): which salons have bookings still to come in a day and haven't been
 * sent that day's summary, what each barber has, who gets it, and who switched which summary off.
 */
@Repository
public class SalonSummaryStore {

    /**
     * One barber's bookings still to come in the day.
     * @param login his sign-in (null: he has none, so only the owner and helpers hear of them)
     */
    public record BarberDay(UUID shopId, UUID staffId, String name, UUID login, int count, Instant first) {
    }

    /** Someone of the salon who runs the whole day: the owner or a helper. */
    public record Member(UUID shopId, UUID userId) {
    }

    private final JdbcTemplate jdbc;

    public SalonSummaryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether a round already found nobody left to send this summary to. */
    public boolean done(LocalDate day, Kind kind) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_summary_done "
                + "WHERE day = ? AND kind = ?)", Boolean.class, day, kind.name()));
    }

    /** Nobody left to send this summary to: the next rounds skip the search. */
    public void markDone(LocalDate day, Kind kind, Instant now) {
        jdbc.update("INSERT INTO salon_summary_done (day, kind, done_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                day, kind.name(), at(now));
    }

    /**
     * Up to {@code limit} live salons with a booking or kept walk-in still to come between {@code from} and {@code to}
     * (CONFIRMED, starting after {@code from}) that haven't had this summary for {@code day}. Read through the index of
     * confirmed starts: the whole day's range, so it runs only until a round finds none ({@link #markDone}).
     */
    public List<UUID> salonsDue(LocalDate day, Kind kind, Instant from, Instant to, int limit) {
        return jdbc.queryForList("SELECT DISTINCT a.shop_id FROM appointments a JOIN shops s ON s.id = a.shop_id "
                        + "WHERE a.status = 'CONFIRMED' AND a.kind <> 'BLOCK' AND a.starts_at > ? AND a.starts_at < ? "
                        + "AND s.status = 'APPROVED' AND s.type = 'SALON' "
                        + "AND NOT EXISTS (SELECT 1 FROM salon_summary_sent x WHERE x.day = ? AND x.kind = ? "
                        + "AND x.shop_id = a.shop_id) LIMIT ?",
                UUID.class, at(from), at(to), day, kind.name(), limit);
    }

    /**
     * Marks these salons as sent for {@code day}; only the ones not already marked (another server got there first)
     * are returned: those are the ones to send.
     */
    public List<UUID> markSent(LocalDate day, Kind kind, Collection<UUID> shops, Instant now) {
        if (shops.isEmpty()) {
            return List.of();
        }
        return jdbc.query("INSERT INTO salon_summary_sent (day, kind, shop_id, sent_at) "
                    + "SELECT ?, ?, s, ? FROM unnest(?) AS s ON CONFLICT DO NOTHING RETURNING shop_id", ps -> {
            ps.setObject(1, day);
            ps.setString(2, kind.name());
            ps.setObject(3, AppointmentStore.at(now));
            ps.setArray(4, ps.getConnection().createArrayOf("uuid", shops.toArray()));
        }, (rs, i) -> rs.getObject(1, UUID.class));
    }

    /** Each barber's bookings still to come in the range, for these salons: one query, soonest first barber first. */
    public List<BarberDay> barberDays(Collection<UUID> shops, Instant from, Instant to) {
        if (shops.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT a.shop_id, a.staff_id, st.name, st.user_id, count(*), "
                    + "min(a.starts_at) FROM appointments a JOIN salon_staff st ON st.id = a.staff_id "
                    + "WHERE a.shop_id = ANY(?) AND a.status = 'CONFIRMED' AND a.kind <> 'BLOCK' "
                    + "AND a.starts_at > ? AND a.starts_at < ? "
                    + "GROUP BY a.shop_id, a.staff_id, st.name, st.user_id ORDER BY a.shop_id, min(a.starts_at)", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", shops.toArray()));
            ps.setObject(2, AppointmentStore.at(from));
            ps.setObject(3, AppointmentStore.at(to));
        }, (rs, i) -> new BarberDay(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getInt(5), rs.getObject(6, OffsetDateTime.class).toInstant()));
    }

    /** The owners and helpers of these salons. */
    public List<Member> runners(Collection<UUID> shops) {
        if (shops.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT shop_id, user_id FROM shop_members WHERE shop_id = ANY(?) "
                    + "AND role IN ('OWNER', 'HELPER') ORDER BY shop_id, role DESC, created_at", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", shops.toArray()));
        }, (rs, i) -> new Member(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)));
    }

    /** These people's settings; someone without a row isn't in the map (both on). */
    public Map<UUID, SummarySettings> settings(Collection<UUID> users) {
        Map<UUID, SummarySettings> out = new HashMap<>();
        if (users.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT user_id, morning, evening, weekly FROM salon_summary_settings "
                    + "WHERE user_id = ANY(?)", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", users.toArray()));
        }, rs -> {
            out.put(rs.getObject(1, UUID.class), new SummarySettings(rs.getBoolean(2), rs.getBoolean(3),
                    rs.getBoolean(4)));
        });
        return out;
    }

    /** One person's settings. */
    public SummarySettings settings(UUID user) {
        return Optional.ofNullable(settings(List.of(user)).get(user)).orElse(SummarySettings.BOTH);
    }

    /** Saves one person's settings (all on again leaves the row: it says the same as none). */
    public void save(UUID user, SummarySettings s, Instant now) {
        jdbc.update("INSERT INTO salon_summary_settings (user_id, morning, evening, weekly, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (user_id) DO UPDATE SET morning = EXCLUDED.morning, "
                        + "evening = EXCLUDED.evening, weekly = EXCLUDED.weekly, updated_at = EXCLUDED.updated_at",
                user, s.morning(), s.evening(), s.weekly(), at(now));
    }

    /** The account is gone: so are its settings. */
    public void forget(UUID user) {
        jdbc.update("DELETE FROM salon_summary_settings WHERE user_id = ?", user);
    }

    /** Sent marks older than this day are of no use any more; at most {@code limit} removed per call. */
    public int removeSentBefore(LocalDate day, int limit) {
        jdbc.update("DELETE FROM salon_summary_done WHERE day < ?", day);
        return jdbc.update("DELETE FROM salon_summary_sent WHERE ctid IN (SELECT ctid FROM salon_summary_sent "
                + "WHERE day < ? LIMIT ?)", day, limit);
    }

    // ---------- the Monday summary (Pro) ----------

    /** One salon's week for the Monday summary: the same numbers as its Dashboard (DashboardStore). */
    public record Week(int visits, int before, long incomePaise, int newCustomers) {
    }

    /**
     * Up to {@code limit} live salons with a completed visit between {@code from} and {@code to} (last week) that
     * haven't had this Monday's summary decided ({@code monday}'s WEEKLY mark): read through the index of visits by
     * start (ix_appointments_visits), so it runs only until a round finds none ({@link #markDone}).
     */
    public List<UUID> weeklyDue(LocalDate monday, Instant from, Instant to, int limit) {
        return jdbc.queryForList("SELECT DISTINCT a.shop_id FROM appointments a JOIN shops s ON s.id = a.shop_id "
                        + "WHERE a.status = 'COMPLETED' AND a.kind <> 'BLOCK' AND a.starts_at >= ? AND a.starts_at < ? "
                        + "AND s.status = 'APPROVED' AND s.type = 'SALON' "
                        + "AND NOT EXISTS (SELECT 1 FROM salon_summary_sent x WHERE x.day = ? AND x.kind = 'WEEKLY' "
                        + "AND x.shop_id = a.shop_id) LIMIT ?",
                UUID.class, at(from), at(to), monday, limit);
    }

    /** The owners of these salons. */
    public List<Member> owners(Collection<UUID> shops) {
        if (shops.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT shop_id, user_id FROM shop_members WHERE shop_id = ANY(?) AND role = 'OWNER' "
                    + "ORDER BY shop_id, created_at", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", shops.toArray()));
        }, (rs, i) -> new Member(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)));
    }

    /**
     * The salon's last week ({@code from} to {@code to}) and the week before ({@code before} to {@code from}):
     * completed visits by their start (as the Dashboard's Visits), last week's booked prices (as its Recorded income),
     * and the customers whose first completed visit at the salon was last week (people keyed as on Customers:
     * CustomerStore.VISITS_WITH_KEYS).
     */
    public Week week(UUID shopId, Instant before, Instant from, Instant to) {
        Week w = jdbc.queryForObject("""
                SELECT count(*) FILTER (WHERE a.starts_at >= ?) AS visits,
                       count(*) FILTER (WHERE a.starts_at < ?) AS before,
                       coalesce(sum((SELECT sum(s.price_paise) FROM appointment_services s WHERE s.appointment_id = a.id))
                                FILTER (WHERE a.starts_at >= ?), 0) AS income
                FROM appointments a
                WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                """, (rs, n) -> new Week(rs.getInt("visits"), rs.getInt("before"), rs.getLong("income"), 0),
                at(from), at(from), at(from), shopId, at(before), at(to));
        Integer fresh = jdbc.queryForObject(NEW_CUSTOMERS, Integer.class, at(to), shopId, at(to), at(from));
        return new Week(w.visits(), w.before(), w.incomePaise(), fresh == null ? 0 : fresh);
    }

    /** Customers whose first completed visit is in [from, to). Parameters: now, shop, to, from. */
    private static final String NEW_CUSTOMERS = "WITH " + CustomerStore.VISITS_WITH_KEYS + " AND a.starts_at < ?"
            + "), f AS (SELECT k, min(starts_at) AS first_at FROM v WHERE k IS NOT NULL GROUP BY k) "
            + "SELECT count(*) FROM f WHERE first_at >= ?";

    /** Groups rows by salon, keeping their order. */
    public static <T> Map<UUID, List<T>> bySalon(List<T> rows, java.util.function.Function<T, UUID> shop) {
        Map<UUID, List<T>> out = new LinkedHashMap<>();
        for (T row : rows) {
            out.computeIfAbsent(shop.apply(row), k -> new ArrayList<>()).add(row);
        }
        return out;
    }

    private static OffsetDateTime at(Instant t) {
        return AppointmentStore.at(t);
    }
}
