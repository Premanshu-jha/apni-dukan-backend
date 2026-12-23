package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Cards nobody sees until our team has looked at what customers told us of them (salon_cards.hidden_at, V292). What is said of
 * a card is said of every version of the salon's with the same own picture, words or link: another line on it changes nothing.
 * In every statement, {@code o} is the card something is known of, and {@code c} the one it may matter for.
 */
@Repository
public class CardHideStore {

    /** So many different customers within {@link #WITHIN} hide a card. */
    static final int PEOPLE = 3;
    static final Duration WITHIN = Duration.ofDays(30);
    /** One is enough for his own picture, when our team didn't look for so long. */
    static final Duration UNSEEN = Duration.ofHours(1);
    /** One person hides one card so often by that. */
    static final Duration ONE_ALONE = Duration.ofDays(1);

    private static final String SAME_PICTURE = "o.design = 0 AND c.design = 0 AND o.photo_file_id = c.photo_file_id";

    private static final String HIS = "o.shop_id = c.shop_id AND o.owner_id = c.owner_id";

    /** Whether two versions are the same card, or share what may be wrong with it. */
    private static final String SAME = "(o.id = c.id OR " + HIS + " AND (" + SAME_PICTURE + " OR o.words = c.words "
            + "OR o.link = c.link))";

    /** What hides {@code o} hides {@code c}. Anybody can report an ad: that reaches his messages' cards only by the picture. */
    private static final String HIDES = SAME + " AND (o.kind <> 'NEW_PEOPLE' OR c.kind = 'NEW_PEOPLE' OR " + SAME_PICTURE + ")";

    /** The same, by one person's word about his picture: only cards with that picture, not those that share words or a link. */
    private static final String SAME_PICTURE_AS = "(o.id = c.id OR " + HIS + " AND " + SAME_PICTURE + ")";

    /**
     * Who found {@code o} fine has seen all that is his own on {@code c}: its picture, words and link are each the same, or
     * not there.
     */
    static final String SEEN_WITH = "(o.id = c.id OR " + SAME + " AND (c.design <> 0 OR " + SAME_PICTURE + ") "
            + "AND (c.words IS NULL OR o.words = c.words) AND (c.link IS NULL OR o.link = c.link))";

    /** For the person who told us that a card ({@code c}) isn't right to show, it is gone at once, and stays so. */
    static final String TOLD_US = "EXISTS (SELECT 1 FROM salon_card_sends t JOIN salon_cards o ON o.id = t.card_id "
            + "WHERE t.user_id = d.user_id AND t.report_reason = 'NOT_RIGHT' AND " + SAME + ")";

    /** A ready card with a ready line is ours: it never hides by itself. */
    private static final String HIS_OWN = "(c.design = 0 OR c.words IS NOT NULL OR c.link IS NOT NULL)";

    /**
     * A report ({@code t}) that may hide a card ({@code c}): not found fine, and by somebody whose word our team didn't find wrong at two moments (one "fine" may be of two reminders with the same card), nor of all
     * that is on this one.
     */
    private static final String COUNTS = "t.report_reason = 'NOT_RIGHT' AND t.found_fine_at IS NULL "
            + "AND (SELECT count(DISTINCT b.found_fine_at) FROM salon_card_sends b WHERE b.user_id = t.user_id) < 2 "
            + "AND NOT EXISTS (SELECT 1 FROM salon_card_sends b JOIN salon_cards o ON o.id = b.card_id "
            + "WHERE b.user_id = t.user_id AND b.found_fine_at IS NOT NULL AND " + SEEN_WITH + ")";

    /** Owns or works at a salon: three of a rival's people aren't three customers. */
    private static final String SALON_PEOPLE = "EXISTS (SELECT 1 FROM shop_members m JOIN shops w ON w.id = m.shop_id "
            + "AND w.type = 'SALON' WHERE m.user_id = t.user_id)";

    /** Alone, about his picture, only an owner's word doesn't count: whoever works at a salon may be the one in the photo. */
    private static final String SALON_OWNER = "EXISTS (SELECT 1 FROM shop_members m JOIN shops w ON w.id = m.shop_id "
            + "AND w.type = 'SALON' WHERE m.user_id = t.user_id AND m.role = 'OWNER')";

    /** Seven days on Clozest when they told us, or kept a booking: three new accounts take a minute to make. */
    private static final String KNOWN = "(EXISTS (SELECT 1 FROM users u WHERE u.id = t.user_id "
            + "AND u.created_at <= t.reported_at - INTERVAL '7 days') OR EXISTS (SELECT 1 FROM appointments a "
            + "WHERE a.customer_id = t.user_id AND a.kind = 'BOOKING' AND a.status = 'COMPLETED'))";

    /**
     * Different customers since then. What they said of another card before our team found this one fine doesn't count: all that
     * is on this one was seen since. Parameter: since when.
     */
    private static final String ENOUGH = "(SELECT count(DISTINCT t.user_id) FROM salon_card_sends t JOIN salon_cards o "
            + "ON o.id = t.card_id WHERE o.shop_id = c.shop_id AND " + HIDES + " AND t.reported_at > ? "
            + "AND (o.id = c.id OR c.fine_at IS NULL OR t.reported_at > c.fine_at) AND " + COUNTS
            + " AND NOT " + SALON_PEOPLE + " AND " + KNOWN + ") >= " + PEOPLE;

    /**
     * A report on this very card, his own picture, that hides it alone. New accounts too: whose photo was misused may have just
     * signed up. Parameters: told us before then; and hid no other card since then.
     */
    private static final String ALONE = "c.design = 0 AND t.card_id = c.id AND t.reported_at <= ? AND " + COUNTS
            + " AND NOT " + SALON_OWNER
            + " AND NOT EXISTS (SELECT 1 FROM salon_card_sends b WHERE b.user_id = t.user_id AND b.id <> t.id AND b.hid_at > ?)";

    /** Not hidden yet; or only by one person's word, and now there are enough, which reaches further. */
    private static final String DUE = "c.taken_off_at IS NULL AND c.ended_at IS NULL AND " + HIS_OWN
            + " AND (c.hidden_at IS NULL AND EXISTS (SELECT 1 FROM salon_card_sends t WHERE " + ALONE
            + ") OR (c.hidden_at IS NULL OR c.hidden_alone) AND " + ENOUGH + ")";

    private static final String HIDE_LIKE = "UPDATE salon_cards c SET hidden_at = ?, hidden_alone = o.hidden_alone "
            + "FROM salon_cards o WHERE o.id = ? AND c.id <> o.id AND c.hidden_at IS NULL AND c.taken_off_at IS NULL "
            + "AND c.ended_at IS NULL AND ";

    private final JdbcTemplate jdbc;

    public CardHideStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A card to hide, and whose rows to hold first. */
    public record Due(UUID cardId, UUID shopId, UUID ownerId) {
    }

    /** Those told us about, by ix_salon_card_sends_reported. */
    public List<Due> due(Instant now) {
        return jdbc.query("SELECT c.id, c.shop_id, c.owner_id FROM salon_cards c WHERE c.id IN (SELECT card_id "
                + "FROM salon_card_sends WHERE reported_at IS NOT NULL AND report_reason = 'NOT_RIGHT') AND " + DUE
                + " ORDER BY c.id", (rs, i) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class)), at(now, UNSEEN), at(now, ONE_ALONE), at(now, WITHIN));
    }

    /**
     * Hides it, if it is still due, with every version like it (by one person's word: with the same picture). The caller holds
     * the salon's and the owner's rows. Returns those seen until now.
     */
    public List<UUID> hide(UUID cardId, Instant now) {
        record Hid(boolean now, boolean alone) {
        }
        Hid hid = jdbc.query("UPDATE salon_cards c SET hidden_at = COALESCE(c.hidden_at, ?), hidden_alone = NOT " + ENOUGH
                        + " WHERE c.id = ? AND " + DUE + " RETURNING c.hidden_at = ?, c.hidden_alone",
                (rs, i) -> new Hid(rs.getBoolean(1), rs.getBoolean(2)), AppointmentStore.at(now), at(now, WITHIN), cardId,
                at(now, UNSEEN), at(now, ONE_ALONE), at(now, WITHIN), AppointmentStore.at(now)).stream().findFirst().orElse(null);
        if (hid == null) {
            return List.of();
        }
        if (hid.alone()) {
            jdbc.update("UPDATE salon_card_sends SET hid_at = ? WHERE id = (SELECT t.id FROM salon_cards c, salon_card_sends t "
                            + "WHERE c.id = ? AND " + ALONE + " ORDER BY t.reported_at, t.id LIMIT 1)",
                    AppointmentStore.at(now), cardId, at(now, UNSEEN), at(now, ONE_ALONE));
        }
        List<UUID> hidden = new ArrayList<>(jdbc.queryForList(hid.alone() ? HIDE_LIKE + SAME_PICTURE_AS + " RETURNING c.id"
                : HIDE_LIKE + HIDES + " RETURNING c.id", UUID.class, AppointmentStore.at(now), cardId));
        if (hid.now()) {
            hidden.add(cardId);
        }
        return hidden;
    }

    /**
     * A new version with what hides another one is hidden too: choosing it again isn't a way round. Not when our team has seen
     * all of it since, and found it fine.
     */
    public void inherit(UUID cardId) {
        jdbc.update("UPDATE salon_cards n SET hidden_at = x.hidden_at, hidden_alone = x.alone FROM (SELECT "
                + "max(o.hidden_at) AS hidden_at, bool_and(o.hidden_alone) FILTER (WHERE o.hidden_at IS NOT NULL) AS alone, "
                + "max(o.fine_at) FILTER (WHERE o.hidden_at IS NULL AND " + SEEN_WITH + ") AS fine_at FROM salon_cards o, "
                + "salon_cards c WHERE c.id = ? AND o.id <> c.id AND o.taken_off_at IS NULL AND o.ended_at IS NULL AND "
                + HIDES + " AND (o.hidden_at IS NULL OR NOT o.hidden_alone OR " + SAME_PICTURE + ")) x WHERE n.id = ? AND x.hidden_at > COALESCE(x.fine_at, '-infinity')", cardId, cardId);
    }

    /**
     * Nothing wrong with this card, nor with what was reported up to then on it and on those of which our team saw everything
     * with it ({@link #SEEN_WITH}). Another card with the same words but his own picture stays as it is: nobody looked at that.
     * One found fine twice, or with nothing new, stays as it was. Seen again unless enough customers told us since.
     */
    public List<UUID> fine(UUID cardId, Instant upTo, UUID by, Instant now) {
        jdbc.update("UPDATE salon_cards f SET fine_to = GREATEST(f.fine_to, LEAST(?, r.last_report)), fine_at = ?, fine_by = ? FROM (SELECT c.id, "
                        + "(SELECT max(t.reported_at) FROM salon_card_sends t WHERE t.card_id = c.id) AS last_report "
                        + "FROM salon_cards o, salon_cards c WHERE o.id = ? AND " + SEEN_WITH + ") r "
                        + "WHERE f.id = r.id AND (f.hidden_at IS NOT NULL OR r.last_report IS NOT NULL "
                        + "AND (f.fine_to IS NULL OR f.fine_to < LEAST(?, r.last_report)))",
                AppointmentStore.at(upTo), AppointmentStore.at(now), by, cardId, AppointmentStore.at(upTo));
        jdbc.update("UPDATE salon_card_sends t SET found_fine_at = ? FROM salon_cards o, salon_cards c WHERE o.id = ? AND "
                        + SEEN_WITH + " AND t.card_id = c.id AND t.report_reason = 'NOT_RIGHT' AND t.reported_at <= ? "
                        + "AND t.found_fine_at IS NULL", AppointmentStore.at(now), cardId, AppointmentStore.at(upTo));
        return jdbc.queryForList("UPDATE salon_cards c SET hidden_at = NULL FROM salon_cards o WHERE o.id = ? AND "
                        + SEEN_WITH + " AND c.hidden_at IS NOT NULL AND NOT " + ENOUGH + " RETURNING c.id", UUID.class, cardId,
                at(now, WITHIN));
    }

    /** Our team put these back: what was told us of them up to now was wrong too, or they would hide again within a minute. */
    public void putBack(List<UUID> cardIds, UUID by, Instant now) {
        Object[] ids = cardIds.toArray();
        jdbc.update("UPDATE salon_cards f SET fine_to = r.last_report, fine_at = ?, fine_by = ? FROM (SELECT card_id, "
                + "max(reported_at) AS last_report FROM salon_card_sends WHERE card_id = ANY (?) AND reported_at IS NOT NULL "
                + "GROUP BY card_id) r WHERE f.id = r.card_id AND (f.fine_to IS NULL OR f.fine_to < r.last_report)", ps -> {
                    ps.setObject(1, AppointmentStore.at(now));
                    ps.setObject(2, by);
                    ps.setArray(3, ps.getConnection().createArrayOf("uuid", ids));
                });
        jdbc.update("UPDATE salon_card_sends SET found_fine_at = ? WHERE card_id = ANY (?) AND report_reason = 'NOT_RIGHT' "
                + "AND found_fine_at IS NULL", ps -> {
                    ps.setObject(1, AppointmentStore.at(now));
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", ids));
                });
    }

    /** Whether a card of this salon or this owner is hidden, and our team hasn't decided on it yet. */
    public boolean anyHidden(UUID shopId, UUID ownerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_cards WHERE hidden_at IS NOT NULL "
                + "AND taken_off_at IS NULL AND ended_at IS NULL AND (shop_id = ? OR owner_id = ?))", Boolean.class, shopId,
                ownerId));
    }

    private static OffsetDateTime at(Instant now, Duration before) {
        return AppointmentStore.at(now.minus(before));
    }
}
