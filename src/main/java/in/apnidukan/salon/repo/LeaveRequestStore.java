package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Barbers' leave requests (leave_requests, V130), and the breaks and leave Barbers' week shows. Every change of a
 * request's status is a single UPDATE that names the status it expects ({@code WHERE status = 'WAITING'}), so two
 * changes at the same moment (an approve and a take-back, the job and a decline) can't both win: the loser updates no
 * row. One waiting request per barber is the unique index ux_leave_requests_waiting.
 */
@Repository
public class LeaveRequestStore {

    /** A request as stored. {@code decidedAt}: when it stopped waiting (answered, taken back, lapsed, closed). */
    public record Row(UUID id, UUID shopId, UUID staffId, LocalDate from, LocalDate to, String status, UUID askedBy,
                      Instant askedAt, UUID decidedBy, Instant decidedAt, UUID blockId) {
    }

    /** A break or leave block of a barber in the week (removed ones are left out). */
    public record WeekBlock(UUID staffId, String type, Instant startsAt, Instant endsAt) {
    }

    private static final String COLUMNS = "id, shop_id, staff_id, from_day, to_day, status, asked_by, asked_at, "
            + "decided_by, decided_at, block_id";

    private static final RowMapper<Row> ROW = LeaveRequestStore::row;

    private final JdbcTemplate jdbc;

    public LeaveRequestStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Saves a new waiting request; false if the barber already has one waiting (ux_leave_requests_waiting). Two asks
     * at the same moment: the second waits for the first to commit, then inserts nothing, so exactly one waits and
     * the transaction stays usable (no exception) to read the one that won.
     */
    public boolean insert(Row r) {
        return jdbc.update("INSERT INTO leave_requests (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, 'WAITING', ?, ?, NULL, "
                + "NULL, NULL) ON CONFLICT (staff_id) WHERE status = 'WAITING' DO NOTHING", r.id(), r.shopId(),
                r.staffId(), r.from(), r.to(), r.askedBy(), at(r.askedAt())) == 1;
    }

    public Optional<Row> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM leave_requests WHERE id = ?", ROW, id).stream().findFirst();
    }

    /** The request, locked until the end of the transaction (approve, decline, take back run one after another). */
    public Optional<Row> lock(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM leave_requests WHERE id = ? FOR UPDATE", ROW, id).stream()
                .findFirst();
    }

    /** The barber's waiting request, if any. */
    public Optional<Row> waiting(UUID staffId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM leave_requests WHERE staff_id = ? AND status = 'WAITING'", ROW,
                staffId).stream().findFirst();
    }

    /** The latest request this person made for this profile, if any; never one of whoever had the profile before. */
    public Optional<Row> latest(UUID staffId, UUID askedBy) {
        return jdbc.query("SELECT " + COLUMNS + " FROM leave_requests WHERE staff_id = ? AND asked_by = ? "
                + "ORDER BY asked_at DESC, id DESC LIMIT 1", ROW, staffId, askedBy).stream().findFirst();
    }

    /**
     * This sign-in still has this profile, and keeps it until the transaction ends (its row, shared). Taken before a new request is
     * written, so none is left behind by somebody whose profile is another's at this very moment.
     */
    public boolean stillHas(UUID staffId, UUID userId) {
        return jdbc.query("SELECT user_id FROM salon_staff WHERE id = ? FOR SHARE", (rs, n) -> rs.getObject(1, UUID.class), staffId)
                .contains(userId);
    }

    /** The profile's waiting request, held until the transaction ends: before the profile's row, as {@link #approve} has them. */
    public void lockWaiting(UUID staffId) {
        jdbc.query("SELECT id FROM leave_requests WHERE staff_id = ? AND status = 'WAITING' FOR UPDATE", rs -> null, staffId);
    }

    /** The profile is somebody else's now, or may be (another name, no sign-in): a waiting request of the one before becomes CLOSED. */
    public void closeWaiting(UUID staffId, UUID by, Instant now) {
        jdbc.update("UPDATE leave_requests SET status = 'CLOSED', decided_by = ?, decided_at = ? WHERE staff_id = ? AND status = 'WAITING'",
                by, at(now), staffId);
    }

    /**
     * The salon's waiting requests whose last day is today or later (India date {@code today}), oldest first. A barber
     * has at most one waiting, so this is at most one per barber.
     */
    public List<Row> waitingIn(UUID shopId, LocalDate today) {
        return jdbc.query("SELECT " + COLUMNS + " FROM leave_requests WHERE shop_id = ? AND status = 'WAITING' "
                + "AND to_day >= ? ORDER BY asked_at, id", ROW, shopId, today);
    }

    /** WAITING → APPROVED with its leave block; false if it no longer waits. */
    public boolean approve(UUID id, UUID by, UUID blockId, Instant now) {
        return jdbc.update("UPDATE leave_requests SET status = 'APPROVED', decided_by = ?, decided_at = ?, block_id = ? "
                + "WHERE id = ? AND status = 'WAITING'", by, at(now), blockId, id) == 1;
    }

    /** WAITING → DECLINED, TAKEN_BACK or LAPSED (one request); false if it no longer waits. */
    public boolean end(UUID id, String status, UUID by, Instant now) {
        return jdbc.update("UPDATE leave_requests SET status = ?, decided_by = ?, decided_at = ? "
                + "WHERE id = ? AND status = 'WAITING'", status, by, at(now), id) == 1;
    }

    /**
     * Requests still waiting after their last day ended (to_day before the India date {@code today}) become LAPSED,
     * up to {@code limit}; returns those changed. By ix_leave_requests_lapse.
     */
    public List<Row> lapse(LocalDate today, Instant now, int limit) {
        // Siddharth's J1: = ANY(ARRAY(...)) takes the ids once (never more than the limit); ordered by the CTE
        return jdbc.query("WITH c AS (UPDATE leave_requests SET status = 'LAPSED', decided_at = ? WHERE id = ANY(ARRAY("
                + "SELECT id FROM leave_requests WHERE status = 'WAITING' AND to_day < ? ORDER BY to_day, id LIMIT ? "
                + "FOR UPDATE SKIP LOCKED)) AND status = 'WAITING' RETURNING " + COLUMNS + ") SELECT " + COLUMNS
                + " FROM c ORDER BY to_day, id", ROW, at(now), today, limit);
    }

    /**
     * The salons with a waiting request after {@code after} (null: from the first), in shop id order, up to
     * {@code limit}: the job checks each one's plan, a page at a time. By ix_leave_requests_waiting_shop.
     */
    public List<UUID> salonsWaiting(UUID after, int limit) {
        return after == null
                ? jdbc.queryForList("SELECT DISTINCT shop_id FROM leave_requests WHERE status = 'WAITING' "
                        + "ORDER BY shop_id LIMIT ?", UUID.class, limit)
                : jdbc.queryForList("SELECT DISTINCT shop_id FROM leave_requests WHERE status = 'WAITING' "
                        + "AND shop_id > ? ORDER BY shop_id LIMIT ?", UUID.class, after, limit);
    }

    /** The salon's waiting requests become CLOSED (its plan dropped to Start); returns those changed. */
    public List<Row> close(UUID shopId, Instant now) {
        return jdbc.query("UPDATE leave_requests SET status = 'CLOSED', decided_at = ? "
                + "WHERE shop_id = ? AND status = 'WAITING' RETURNING " + COLUMNS, ROW, at(now), shopId);
    }

    /**
     * The salon's break and leave blocks (not removed) overlapping [from, to), for Barbers' week. By
     * ix_appointments_shop_time's shop and start, bounded on both sides: a block starts at most 31 days before it ends
     * (leave is at most 30 days), so one starting before {@code from} by more than that can't reach into the week.
     */
    public List<WeekBlock> blocks(UUID shopId, Instant from, Instant to) {
        return jdbc.query("""
                        SELECT staff_id, block_type, starts_at, ends_at FROM appointments
                        WHERE shop_id = ? AND kind = 'BLOCK' AND block_type IN ('BREAK', 'LEAVE') AND status = 'BLOCKED'
                          AND starts_at >= ? AND starts_at < ? AND ends_at > ?
                        ORDER BY starts_at""",
                (rs, n) -> new WeekBlock(rs.getObject("staff_id", UUID.class), rs.getString("block_type"),
                        instant(rs, "starts_at"), instant(rs, "ends_at")),
                shopId, at(from.minus(java.time.Duration.ofDays(31))), at(to), at(from));
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                rs.getObject("staff_id", UUID.class), rs.getObject("from_day", LocalDate.class),
                rs.getObject("to_day", LocalDate.class), rs.getString("status"), rs.getObject("asked_by", UUID.class),
                instant(rs, "asked_at"), rs.getObject("decided_by", UUID.class), instant(rs, "decided_at"),
                rs.getObject("block_id", UUID.class));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime at(Instant instant) {
        return AppointmentStore.at(instant);
    }
}
