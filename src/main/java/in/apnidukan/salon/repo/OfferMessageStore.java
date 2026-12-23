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

    private static final String COUNT = "SELECT count(*), count(*) FILTER (WHERE " + HAD_ONE + ") FROM ("
            + SalonOfferStore.RECIPIENTS + ") r";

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
     * @param couldGet  the salon's past customers who take its offers
     * @param alreadyHad of them, those who had one in the 7 days before
     */
    public record Counts(int couldGet, int alreadyHad) {
        public int turn() {
            return couldGet - alreadyHad;
        }
    }

    /** Who an offer message from this salon would go to on this day. */
    public Counts counts(UUID shopId, LocalDate day) {
        return jdbc.queryForObject(COUNT, (rs, i) -> new Counts(rs.getInt(1), rs.getInt(2)), shopId,
                day.minusDays(DAYS_APART), shopId, shopId, shopId);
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

    /** Messages due by now, the longest waiting first. */
    public List<Due> due(Instant now, int limit) {
        return jdbc.query("SELECT offer_id, shop_id FROM salon_offer_messages WHERE due_at <= ? "
                        + "ORDER BY due_at, offer_id LIMIT ?", (rs, i) -> new Due(rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class)), AppointmentStore.at(now), limit);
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

    /** Went to this many more. */
    public void told(UUID offerId, int people, Instant now) {
        jdbc.update("UPDATE salon_offer_messages SET told = told + ?, sent_at = COALESCE(sent_at, ?) WHERE offer_id = ?",
                people, AppointmentStore.at(now), offerId);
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
