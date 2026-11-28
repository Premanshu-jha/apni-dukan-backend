package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Whether approved salons are on Google Maps (salon_google_listing, SalonGoogleListingJob): the salons to ask Google
 * about, and what was found and said.
 */
@Repository
public class GoogleListingStore {

    /**
     * A salon to ask Google about.
     * @param status  its last answer (null: never asked)
     * @param checks  how many times Google was asked
     * @param told    its owner was told it isn't on Google
     * @param answered its owner tapped "I've added it" or "Not now"
     */
    public record Due(UUID shopId, String name, double latitude, double longitude, String status, int checks,
                      boolean told, boolean reminded, boolean answered) {
    }

    /** What the owner's card needs. */
    public record State(String status, boolean answered) {
    }

    private final JdbcTemplate jdbc;

    public GoogleListingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Up to {@code limit} salons to ask about now: approved salons never asked (an anti-join on salon_google_listing's
     * primary key: once every salon was asked, one pass that finds none, every half hour), then those whose next
     * check is due (through the index of next checks).
     */
    public List<Due> due(Instant now, int limit) {
        // Salons never asked first (new ones hear within half an hour of approval), then the rechecks due
        List<Due> out = new java.util.ArrayList<>(jdbc.query("SELECT s.id, s.name, s.latitude, s.longitude, NULL, 0, "
                        + "false, false, false FROM shops s WHERE s.type = 'SALON' AND s.status = 'APPROVED' "
                        + "AND NOT EXISTS (SELECT 1 FROM salon_google_listing g WHERE g.shop_id = s.id) LIMIT ?",
                (rs, i) -> row(rs), limit));
        if (out.size() < limit) {
            out.addAll(jdbc.query("SELECT s.id, s.name, s.latitude, s.longitude, "
                            + "g.status, g.checks, g.told_at IS NOT NULL, g.reminded_at IS NOT NULL, "
                            + "g.answered_at IS NOT NULL FROM salon_google_listing g JOIN shops s ON s.id = g.shop_id "
                            + "WHERE g.next_check_at <= ? AND s.status = 'APPROVED' ORDER BY g.next_check_at LIMIT ?",
                    (rs, i) -> row(rs), at(now), limit - out.size()));
        }
        return out;
    }

    private static Due row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Due(rs.getObject(1, UUID.class), rs.getString(2), rs.getDouble(3), rs.getDouble(4),
                rs.getString(5), rs.getInt(6), rs.getBoolean(7), rs.getBoolean(8), rs.getBoolean(9));
    }

    /**
     * Writes the answer: the status, the next check (null: none) and whether the owner was told or reminded just
     * now. Only while the salon is still approved and the owner's answer is as read ({@code answeredBefore}); false
     * otherwise (nothing written, nothing to say).
     */
    public boolean save(UUID shopId, String status, int checks, Instant now, Instant nextCheck, boolean toldNow,
                        boolean remindedNow, boolean answeredBefore) {
        boolean saved = jdbc.update("INSERT INTO salon_google_listing (shop_id, status, checks, checked_at, "
                        + "next_check_at, "
                        + "told_at, reminded_at) SELECT id, ?, ?, ?, ?, CASE WHEN ? THEN ?::timestamptz END, "
                        + "CASE WHEN ? THEN ?::timestamptz END FROM shops WHERE id = ? AND status = 'APPROVED' "
                        + "ON CONFLICT (shop_id) DO UPDATE SET status = EXCLUDED.status, checks = EXCLUDED.checks, "
                        + "checked_at = EXCLUDED.checked_at, next_check_at = EXCLUDED.next_check_at, "
                        + "told_at = COALESCE(salon_google_listing.told_at, EXCLUDED.told_at), "
                        + "reminded_at = COALESCE(salon_google_listing.reminded_at, EXCLUDED.reminded_at) "
                        // The owner answered while Google was asked: his answer (and its next check) stands
                        + "WHERE (salon_google_listing.answered_at IS NOT NULL) = ?",
                status, checks, at(now), at(nextCheck), toldNow, at(now), remindedNow, at(now), shopId,
                answeredBefore) == 1;
        if (!saved) {
            // No longer approved: its recheck stops, so the due list doesn't read it again every half hour
            jdbc.update("UPDATE salon_google_listing g SET next_check_at = NULL FROM shops s WHERE g.shop_id = ? "
                    + "AND s.id = g.shop_id AND s.status <> 'APPROVED'", shopId);
        }
        return saved;
    }

    /** Whether the salon is live on the app (a suspended or closed one's owner sees no card). */
    public boolean approved(UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM shops WHERE id = ? "
                + "AND status = 'APPROVED')", Boolean.class, shopId));
    }

    /** The owner's card: this salon's state, empty if it was never checked. */
    public Optional<State> state(UUID shopId) {
        return jdbc.query("SELECT status, answered_at IS NOT NULL FROM salon_google_listing WHERE shop_id = ?",
                (rs, i) -> new State(rs.getString(1), rs.getBoolean(2)), shopId).stream().findFirst();
    }

    /**
     * The owner answered ("ADDED" or "NOT_NOW"): the card goes for good. "I've added it" is checked again after
     * {@code checkAt} (to know, not to say anything). False when there was no card to answer.
     */
    public boolean answer(UUID shopId, String answer, Instant now, Instant checkAt) {
        return jdbc.update("UPDATE salon_google_listing SET answered_at = ?, answer = ?, next_check_at = ? "
                + "WHERE shop_id = ? AND status = 'MISSING' AND answered_at IS NULL",
                at(now), answer, at(checkAt), shopId) == 1;
    }

    private static OffsetDateTime at(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
