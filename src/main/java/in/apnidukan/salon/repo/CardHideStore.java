package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Cards nobody sees until our team has looked at what customers told us of them (salon_cards.hidden_at, V292). What is said of
 * a card is said of every version of the salon's with the same own picture, words or link: another line on it changes nothing.
 */
@Repository
public class CardHideStore {

    /** So many different customers within {@link #WITHIN} hide a card. */
    static final int PEOPLE = 3;
    static final Duration WITHIN = Duration.ofDays(30);
    /** One is enough for his own picture, when our team didn't look for so long. */
    static final Duration UNSEEN = Duration.ofHours(1);

    /** Whether two versions ({@code o}, {@code c}) are the same card, or share what may be wrong with it. */
    private static final String SAME = "(o.id = c.id OR o.shop_id = c.shop_id AND o.owner_id = c.owner_id "
            + "AND (o.design = 0 AND c.design = 0 AND o.photo_file_id = c.photo_file_id OR o.words = c.words "
            + "OR o.link = c.link))";

    /** For the person who told us that a card ({@code c}) isn't right to show, it is gone at once, and stays so. */
    static final String TOLD_US = "EXISTS (SELECT 1 FROM salon_card_sends t JOIN salon_cards o ON o.id = t.card_id "
            + "WHERE t.user_id = d.user_id AND t.report_reason = 'NOT_RIGHT' AND " + SAME + ")";

    /** A ready card with a ready line is ours: it never hides by itself. */
    private static final String HIS_OWN = "(c.design = 0 OR c.words IS NOT NULL OR c.link IS NOT NULL)";

    /** Still counts: our team hasn't found it fine since. */
    private static final String OPEN = "(o.fine_to IS NULL OR t.reported_at > o.fine_to)";

    /**
     * Different customers since then, without those who told us of the same before our team found it fine: nobody can hide a
     * card twice. Parameter: since when.
     */
    private static final String ENOUGH = "(SELECT count(DISTINCT t.user_id) FROM salon_card_sends t JOIN salon_cards o "
            + "ON o.id = t.card_id WHERE o.shop_id = c.shop_id AND " + SAME + " AND t.report_reason = "
            + "'NOT_RIGHT' AND t.reported_at > ? AND " + OPEN + " AND NOT EXISTS (SELECT 1 FROM salon_card_sends b "
            + "JOIN salon_cards o ON o.id = b.card_id WHERE b.user_id = t.user_id AND b.report_reason = 'NOT_RIGHT' "
            + "AND b.reported_at <= o.fine_to AND " + SAME + ")) >= " + PEOPLE;

    /** Parameter: told us before then. Once our team found the picture fine, one customer isn't enough any more. */
    private static final String WAITS = "(c.design = 0 AND EXISTS (SELECT 1 FROM salon_card_sends t WHERE t.card_id = c.id "
            + "AND t.report_reason = 'NOT_RIGHT' AND t.reported_at <= ?) AND NOT EXISTS (SELECT 1 FROM salon_cards f "
            + "WHERE f.shop_id = c.shop_id AND f.design = 0 AND f.photo_file_id = c.photo_file_id AND f.fine_at IS NOT NULL))";

    private static final String DUE = "c.taken_off_at IS NULL AND c.ended_at IS NULL AND c.hidden_at IS NULL AND " + HIS_OWN
            + " AND (" + WAITS + " OR " + ENOUGH + ")";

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
                rs.getObject(3, UUID.class)), AppointmentStore.at(now.minus(UNSEEN)), AppointmentStore.at(now.minus(WITHIN)));
    }

    /** Hides it, if it is still due, with every version like it. The caller holds the salon's and the owner's rows. */
    public List<UUID> hide(UUID cardId, Instant now) {
        return jdbc.queryForList("UPDATE salon_cards o SET hidden_at = ? FROM salon_cards c WHERE c.id = ? AND " + DUE + " AND "
                        + SAME + " AND o.hidden_at IS NULL AND o.taken_off_at IS NULL AND o.ended_at IS NULL "
                        + "RETURNING o.id", UUID.class, AppointmentStore.at(now), cardId, AppointmentStore.at(now.minus(UNSEEN)),
                AppointmentStore.at(now.minus(WITHIN)));
    }

    /** A new version with what hides another one is hidden too: choosing it again isn't a way round. */
    public void inherit(UUID cardId) {
        jdbc.update("UPDATE salon_cards n SET hidden_at = x.hidden_at FROM (SELECT min(o.hidden_at) AS hidden_at FROM salon_cards o, "
                + "salon_cards c WHERE c.id = ? AND o.id <> c.id AND o.hidden_at IS NOT NULL AND o.taken_off_at IS NULL "
                + "AND o.ended_at IS NULL AND " + SAME + ") x WHERE n.id = ? AND x.hidden_at IS NOT NULL", cardId,
                cardId);
    }

    /**
     * Nothing wrong with what was reported up to then, on this version and those like it. One found fine twice, or with
     * nothing new, stays as it was. Seen again unless enough customers told us since.
     */
    public List<UUID> fine(UUID cardId, Instant upTo, UUID by, Instant now) {
        jdbc.update("UPDATE salon_cards f SET fine_to = LEAST(?, r.last_report), fine_at = ?, fine_by = ? FROM (SELECT o.id, "
                        + "max(t.reported_at) AS last_report FROM salon_cards c, salon_cards o JOIN salon_card_sends t ON t.card_id = o.id "
                        + "AND t.reported_at IS NOT NULL WHERE c.id = ? AND " + SAME + " GROUP BY o.id) r "
                        + "WHERE f.id = r.id AND (f.fine_to IS NULL OR f.fine_to < LEAST(?, r.last_report))",
                AppointmentStore.at(upTo), AppointmentStore.at(now), by, cardId, AppointmentStore.at(upTo));
        return jdbc.queryForList("UPDATE salon_cards o SET hidden_at = NULL FROM salon_cards c WHERE c.id = ? AND NOT " + ENOUGH
                        + " AND " + SAME + " AND o.hidden_at IS NOT NULL RETURNING o.id", UUID.class, cardId,
                AppointmentStore.at(now.minus(WITHIN)));
    }
}
