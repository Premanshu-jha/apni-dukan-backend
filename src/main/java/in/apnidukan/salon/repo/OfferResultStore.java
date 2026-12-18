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

    /** Those of these offers that are this salon's, in one read (any order). */
    public List<Ran> offers(UUID shopId, List<UUID> offerIds) {
        if (offerIds.isEmpty()) {
            return List.of();
        }
        return reads.read(jdbc -> jdbc.query("SELECT id, starts_on, ends_on, from_min, to_min, ended_at, created_at "
                        + "FROM salon_offers WHERE id = ANY(?) AND shop_id = ?", ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid", offerIds.toArray()));
                    ps.setObject(2, shopId);
                }, (rs, n) -> new Ran(rs.getObject("id", UUID.class), rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class), (Integer) rs.getObject("from_min"),
                        (Integer) rs.getObject("to_min"), instant(rs.getObject("ended_at", OffsetDateTime.class)),
                        instant(rs.getObject("created_at", OffsetDateTime.class)))));
    }

    /**
     * The salon's completed visits (by their start, as the Dashboard's Visits) in several sets of windows at once:
     * {@code sets.get(i)} is one set, whose windows never overlap (windows of different sets may). One statement
     * for all of them, each window carrying its set's number, grouped; returns the count of each set, in order.
     */
    public int[] visitsInEach(UUID shopId, List<List<Window>> sets) {
        int[] out = new int[sets.size()];
        List<Window> all = new java.util.ArrayList<>();
        List<Integer> index = new java.util.ArrayList<>();
        for (int i = 0; i < sets.size(); i++) {
            for (Window w : sets.get(i)) {
                all.add(w);
                index.add(i);
            }
        }
        if (all.isEmpty()) {
            return out;
        }
        Instant first = all.stream().map(Window::from).min(Instant::compareTo).orElseThrow();
        Instant last = all.stream().map(Window::to).max(Instant::compareTo).orElseThrow();
        reads.read(jdbc -> {
            jdbc.query("""
                    SELECT w.i, count(*) AS n FROM appointments a
                    JOIN unnest(?::timestamptz[], ?::timestamptz[], ?::int[]) AS w(f, t, i)
                      ON a.starts_at >= w.f AND a.starts_at < w.t
                    WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                    GROUP BY w.i
                    """, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("timestamptz",
                        all.stream().map(w -> AppointmentStore.at(w.from())).toArray()));
                ps.setArray(2, ps.getConnection().createArrayOf("timestamptz",
                        all.stream().map(w -> AppointmentStore.at(w.to())).toArray()));
                ps.setArray(3, ps.getConnection().createArrayOf("int4", index.toArray()));
                ps.setObject(4, shopId);
                ps.setObject(5, AppointmentStore.at(first));
                ps.setObject(6, AppointmentStore.at(last));
            }, (org.springframework.jdbc.core.RowCallbackHandler) rs -> out[rs.getInt("i")] = rs.getInt("n"));
            return null;
        });
        return out;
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
