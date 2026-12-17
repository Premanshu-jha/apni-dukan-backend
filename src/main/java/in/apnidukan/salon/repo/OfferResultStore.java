package in.apnidukan.salon.repo;

import in.apnidukan.common.config.ReadCopy;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * "Did my offer work?" (OfferResults): an offer's days, hours and when it ran, and the salon's completed visits in a
 * set of time windows. Read from the read copy (ReadCopy), as the Dashboard: the numbers may be a moment behind.
 */
@Repository
public class OfferResultStore {

    /**
     * An offer as the result needs it.
     * @param fromMin each day from (minutes after midnight, India time); null: all day, with toMin
     * @param endedAt the owner ended it early; null if it ran to its last day
     */
    public record Ran(UUID id, LocalDate startsOn, LocalDate endsOn, Integer fromMin, Integer toMin, Instant endedAt,
                      Instant createdAt) {
    }

    /** A window of time [from, to). */
    public record Window(Instant from, Instant to) {
    }

    private final ReadCopy reads;

    public OfferResultStore(ReadCopy reads) {
        this.reads = reads;
    }

    /** The salon's offer, if it is this salon's. */
    public Optional<Ran> offer(UUID shopId, UUID offerId) {
        return reads.read(jdbc -> jdbc.query("SELECT id, starts_on, ends_on, from_min, to_min, ended_at, created_at "
                        + "FROM salon_offers WHERE id = ? AND shop_id = ?",
                (rs, n) -> new Ran(rs.getObject("id", UUID.class), rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class), (Integer) rs.getObject("from_min"),
                        (Integer) rs.getObject("to_min"), instant(rs.getObject("ended_at", OffsetDateTime.class)),
                        instant(rs.getObject("created_at", OffsetDateTime.class))), offerId, shopId)
                .stream().findFirst());
    }

    /**
     * The salon's completed visits (by their start, as the Dashboard's Visits) inside these windows, which never
     * overlap: one statement over the salon's completed visits from the first window to the last
     * (ix_appointments_shop_completed).
     */
    public int visitsIn(UUID shopId, List<Window> windows) {
        if (windows.isEmpty()) {
            return 0;
        }
        Instant first = windows.stream().map(Window::from).min(Instant::compareTo).orElseThrow();
        Instant last = windows.stream().map(Window::to).max(Instant::compareTo).orElseThrow();
        Integer n = reads.read(jdbc -> jdbc.query("""
                SELECT count(*) FROM appointments a
                JOIN unnest(?::timestamptz[], ?::timestamptz[]) AS w(f, t) ON a.starts_at >= w.f AND a.starts_at < w.t
                WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                """, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("timestamptz",
                    windows.stream().map(w -> AppointmentStore.at(w.from())).toArray()));
            ps.setArray(2, ps.getConnection().createArrayOf("timestamptz",
                    windows.stream().map(w -> AppointmentStore.at(w.to())).toArray()));
            ps.setObject(3, shopId);
            ps.setObject(4, AppointmentStore.at(first));
            ps.setObject(5, AppointmentStore.at(last));
        }, rs -> rs.next() ? rs.getInt(1) : 0));
        return n == null ? 0 : n;
    }

    /** When the salon was first approved (its first APPROVED event): on Clozest from then. */
    public Optional<Instant> firstApproved(UUID shopId) {
        return reads.read(jdbc -> jdbc.query(
                "SELECT min(at) AS at FROM shop_events WHERE shop_id = ? AND event = 'APPROVED'",
                rs -> rs.next() ? Optional.ofNullable(instant(rs.getObject("at", OffsetDateTime.class)))
                        : Optional.<Instant>empty(), shopId));
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }
}
