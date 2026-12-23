package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardDid;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.SocialLink;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The salon_card_sends table (V290): one row a person and message that went with a salon's own card, with what the person
 * did. Also one a person who told us about an ad ({@link #reportAd}), so our team finds all reports in one place. Every read and write by a person is of their own rows only; the owner gets totals.
 */
@Repository
public class CardSendStore {

    /** A booking this long after the card was seen counts as "then booked". */
    public static final Duration THEN_BOOKED = Duration.ofDays(14);

    private final JdbcTemplate jdbc;

    public CardSendStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A card going with one message now. {@code id}: the send's own, in the message's address. */
    public record Outgoing(UUID id, UUID cardId, UUID shopId, CardKind kind, CardLine line, List<String> services,
                           UUID photoFileId) {
        public Outgoing {
            services = List.copyOf(services);
        }
    }

    public void add(Outgoing o, UUID userId, Instant now) {
        jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, line, services, photo_file_id, "
                + "sent_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", ps -> {
                    ps.setObject(1, o.id());
                    ps.setObject(2, o.cardId());
                    ps.setObject(3, userId);
                    ps.setObject(4, o.shopId());
                    ps.setString(5, o.kind().name());
                    ps.setString(6, o.line() == null ? null : o.line().name());
                    ps.setArray(7, ps.getConnection().createArrayOf("text", o.services().toArray()));
                    ps.setObject(8, o.photoFileId());
                    ps.setObject(9, AppointmentStore.at(now));
                });
    }

    /**
     * A card as the person it went to may see it now.
     * @param available    our team didn't take it off, it isn't hidden (also from them alone, as they told us), and the salon is live and still its owner's
     * @param photoFileId  its photo while customers may see that one (an own picture: with the card); null otherwise
     * @param madeWithAi   that photo must say so
     * @param phoneOf      whose number it may show: null when it doesn't, or the owner switched it off since
     */
    public record View(UUID id, UUID shopId, String salonName, String area, String city, CardKind kind, boolean available,
                       int design, CardLine line, String words, List<String> services, UUID photoFileId,
                       boolean madeWithAi, SocialLink link, UUID phoneOf, boolean reported) {
        public View {
            services = List.copyOf(services);
        }
    }

    /** This person's cards among these ids, sent after {@code oldest}. */
    public List<View> views(UUID userId, Collection<UUID> ids, Instant oldest) {
        return jdbc.query("SELECT d.id, d.shop_id, s.name, s.area, s.city, d.kind, d.line, d.services, d.reported_at, "
                        + "c.design, c.words, (c.made_with_ai AND d.photo_file_id = c.photo_file_id) "
                        + "OR " + SalonOwnCardStore.KNOWN_AI + " AS ai, c.link, c.link_site, c.link_page, "
                        + "c.taken_off_at IS NULL AND c.hidden_at IS NULL AND c.ended_at IS NULL AND c.check_state = 'OK' "
                        + "AND s.status = 'APPROVED' AND NOT " + CardHideStore.TOLD_US + " "
                        + "AND " + SalonOwnCardStore.BY_ITS_OWNER + " AS available, "
                        + "CASE WHEN d.photo_file_id = COALESCE(s.shown_photo_file_id, s.shop_photo_file_id) "
                        + "OR EXISTS (SELECT 1 FROM shop_photos p WHERE p.shop_id = s.id AND p.file_id = d.photo_file_id "
                        + "AND p.kind = 'INSIDE' AND p.shown) OR (c.design = 0 AND c.photo_file_id = d.photo_file_id) "
                        + "THEN d.photo_file_id END AS photo, "
                        + "CASE WHEN c.show_phone AND EXISTS (SELECT 1 FROM salon_cards n WHERE n.shop_id = c.shop_id "
                        + "AND n.kind = c.kind AND n.is_current AND n.show_phone AND n.owner_id = c.owner_id) "
                        + "THEN c.owner_id END AS phone_of "
                        + "FROM salon_card_sends d JOIN salon_cards c ON c.id = d.card_id JOIN shops s ON s.id = d.shop_id "
                        + "WHERE d.user_id = ? AND d.sent_at > ? AND d.id = ANY (?)",
                ps -> {
                    ps.setObject(1, userId);
                    ps.setObject(2, AppointmentStore.at(oldest));
                    ps.setArray(3, ps.getConnection().createArrayOf("uuid", ids.toArray()));
                },
                (rs, i) -> {
                    String line = rs.getString("line");
                    return new View(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                            rs.getString("name"), rs.getString("area"), rs.getString("city"),
                            CardKind.valueOf(rs.getString("kind")), rs.getBoolean("available"),
                            rs.getInt("design"), line == null ? null : CardLine.valueOf(line),
                            rs.getString("words"), strings(rs.getArray("services")), rs.getObject("photo", UUID.class),
                            rs.getBoolean("ai"),
                            SalonOwnCardStore.link(rs.getString("link"), rs.getString("link_site"),
                                    rs.getString("link_page")),
                            rs.getObject("phone_of", UUID.class), rs.getObject("reported_at") != null);
                });
    }

    private static List<String> strings(Array array) throws SQLException {
        return List.of((String[]) array.getArray());
    }

    // ---------- what they did with it ----------

    /**
     * Marks these of the person's cards, each step once: a row that has it already isn't written again, so sending it twice, or from
     * two phones, changes nothing.
     */
    public void did(UUID userId, Collection<UUID> ids, CardDid did, Instant now) {
        String sql = switch (did) {
            case SHOWN -> "UPDATE salon_card_sends SET shown_at = ? WHERE user_id = ? AND id = ANY (?) AND shown_at IS NULL";
            case OPENED -> "UPDATE salon_card_sends SET opened_at = ?, shown_at = COALESCE(shown_at, ?) "
                    + "WHERE user_id = ? AND id = ANY (?) AND opened_at IS NULL";
            case LINK -> "UPDATE salon_card_sends SET link_at = ?, opened_at = COALESCE(opened_at, ?), "
                    + "shown_at = COALESCE(shown_at, ?) WHERE user_id = ? AND id = ANY (?) AND link_at IS NULL";
            case CALL -> "UPDATE salon_card_sends SET called_at = ?, opened_at = COALESCE(opened_at, ?), "
                    + "shown_at = COALESCE(shown_at, ?) WHERE user_id = ? AND id = ANY (?) AND called_at IS NULL";
        };
        int times = did == CardDid.SHOWN ? 1 : did == CardDid.OPENED ? 2 : 3;
        jdbc.update(sql, ps -> {
            for (int i = 1; i <= times; i++) {
                ps.setObject(i, AppointmentStore.at(now));
            }
            ps.setObject(times + 1, userId);
            ps.setArray(times + 2, ps.getConnection().createArrayOf("uuid", ids.toArray()));
        });
    }

    /** How many cards this person told us about since then. */
    public int reportsSince(UUID userId, Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_card_sends WHERE user_id = ? AND reported_at > ?",
                Integer.class, userId, AppointmentStore.at(since));
        return n == null ? 0 : n;
    }

    public void report(UUID userId, UUID id, String reason, Instant now) {
        jdbc.update("UPDATE salon_card_sends SET reported_at = ?, report_reason = ? WHERE user_id = ? AND id = ? "
                + "AND reported_at IS NULL", AppointmentStore.at(now), reason, userId, id);
    }

    /** Whether this person told us about this ad. */
    public boolean reportedAd(UUID userId, UUID cardId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_card_sends WHERE user_id = ? "
                + "AND card_id = ? AND reported_at IS NOT NULL)", Boolean.class, userId, cardId));
    }

    /** Whether they said it isn't right to show: then it is gone for them. */
    public boolean saidNotRight(UUID userId, UUID cardId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_card_sends WHERE user_id = ? "
                + "AND card_id = ? AND report_reason = 'NOT_RIGHT')", Boolean.class, userId, cardId));
    }

    /** They told us about an ad: nothing was sent, so the row says only that. */
    public void reportAd(UUID id, UUID userId, UUID cardId, UUID shopId, String reason, Instant now) {
        jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at, reported_at, report_reason) "
                + "VALUES (?, ?, ?, ?, 'NEW_PEOPLE', ?, ?, ?)", id, cardId, userId, shopId, AppointmentStore.at(now),
                AppointmentStore.at(now), reason);
    }

    /**
     * Reports that a card isn't right to show, which our team wasn't emailed about: taken by this server. @return how many
     */
    public int takeUntold(Instant now) {
        return jdbc.update("UPDATE salon_card_sends SET report_told_at = ? WHERE reported_at IS NOT NULL "
                + "AND report_reason = 'NOT_RIGHT' AND report_told_at IS NULL", AppointmentStore.at(now));
    }

    /** The email reached nobody: told again in the next round. */
    public void untold(Instant taken) {
        jdbc.update("UPDATE salon_card_sends SET report_told_at = NULL WHERE reported_at IS NOT NULL AND report_told_at = ?",
                AppointmentStore.at(taken));
    }

    // ---------- totals ----------

    /** People, each once however many messages they got. Exact: only for rounding (PrivateTotal). */
    public record Totals(int shown, int opened, int link, int called, int booked) {
        public static final Totals NONE = new Totals(0, 0, 0, 0, 0);
    }

    /**
     * What came of this owner's cards that were seen since then (ix_salon_card_sends_shown). "Booked": a booking they made
     * at the salon after they saw it, within {@link #THEN_BOOKED}, and that wasn't cancelled. Without the salon's own people:
     * they know what they did themselves, so "5 or more" would tell them of the fifth.
     */
    public Map<CardKind, Totals> totals(UUID shopId, UUID ownerId, Instant since) {
        Map<CardKind, Totals> out = new EnumMap<>(CardKind.class);
        jdbc.query("SELECT kind, count(DISTINCT user_id) AS shown, count(DISTINCT user_id) FILTER (WHERE opened_at IS NOT "
                        + "NULL) AS opened, count(DISTINCT user_id) FILTER (WHERE link_at IS NOT NULL) AS link, "
                        + "count(DISTINCT user_id) FILTER (WHERE called_at IS NOT NULL) AS called, "
                        + "count(DISTINCT user_id) FILTER (WHERE booked) AS booked FROM (SELECT d.*, EXISTS (SELECT 1 "
                        + "FROM appointments a WHERE a.customer_id = d.user_id AND a.shop_id = d.shop_id "
                        + "AND a.kind = 'BOOKING' AND a.created_at >= d.shown_at AND a.created_at < d.shown_at "
                        + "+ make_interval(days => ?) AND a.status NOT IN ('CANCELLED_BY_CUSTOMER', "
                        + "'CANCELLED_BY_SALON')) AS booked FROM salon_card_sends d JOIN salon_cards c ON c.id = d.card_id "
                        + "AND c.owner_id = ? WHERE d.shop_id = ? AND d.shown_at >= ? AND NOT EXISTS (SELECT 1 FROM "
                        + "shop_members m WHERE m.shop_id = d.shop_id AND m.user_id = d.user_id)) x GROUP BY kind",
                rs -> {
                    out.put(CardKind.valueOf(rs.getString("kind")), new Totals(rs.getInt("shown"), rs.getInt("opened"),
                            rs.getInt("link"), rs.getInt("called"), rs.getInt("booked")));
                }, (int) THEN_BOOKED.toDays(), ownerId, shopId, AppointmentStore.at(since));
        return out;
    }

    /** Whose lists show one of these versions. */
    public List<UUID> peopleWith(Collection<UUID> cardIds) {
        return jdbc.query("SELECT DISTINCT user_id FROM salon_card_sends WHERE card_id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", cardIds.toArray())),
                (rs, i) -> rs.getObject(1, UUID.class));
    }

    // ---------- clean-up ----------

    /** A deleted account: every card it got, and what it did with them. */
    public void forget(UUID userId) {
        jdbc.update("DELETE FROM salon_card_sends WHERE user_id = ?", userId);
    }

    /** Up to {@code max} rows sent before then (ix_salon_card_sends_sent). */
    public int purge(Instant before, int max) {
        return jdbc.update("DELETE FROM salon_card_sends WHERE id IN (SELECT id FROM salon_card_sends WHERE sent_at < ? "
                + "LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before), max);
    }
}
