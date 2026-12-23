package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Offers' messages and whose turn it is (salon_offer_messages and salon_message_turns, V283): what waits to go, and at
 * most one a week from a salon to a person.
 */
@Repository
public class OfferMessageStore {

    /** A person can get a salon's next offer message this many India days after the last one. */
    public static final int DAYS_APART = 7;

    /** Those of a salon's RECIPIENTS who had one in the last days: one more parameter, the last day that is too late. */
    private static final String HAD_ONE = "EXISTS (SELECT 1 FROM salon_message_turns t WHERE t.shop_id = ? "
            + "AND t.user_id = r.customer_id AND t.last_on > ?)";

    private static final String COUNT = "SELECT count(*), count(*) FILTER (WHERE " + HAD_ONE + "), "
            + "count(*) FILTER (WHERE NOT " + HAD_ONE + " AND "
            + SalonOfferStore.TAKES_OFFERS.replace("{who}", "r.customer_id") + ") FROM (" + SalonOfferStore.VISITORS + ") r";

    /** ON CONFLICT ... WHERE: two servers taking the same person at once, only one gets them. */
    private static final String CLAIM = "INSERT INTO salon_message_turns (shop_id, user_id, last_on) "
            + "SELECT ?, r.customer_id, ? FROM (" + SalonOfferStore.RECIPIENTS + ") r WHERE NOT " + HAD_ONE
            + " ORDER BY r.customer_id LIMIT ? ON CONFLICT (shop_id, user_id) DO UPDATE SET last_on = EXCLUDED.last_on "
            + "WHERE salon_message_turns.last_on <= ? RETURNING user_id";

    private final JdbcTemplate jdbc;

    public OfferMessageStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param visited    who visited through the app, whether they take its offers or not
     * @param alreadyHad of them, those who had one in the 7 days before
     * @param turn       who gets the next: they take its offers and didn't have one. Only this one changes when somebody
     *                   stops the salon's messages, so nothing but a number of 5 or more may be told from it
     */
    public record Counts(int visited, int alreadyHad, int turn) {
    }

    /** Who an offer message from this salon would go to on this day. */
    public Counts counts(UUID shopId, LocalDate day) {
        return jdbc.queryForObject(COUNT, (rs, i) -> new Counts(rs.getInt(1), rs.getInt(2), rs.getInt(3)), shopId,
                day.minusDays(DAYS_APART), shopId, day.minusDays(DAYS_APART), shopId, shopId, shopId);
    }

    /** Takes the turn of up to {@code limit} of them for today, and returns them; fewer than that: nobody is left. */
    public List<UUID> claim(UUID shopId, LocalDate today, int limit) {
        LocalDate before = today.minusDays(DAYS_APART);
        return jdbc.queryForList(CLAIM, UUID.class, shopId, today, shopId, shopId, shopId, shopId, before, limit,
                before);
    }

    /** This offer's message is to go at {@code dueAt}. */
    public void add(UUID offerId, UUID shopId, Instant dueAt) {
        jdbc.update("INSERT INTO salon_offer_messages (offer_id, shop_id, due_at) VALUES (?, ?, ?)", offerId, shopId,
                AppointmentStore.at(dueAt));
    }

    /** Another offer of this salon has a message that hasn't gone (to everybody) yet. */
    public boolean waiting(UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_offer_messages "
                + "WHERE shop_id = ? AND due_at IS NOT NULL)", Boolean.class, shopId));
    }

    public record Due(UUID offerId, UUID shopId) {
    }

    /**
     * Messages due by now, one a salon (its first published), those none of which went yet first, then the ones whose
     * last went longest ago: salons take turns also from round to round.
     */
    public List<Due> due(Instant now, int limit) {
        return jdbc.query("SELECT m.offer_id, m.shop_id FROM salon_offer_messages m "
                        + "JOIN salon_offers o ON o.id = m.offer_id WHERE m.due_at <= ? AND NOT EXISTS (SELECT 1 "
                        + "FROM salon_offer_messages b JOIN salon_offers p ON p.id = b.offer_id WHERE b.shop_id = m.shop_id "
                        + "AND b.due_at <= ? AND (p.created_at, p.id) < (o.created_at, o.id)) "
                        + "ORDER BY m.last_at NULLS FIRST, m.due_at, o.created_at, m.offer_id LIMIT ?",
                (rs, i) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), AppointmentStore.at(now),
                AppointmentStore.at(now), limit);
    }

    /** The salon's offers whose message hasn't gone (to everybody) yet, always in the same order (each is then locked). */
    public List<UUID> waitingOffers(UUID shopId) {
        return jdbc.queryForList("SELECT offer_id FROM salon_offer_messages WHERE shop_id = ? AND due_at IS NOT NULL "
                + "ORDER BY offer_id", UUID.class, shopId);
    }

    /** When this offer's message is due (read under the offer's lock); empty once it is done. */
    public java.util.Optional<Instant> dueAt(UUID offerId) {
        return jdbc.query("SELECT due_at FROM salon_offer_messages WHERE offer_id = ? AND due_at IS NOT NULL",
                (rs, i) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant(), offerId).stream().findFirst();
    }

    /** Whether it is still due (read under the offer's lock). */
    public boolean stillDue(UUID offerId, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_offer_messages "
                + "WHERE offer_id = ? AND due_at <= ?)", Boolean.class, offerId, AppointmentStore.at(now)));
    }

    public void postpone(UUID offerId, Instant dueAt) {
        jdbc.update("UPDATE salon_offer_messages SET due_at = ? WHERE offer_id = ?", AppointmentStore.at(dueAt),
                offerId);
    }

    /** Went to this many more (0: nobody was left; it went all the same). */
    public void told(UUID offerId, int people, Instant now) {
        jdbc.update("UPDATE salon_offer_messages SET told = told + ?, sent_at = COALESCE(sent_at, ?), last_at = ? "
                + "WHERE offer_id = ?", people, AppointmentStore.at(now), AppointmentStore.at(now), offerId);
    }

    /**
     * Those of the people just claimed whose account was deleted at that moment: their turn is taken out again. The
     * claim waited for the deletion (the turn's key to users), so this statement sees it; and one that starts now waits
     * for us, and deletes the turn itself.
     */
    public java.util.Set<UUID> forgetDeleted(UUID shopId, List<UUID> claimed) {
        return new java.util.HashSet<>(jdbc.query("DELETE FROM salon_message_turns t USING users u WHERE t.shop_id = ? "
                        + "AND t.user_id = ANY (?) AND u.id = t.user_id AND u.deleted_at IS NOT NULL RETURNING t.user_id",
                ps -> {
                    ps.setObject(1, shopId);
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", claimed.toArray()));
                }, (rs, i) -> rs.getObject(1, UUID.class)));
    }

    /** Nothing more goes; returns how many got it (none was waiting: empty, nothing changes). Under the offer's lock. */
    public java.util.Optional<Integer> finish(UUID offerId) {
        return jdbc.queryForList("UPDATE salon_offer_messages SET due_at = NULL WHERE offer_id = ? "
                + "AND due_at IS NOT NULL RETURNING told", Integer.class, offerId).stream().findFirst();
    }

    /** Turns long over, up to {@code limit}; returns how many went. */
    public int forgetOld(LocalDate today, int limit) {
        return jdbc.update("DELETE FROM salon_message_turns WHERE (shop_id, user_id) IN (SELECT shop_id, user_id "
                + "FROM salon_message_turns WHERE last_on <= ? LIMIT ?)", today.minusDays(DAYS_APART), limit);
    }

    /** A deleted account: which salons wrote to it goes. */
    public void forget(UUID userId) {
        jdbc.update("DELETE FROM salon_message_turns WHERE user_id = ?", userId);
    }
}
