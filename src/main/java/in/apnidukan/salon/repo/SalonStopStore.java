package in.apnidukan.salon.repo;

import in.apnidukan.common.context.SalonMessageStops.Waiting;
import in.apnidukan.salon.domain.ListedSalon;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Which salons' messages a customer stopped (salon_offer_mutes, V37 and V284): only its offers (offers_stopped), or all
 * of its reminders, wishes and offers (stopped_at), or both, one under the other. A row means no offers either way.
 * Changes are made under the person's lock (AppointmentStore.lockCustomer).
 */
@Repository
public class SalonStopStore {

    private final JdbcTemplate jdbc;

    public SalonStopStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * What a person stopped from one salon.
     * @param offers they get no offers from it (stopped on their own, or with everything)
     * @param all    they stopped its reminders, wishes and offers
     */
    public record Stops(boolean offers, boolean all) {
        public static final Stops NONE = new Stops(false, false);
    }

    public Stops of(UUID userId, UUID shopId) {
        return jdbc.query("SELECT stopped_at IS NOT NULL FROM salon_offer_mutes WHERE user_id = ? AND shop_id = ?",
                (rs, i) -> new Stops(true, rs.getBoolean(1)), userId, shopId).stream().findFirst().orElse(Stops.NONE);
    }

    /**
     * Whether this salon can send the person offers, come-back reminders or birthday wishes, now or later, stopped or
     * not (SalonMessageRules.CAN_WRITE: the senders' own conditions). One read, by indexes.
     */
    public boolean canWrite(UUID userId, UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(SalonMessageRules.CAN_WRITE, Boolean.class, shopId, userId));
    }

    /** "Offer messages" off or on for this salon. While everything is stopped, only what "Start again" brings back. */
    public void setOffersStopped(UUID userId, UUID shopId, boolean stopped, Instant now) {
        if (stopped) {
            jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at) VALUES (?, ?, ?) "
                            + "ON CONFLICT (user_id, shop_id) DO UPDATE SET offers_stopped = true", userId, shopId,
                    AppointmentStore.at(now));
            return;
        }
        jdbc.update("DELETE FROM salon_offer_mutes WHERE user_id = ? AND shop_id = ? AND stopped_at IS NULL", userId,
                shopId);
        jdbc.update("UPDATE salon_offer_mutes SET offers_stopped = false WHERE user_id = ? AND shop_id = ? "
                + "AND offers_stopped", userId, shopId);
    }

    /** "Stop messages from this salon". Stopped already: nothing changes, its place in the list included. */
    public void stop(UUID userId, UUID shopId, Instant now) {
        jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at, stopped_at, offers_stopped) "
                        + "VALUES (?, ?, ?, ?, false) ON CONFLICT (user_id, shop_id) DO UPDATE SET stopped_at = "
                        + "COALESCE(salon_offer_mutes.stopped_at, EXCLUDED.stopped_at)", userId, shopId,
                AppointmentStore.at(now), AppointmentStore.at(now));
    }

    /** "Start again": as it was before the stop, so offers stopped on their own stay stopped. */
    public void startAgain(UUID userId, UUID shopId) {
        jdbc.update("DELETE FROM salon_offer_mutes WHERE user_id = ? AND shop_id = ? AND NOT offers_stopped", userId,
                shopId);
        jdbc.update("UPDATE salon_offer_mutes SET stopped_at = NULL WHERE user_id = ? AND shop_id = ? "
                + "AND stopped_at IS NOT NULL", userId, shopId);
    }

    /** How many salons they stopped everything from. */
    public int count(UUID userId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_offer_mutes WHERE user_id = ? "
                + "AND stopped_at IS NOT NULL", Integer.class, userId);
        return n == null ? 0 : n;
    }

    /** Those salons, the last stopped first, at most {@code limit}, after {@code after} (null: the first page). */
    public List<ListedSalon> page(UUID userId, ListedSalon after, int limit) {
        if (after == null) {
            return jdbc.query("SELECT shop_id, stopped_at FROM salon_offer_mutes WHERE user_id = ? "
                    + "AND stopped_at IS NOT NULL ORDER BY stopped_at DESC, shop_id DESC LIMIT ?",
                    (rs, i) -> SalonSaveStore.listed(rs), userId, limit);
        }
        return jdbc.query("SELECT shop_id, stopped_at FROM salon_offer_mutes WHERE user_id = ? "
                        + "AND stopped_at IS NOT NULL AND (stopped_at, shop_id) < (?, ?) "
                        + "ORDER BY stopped_at DESC, shop_id DESC LIMIT ?", (rs, i) -> SalonSaveStore.listed(rs),
                userId, AppointmentStore.at(after.at()), after.shopId(), limit);
    }

    /**
     * Which of these offers, come-back reminders, birthday wishes and last days of a reward go to someone who stopped that salon's messages
     * (for an offer: or only its offers). The salon is the offer's, the visit's or the reward's; a wish is about the salon
     * itself.
     * One statement, each part by a primary key.
     */
    public Set<UUID> stoppedAmong(Collection<Waiting> messages) {
        if (messages.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.query("""
                SELECT t.id FROM unnest(?::uuid[], ?::uuid[], ?::text[], ?::uuid[]) AS t(id, user_id, type, ref_id)
                JOIN salon_offer_mutes x ON x.user_id = t.user_id AND x.shop_id = CASE t.type
                    WHEN 'BOOKING_OFFER' THEN (SELECT o.shop_id FROM salon_offers o WHERE o.id = t.ref_id)
                    WHEN 'BOOKING_COME_BACK' THEN (SELECT a.shop_id FROM appointments a WHERE a.id = t.ref_id)
                    WHEN 'BOOKING_BIRTHDAY' THEN t.ref_id
                    WHEN 'BOOKING_LOYALTY_ENDS' THEN (SELECT r.shop_id FROM loyalty_rewards r WHERE r.id = t.ref_id) END
                WHERE x.stopped_at IS NOT NULL OR t.type = 'BOOKING_OFFER'""", ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                            messages.stream().map(Waiting::id).toArray()));
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid",
                            messages.stream().map(Waiting::userId).toArray()));
                    ps.setArray(3, ps.getConnection().createArrayOf("text",
                            messages.stream().map(Waiting::type).toArray()));
                    ps.setArray(4, ps.getConnection().createArrayOf("uuid",
                            messages.stream().map(Waiting::refId).toArray()));
                }, (rs, i) -> rs.getObject(1, UUID.class)));
    }

    /** A deleted account: which salons' messages it stopped goes. */
    public void forget(UUID userId) {
        jdbc.update("DELETE FROM salon_offer_mutes WHERE user_id = ?", userId);
    }
}
