package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.OfferPrice;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The salon_offers, salon_offer_services, salon_offer_prices (V282) tables, and the offer switch in
 * salon_customer_prefs (V37), in plain SQL. Who stopped one salon's offers: SalonStopStore.
 */
@Repository
public class SalonOfferStore {

    /**
     * An offer's columns with its services (from salon_offer_services) and its fixed prices (salon_offer_prices, by
     * primary key), one text of "service|list|offer|from|lowest|lowest from|full 30 days" pieces: see prices().
     */
    private static final String COLUMNS = """
            SELECT o.id, o.shop_id, o.percent_off, o.all_services, o.starts_on, o.ends_on, o.from_min, o.to_min,
                o.ended_at, o.notified, o.created_at, o.prices_fixed_at,
                ARRAY(SELECT x.service_id FROM salon_offer_services x WHERE x.offer_id = o.id) AS service_ids,
                (SELECT string_agg(p.service_id || '|' || p.list_price_paise || '|' || p.offer_price_paise || '|'
                        || p.price_is_from || '|' || COALESCE(p.lowest_price_paise::text, '') || '|'
                        || p.lowest_is_from || '|' || p.full_30_days, ',')
                    FROM salon_offer_prices p WHERE p.offer_id = o.id) AS prices""";

    private static final String OFFER = COLUMNS + " FROM salon_offers o";

    /** The owner's list: also how many bookings (not cancelled) each brought. */
    private static final String LISTED = COLUMNS + """
            , (SELECT count(DISTINCT s.appointment_id) FROM appointment_services s
               JOIN appointments a ON a.id = s.appointment_id
               WHERE s.offer_id = o.id AND a.kind = 'BOOKING'
                 AND a.status NOT IN ('CANCELLED_BY_CUSTOMER', 'CANCELLED_BY_SALON')) AS bookings,
            m.offer_id IS NOT NULL AS has_message, m.due_at, m.told, m.sent_at,
            m.due_at IS NOT NULL AND EXISTS (SELECT 1 FROM salon_offer_messages b JOIN salon_offers p ON p.id = b.offer_id
                WHERE b.shop_id = o.shop_id AND b.due_at IS NOT NULL
                  AND (p.created_at, p.id) < (o.created_at, o.id)) AS after_another
            FROM salon_offers o LEFT JOIN salon_offer_messages m ON m.offer_id = o.id""";

    private static final String LIST = LISTED + """
             WHERE o.shop_id = ?
            ORDER BY (o.ended_at IS NULL AND o.ends_on >= ?) DESC, o.created_at DESC, o.id LIMIT ?""";

    /**
     * Everyone who could get an offer message if they take them (RECIPIENTS before the switches). What the owner is told
     * is decided from these, so it never changes when somebody stops his messages. One parameter: the salon, twice.
     */
    static final String VISITORS = """
            SELECT DISTINCT a.customer_id FROM appointments a
            JOIN users u ON u.id = a.customer_id AND u.deleted_at IS NULL
            WHERE a.shop_id = ? AND a.kind = 'BOOKING' AND a.status = 'COMPLETED' AND a.customer_id IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.user_id = a.customer_id AND m.shop_id = ?)
            """;

    /** Whether r.customer_id (r: VISITORS) takes this salon's offers. One parameter: the salon. */
    static final String TAKES_OFFERS = """
            NOT EXISTS (SELECT 1 FROM salon_customer_prefs p WHERE p.user_id = r.customer_id AND NOT p.salon_offers)
              AND NOT EXISTS (SELECT 1 FROM salon_offer_mutes x WHERE x.user_id = r.customer_id AND x.shop_id = ?)""";

    /**
     * The salon's past customers an offer message goes to: anyone who completed an online booking there, whose
     * account isn't deleted, who doesn't work in it (owner, helper or barber), and who hasn't switched offer messages
     * off (from every salon, or from this one). One parameter: the salon, three times.
     */
    static final String RECIPIENTS = "SELECT r.customer_id FROM (" + VISITORS + ") r WHERE " + TAKES_OFFERS;

    private final JdbcTemplate jdbc;

    public SalonOfferStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** An offer, how many bookings (not cancelled) were made with it, and its message (null: none was noted, V283). */
    public record Listed(SalonOffer offer, int bookings, Message message) {
    }

    /**
     * @param dueAt        when it goes, or goes on; null once it is done
     * @param sentAt       when it went; null when it hasn't, or was dropped
     * @param afterAnother an offer published before this one has a message waiting: that one goes first
     */
    public record Message(Instant dueAt, int told, Instant sentAt, boolean afterAnother) {
    }

    public void insert(SalonOffer o, UUID by) {
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, from_min, "
                        + "to_min, notified, created_by, created_at, prices_fixed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                o.id(), o.shopId(), o.percentOff(), o.allServices(), o.startsOn(), o.endsOn(), o.fromMin(), o.toMin(),
                o.notified(), by, AppointmentStore.at(o.createdAt()),
                o.pricesFixedAt() == null ? null : AppointmentStore.at(o.pricesFixedAt()));
        for (UUID s : o.serviceIds()) {
            jdbc.update("INSERT INTO salon_offer_services (offer_id, service_id) VALUES (?, ?)", o.id(), s);
        }
        insertPrices(o.id(), o.prices().values());
    }

    private void insertPrices(UUID offerId, Collection<OfferPrice> prices) {
        jdbc.batchUpdate("INSERT INTO salon_offer_prices (offer_id, service_id, list_price_paise, offer_price_paise, "
                        + "price_is_from, lowest_price_paise, lowest_is_from, full_30_days) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                prices.stream().map(p -> new Object[] {offerId, p.serviceId(), p.listPaise(), p.offerPaise(), p.from(),
                        p.lowestPaise(), p.lowestFrom(), p.full30Days()}).toList(),
                new int[] {Types.OTHER, Types.OTHER, Types.BIGINT, Types.BIGINT, Types.BOOLEAN, Types.BIGINT,
                        Types.BOOLEAN, Types.BOOLEAN});
    }

    /** The prices of an offer from before V282, fixed now (its row is locked: lock()). */
    public void fixPrices(UUID offerId, Collection<OfferPrice> prices, Instant now) {
        insertPrices(offerId, prices);
        jdbc.update("UPDATE salon_offers SET prices_fixed_at = ? WHERE id = ?", AppointmentStore.at(now), offerId);
    }

    /**
     * Offers running or to come whose prices aren't fixed (OfferPricesJob), the ones ending first, after this one in
     * that order (its last day and id).
     */
    public List<SalonOffer> unfixed(LocalDate lastDay, UUID after, int limit) {
        return jdbc.query(OFFER + " WHERE o.prices_fixed_at IS NULL AND o.ended_at IS NULL AND o.ends_on >= ? "
                + "AND (o.ends_on, o.id) > (?, ?) ORDER BY o.ends_on, o.id LIMIT ?", SalonOfferStore::offer, lastDay,
                lastDay, after, limit);
    }

    /** The salon's offers published before {@code until} and not over at {@code from} (LowestPrice's fourth rule). */
    public List<SalonOffer> offeredBetween(UUID shopId, Instant from, Instant until) {
        return jdbc.query(OFFER + " WHERE o.shop_id = ? AND o.ends_on >= ? AND o.created_at < ? "
                        + "AND (o.ended_at IS NULL OR o.ended_at > ?)", SalonOfferStore::offer, shopId,
                LocalDate.ofInstant(from, SalonTime.ZONE), AppointmentStore.at(until), AppointmentStore.at(from));
    }

    /** The salon's offers not ended early that last until {@code from} or later, soonest first. */
    public List<SalonOffer> current(UUID shopId, LocalDate from) {
        return jdbc.query(OFFER + " WHERE o.shop_id = ? AND o.ended_at IS NULL AND o.ends_on >= ? "
                + "ORDER BY o.starts_on, o.percent_off DESC, o.id", SalonOfferStore::offer, shopId, from);
    }

    /** current() for several salons in one statement (their setups read together for a page of salon cards). */
    public List<SalonOffer> currentAll(Collection<UUID> shopIds, LocalDate from) {
        if (shopIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(CURRENT_ALL, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", shopIds.toArray()));
            ps.setObject(2, from);
        }, SalonOfferStore::offer);
    }

    private static final String CURRENT_ALL = OFFER + " WHERE o.shop_id = ANY(?) AND o.ended_at IS NULL "
            + "AND o.ends_on >= ? ORDER BY o.starts_on, o.percent_off DESC, o.id";

    /**
     * The salon's offers, each with its bookings (the owner's list): those running or to come on {@code today} first
     * (so each can be ended), then the rest; newest first within each.
     */
    public List<Listed> list(UUID shopId, LocalDate today, int limit) {
        return jdbc.query(LIST, SalonOfferStore::listed, shopId, today, limit);
    }

    /** One offer as list() has it. */
    public Listed listed(UUID offerId) {
        return jdbc.queryForObject(LISTED + " WHERE o.id = ?", SalonOfferStore::listed, offerId);
    }

    private static Listed listed(ResultSet rs, int i) throws SQLException {
        return new Listed(offer(rs, i), rs.getInt("bookings"), !rs.getBoolean("has_message") ? null
                : new Message(instant(rs, "due_at"), rs.getInt("told"), instant(rs, "sent_at"),
                        rs.getBoolean("after_another")));
    }

    /** One of the salon's offers, its row locked until the transaction ends. */
    public Optional<SalonOffer> lock(UUID shopId, UUID offerId) {
        // NO KEY UPDATE: bookings checking their key to it (FOR KEY SHARE) aren't held up
        return jdbc.query(OFFER + " WHERE o.id = ? AND o.shop_id = ? FOR NO KEY UPDATE OF o", SalonOfferStore::offer,
                offerId, shopId).stream().findFirst();
    }

    public void end(UUID offerId, Instant now) {
        jdbc.update("UPDATE salon_offers SET ended_at = ? WHERE id = ? AND ended_at IS NULL",
                AppointmentStore.at(now), offerId);
    }

    /** How many got its message, once nothing more of it goes (until then: how many were expected). */
    public void setNotified(UUID offerId, int people) {
        jdbc.update("UPDATE salon_offers SET notified = ? WHERE id = ? AND notified <> ?", people, offerId, people);
    }

    // ---------- the customer's switches ----------

    /** Offer messages from salons they visited: on unless switched off. */
    public boolean wantsOffers(UUID customerId) {
        List<Boolean> on = jdbc.queryForList("SELECT salon_offers FROM salon_customer_prefs WHERE user_id = ?",
                Boolean.class, customerId);
        return on.isEmpty() || on.get(0);
    }

    public void setWantsOffers(UUID customerId, boolean on, Instant now) {
        jdbc.update("INSERT INTO salon_customer_prefs (user_id, come_back_reminders, salon_offers, updated_at) "
                        + "VALUES (?, true, ?, ?) ON CONFLICT (user_id) DO UPDATE SET salon_offers = "
                        + "EXCLUDED.salon_offers, updated_at = EXCLUDED.updated_at",
                customerId, on, AppointmentStore.at(now));
    }

    /** They completed an online booking at this salon (only then can they get its offer messages). */
    public boolean visited(UUID customerId, UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM appointments WHERE "
                + "customer_id = ? AND shop_id = ? AND kind = 'BOOKING' AND status = 'COMPLETED')", Boolean.class,
                customerId, shopId));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static SalonOffer offer(ResultSet rs, int i) throws SQLException {
        OffsetDateTime ended = rs.getObject("ended_at", OffsetDateTime.class);
        OffsetDateTime fixed = rs.getObject("prices_fixed_at", OffsetDateTime.class);
        return new SalonOffer(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                rs.getInt("percent_off"), rs.getBoolean("all_services"), ids(rs.getArray("service_ids")),
                rs.getObject("starts_on", LocalDate.class), rs.getObject("ends_on", LocalDate.class),
                (Integer) rs.getObject("from_min"), (Integer) rs.getObject("to_min"),
                ended == null ? null : ended.toInstant(), rs.getInt("notified"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(), prices(rs.getString("prices")),
                fixed == null ? null : fixed.toInstant());
    }

    /** The prices COLUMNS put in one text; none: null. */
    static Map<UUID, OfferPrice> prices(String text) {
        if (text == null) {
            return Map.of();
        }
        Map<UUID, OfferPrice> out = new HashMap<>();
        for (String piece : text.split(",", -1)) {
            String[] p = piece.split("\\|", -1);
            UUID service = UUID.fromString(p[0]);
            out.put(service, new OfferPrice(service, Long.parseLong(p[1]), Long.parseLong(p[2]),
                    Boolean.parseBoolean(p[3]), p[4].isEmpty() ? null : Long.valueOf(p[4]), Boolean.parseBoolean(p[5]),
                    Boolean.parseBoolean(p[6])));
        }
        return out;
    }

    private static Set<UUID> ids(Array a) throws SQLException {
        return a == null ? Set.of() : new HashSet<>(Arrays.asList((UUID[]) a.getArray()));
    }
}
