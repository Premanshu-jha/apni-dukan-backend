package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Whether online bookings reached a phone of their salon (booking_alerts, V327). */
@Repository
public class BookingAlertStore {

    /** NO_PHONE: nobody there has a device; NOT_SENT: a push service refused, or our own sending is behind. */
    public enum Why { NO_PHONE, NOT_SENT }

    /** @param missed our team was told already; what is watched is whether a later try arrives */
    public record Watched(UUID bookingId, List<UUID> messageIds, Instant queuedAt, boolean missed) {
        public Watched {
            messageIds = List.copyOf(messageIds);
        }
    }

    /** A booking of a salon where no phone got it, still to come. */
    public record Missed(UUID bookingId, UUID shopId, UUID staffId, UUID customerId, String bookingNo, Instant startsAt, Instant bookedAt, boolean moved,
                         Why why, Instant since, Instant emailedAt) {
    }

    /** Whose booking of the list this is, and when: for our team when nobody at the salon answers. */
    public record Waiting(UUID customerId, Instant startsAt) {
    }

    /** How many different salons and bookings were missed since a moment, and salons whose messages a push service refused. */
    public record Recent(int salons, int refusedSalons, int bookings) {
    }

    private final JdbcTemplate jdbc;

    public BookingAlertStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * In the transaction that wrote the salon's messages. A moved booking is watched anew, whatever became of it before.
     * @param moved the salon knew of it at another time (not when that never reached it either)
     */
    public void watch(UUID bookingId, UUID shopId, Collection<UUID> messageIds, boolean moved, Instant now) {
        jdbc.update("INSERT INTO booking_alerts AS b (appointment_id, shop_id, message_ids, queued_at, moved) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (appointment_id) DO UPDATE SET message_ids = EXCLUDED.message_ids, queued_at = EXCLUDED.queued_at, "
                + "moved = EXCLUDED.moved AND (b.moved OR b.over IS NOT NULL), decided = false, missed_at = NULL, why = NULL, emailed_at = NULL, "
                + "over = NULL, over_at = NULL, called_by = NULL", ps -> {
            ps.setObject(1, bookingId);
            ps.setObject(2, shopId);
            ps.setArray(3, ps.getConnection().createArrayOf("uuid", messageIds.toArray()));
            ps.setObject(4, AppointmentStore.at(now));
            ps.setBoolean(5, moved);
        });
    }

    /** The next ones whose messages are still on their way, the oldest first. */
    public List<Watched> toCheck(Watched after, int most) {
        return jdbc.query("SELECT appointment_id, message_ids, queued_at, missed_at IS NOT NULL AS missed FROM booking_alerts "
                        + "WHERE NOT decided AND over IS NULL AND (queued_at, appointment_id) > (?, ?) ORDER BY queued_at, appointment_id LIMIT ?",
                (rs, i) -> new Watched(rs.getObject("appointment_id", UUID.class), Arrays.asList((UUID[]) rs.getArray("message_ids").getArray()),
                        SalonOwnCardStore.instant(rs, "queued_at"), rs.getBoolean("missed")),
                AppointmentStore.at(after == null ? Instant.EPOCH : after.queuedAt()), after == null ? new UUID(0, 0) : after.bookingId(), most);
    }

    /**
     * Only while each is still about the same messages: a move at this moment is watched anew. Locked in the order of their ids, as every
     * statement here that writes several: the job, a screen and "Called" at once wait for each other and never deadlock. First parameters of
     * a statement: {@link #arrays}.
     */
    private static final String THESE = "WITH these AS MATERIALIZED (SELECT x.appointment_id AS id FROM booking_alerts x JOIN unnest(?::uuid[], "
            + "?::timestamptz[]) AS w(id, queued) ON x.appointment_id = w.id AND x.queued_at = w.queued WHERE x.over IS NULL "
            + "ORDER BY x.appointment_id FOR UPDATE OF x) ";
    private static final String SAME = " FROM these t WHERE b.appointment_id = t.id AND b.over IS NULL ";
    /** As THESE, by their ids alone. */
    private static final String BY_ID = "WITH these AS MATERIALIZED (SELECT x.appointment_id AS id FROM booking_alerts x WHERE x.appointment_id = ANY "
            + "(?) ORDER BY x.appointment_id FOR UPDATE) ";

    /** A phone got them: forgotten, or off our team's list. */
    public void reached(List<Watched> these, Instant now) {
        if (!these.isEmpty()) {
            over(these, "REACHED", true, now);
        }
    }

    /**
     * One our team wasn't told of is forgotten; the others leave its list.
     * @param decided nothing more to hear from their messages
     */
    private void over(List<Watched> these, String how, boolean decided, Instant now) {
        jdbc.update(THESE + "DELETE FROM booking_alerts b USING these t WHERE b.appointment_id = t.id AND b.missed_at IS NULL",
                ps -> arrays(ps, 1, these));
        jdbc.update(THESE + "UPDATE booking_alerts b SET over = ?, over_at = ?, decided = b.decided OR ?" + SAME + "AND b.missed_at IS NOT NULL", ps -> {
            arrays(ps, 1, these);
            ps.setString(3, how);
            ps.setObject(4, AppointmentStore.at(now));
            ps.setBoolean(5, decided);
        });
    }

    /** @param decided no more tries follow */
    public void missed(List<Watched> these, Why why, boolean decided, Instant now) {
        if (!these.isEmpty()) {
            jdbc.update(THESE + "UPDATE booking_alerts b SET missed_at = COALESCE(b.missed_at, ?), why = COALESCE(b.why, ?), decided = ?" + SAME,
                    ps -> {
                        arrays(ps, 1, these);
                        ps.setObject(3, AppointmentStore.at(now));
                        ps.setString(4, why.name());
                        ps.setBoolean(5, decided);
                    });
        }
    }

    private static void arrays(java.sql.PreparedStatement ps, int at, List<Watched> these) throws java.sql.SQLException {
        ps.setArray(at, ps.getConnection().createArrayOf("uuid", these.stream().map(Watched::bookingId).toArray()));
        ps.setArray(at + 1, ps.getConnection().createArrayOf("timestamptz", these.stream().map(w -> Timestamp.from(w.queuedAt())).toArray()));
    }

    /** The salon's bookings nobody there is known to have seen (few: ix_booking_alerts_shop). */
    public List<Watched> unseen(UUID shopId) {
        return jdbc.query("SELECT appointment_id, queued_at, missed_at IS NOT NULL AS missed FROM booking_alerts WHERE shop_id = ? AND over IS NULL",
                (rs, i) -> new Watched(rs.getObject("appointment_id", UUID.class), List.of(), SalonOwnCardStore.instant(rs, "queued_at"),
                        rs.getBoolean("missed")), shopId);
    }

    /** Somebody of the salon had them on a screen, at the time they were watched for: one the customer moved meanwhile is watched on. */
    public void seen(List<Watched> these, Instant now) {
        over(these, "SEEN", false, now);
    }

    /** Our team called the salon. */
    public void called(Collection<UUID> bookingIds, UUID by, Instant now) {
        jdbc.update(BY_ID + "UPDATE booking_alerts b SET over = 'CALLED', over_at = ?, called_by = ?" + SAME + "AND b.missed_at IS NOT NULL", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", bookingIds.toArray()));
            ps.setObject(2, AppointmentStore.at(now));
            ps.setObject(3, by);
        });
    }

    /** What our team should call about, the soonest first: bookings that still wait and start after then. */
    public List<Missed> missed(Instant startAfter, int most) {
        return jdbc.query("SELECT a.id, a.shop_id, a.staff_id, a.booking_no, a.starts_at, a.created_at, b.moved, b.why, b.missed_at, "
                        + "b.emailed_at, a.customer_id FROM booking_alerts b JOIN appointments a ON a.id = b.appointment_id WHERE b.missed_at IS NOT NULL AND b.over "
                        + "IS NULL AND a.status = 'CONFIRMED' AND a.starts_at > ? ORDER BY a.starts_at, a.id LIMIT ?",
                (rs, i) -> new Missed(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class), rs.getObject("staff_id", UUID.class), rs.getObject("customer_id", UUID.class),
                        rs.getString("booking_no"), SalonOwnCardStore.instant(rs, "starts_at"), SalonOwnCardStore.instant(rs, "created_at"),
                        rs.getBoolean("moved"), Why.valueOf(rs.getString("why")), SalonOwnCardStore.instant(rs, "missed_at"),
                        SalonOwnCardStore.instant(rs, "emailed_at")), AppointmentStore.at(startAfter), most);
    }

    /** One booking of that list. */
    public Optional<Waiting> waiting(UUID bookingId, Instant startAfter) {
        return jdbc.query("SELECT a.customer_id, a.starts_at FROM booking_alerts b JOIN appointments a ON a.id = b.appointment_id WHERE a.id = ? "
                        + "AND b.missed_at IS NOT NULL AND b.over IS NULL AND a.status = 'CONFIRMED' AND a.starts_at > ?",
                (rs, i) -> new Waiting(rs.getObject("customer_id", UUID.class), SalonOwnCardStore.instant(rs, "starts_at")), bookingId,
                AppointmentStore.at(startAfter)).stream().findFirst();
    }

    /**
     * Those of these bookings nobody of the salon knew of when they began: no phone got them, nobody there had them on a screen, and our
     * team spoke to nobody, or only once it had begun. None is held against the customer. (One still on its way isn't among them yet.)
     */
    public Set<UUID> notKnown(Collection<UUID> bookingIds) {
        return bookingIds.isEmpty() ? Set.of() : new HashSet<>(jdbc.query("SELECT b.appointment_id FROM booking_alerts b JOIN appointments a ON "
                + "a.id = b.appointment_id WHERE b.appointment_id = ANY (?) AND b.missed_at IS NOT NULL AND (b.over "
                + "IS NULL OR b.over_at >= a.starts_at)", ps -> ps.setArray(1,
                ps.getConnection().createArrayOf("uuid", bookingIds.toArray())), (rs, i) -> rs.getObject(1, UUID.class)));
    }

    /** Online bookings made since then, whatever became of their messages. */
    public int booked(Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM appointments WHERE kind = 'BOOKING' AND created_at > ?", Integer.class,
                AppointmentStore.at(since));
        return n == null ? 0 : n;
    }

    public Recent recent(Instant since) {
        return jdbc.queryForObject("SELECT count(DISTINCT shop_id), count(DISTINCT shop_id) FILTER (WHERE why = 'NOT_SENT'), count(*) "
                + "FROM booking_alerts WHERE missed_at > ?", (rs, i) -> new Recent(rs.getInt(1), rs.getInt(2), rs.getInt(3)),
                AppointmentStore.at(since));
    }

    public Optional<Instant> lastEmail(Instant since) {
        return jdbc.query("SELECT max(emailed_at) AS at FROM booking_alerts WHERE missed_at > ?", (rs, i) -> Optional.ofNullable(
                SalonOwnCardStore.instant(rs, "at")), AppointmentStore.at(since)).get(0);
    }

    public void emailed(Collection<UUID> bookingIds, Instant now) {
        jdbc.update(BY_ID + "UPDATE booking_alerts b SET emailed_at = ? FROM these t WHERE b.appointment_id = t.id", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", bookingIds.toArray()));
            ps.setObject(2, AppointmentStore.at(now));
        });
    }

    public int forget(Instant queuedBefore, int most) {
        return jdbc.update("DELETE FROM booking_alerts WHERE appointment_id IN (SELECT appointment_id FROM booking_alerts WHERE queued_at < ? "
                + "LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(queuedBefore), most);
    }
}
