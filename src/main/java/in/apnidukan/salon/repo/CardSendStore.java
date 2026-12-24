package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardDid;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.SocialLink;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    /** How often this person told us about cards since then, a day ago; one told again counts each time. */
    public int reportsSince(UUID userId, Instant since) {
        Integer n = jdbc.queryForObject("SELECT COALESCE(sum(told_times), 0)::int FROM salon_card_sends WHERE user_id = ? "
                + "AND told_at > ?", Integer.class, userId, AppointmentStore.at(since));
        return n == null ? 0 : n;
    }

    /**
     * What a person told us about a card.
     * @param id the row it is on
     * @param reason     what counts: "isn't right to show" stays so
     * @param lastReason what they chose the last time
     * @param at         the last time
     */
    public record Told(UUID id, String reason, String lastReason, Instant at) {
    }

    /** About this card in their messages. */
    public Optional<Told> told(UUID userId, UUID id) {
        return jdbc.query("SELECT id, report_reason, told_reason, told_at FROM salon_card_sends WHERE user_id = ? AND id = ? "
                + "AND reported_at IS NOT NULL", CardSendStore::told, userId, id).stream().findFirst();
    }

    /** About this ad. */
    public Optional<Told> toldAd(UUID userId, UUID cardId) {
        return jdbc.query("SELECT id, report_reason, told_reason, told_at FROM salon_card_sends WHERE user_id = ? AND card_id = ? "
                + "AND reported_at IS NOT NULL ORDER BY report_reason = 'NOT_RIGHT' DESC, told_at DESC LIMIT 1",
                CardSendStore::told, userId, cardId).stream().findFirst();
    }

    private static Told told(ResultSet rs, int i) throws SQLException {
        return new Told(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getObject(4, OffsetDateTime.class).toInstant());
    }

    /**
     * They told us about it, the first time or again; our team is emailed each time. "Isn't right to show" stays so, whatever
     * they say next, and its hour goes on from the first time until our team has looked: telling us again never makes it later.
     */
    public void report(UUID userId, UUID id, String reason, Instant now) {
        jdbc.update("UPDATE salon_card_sends SET reported_at = CASE WHEN report_reason = 'NOT_RIGHT' AND found_fine_at IS NULL "
                + "THEN reported_at ELSE ? END, report_reason = CASE WHEN report_reason = 'NOT_RIGHT' THEN report_reason ELSE ? "
                + "END, report_told_at = NULL, told_times = CASE WHEN told_at > ? THEN told_times + 1 ELSE 1 END, "
                + "told_reason = ?, told_at = ? WHERE user_id = ? AND id = ?", AppointmentStore.at(now), reason,
                AppointmentStore.at(now.minus(Duration.ofDays(1))), reason, AppointmentStore.at(now), userId, id);
    }

    /** Whether they said that a card of this salon isn't right to show, whichever, in a message or as an ad. */
    public boolean saidNotRight(UUID userId, UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_card_sends WHERE user_id = ? "
                + "AND shop_id = ? AND report_reason = 'NOT_RIGHT')", Boolean.class, userId, shopId));
    }

    /** They told us about an ad: nothing was sent, so the row says only that. */
    public void reportAd(UUID id, UUID userId, UUID cardId, UUID shopId, String reason, Instant now) {
        jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at, reported_at, report_reason, "
                + "told_reason, told_at, told_times) SELECT ?, ?, ?, ?, 'NEW_PEOPLE', n.at, n.at, ?, ?, n.at, 1 "
                + "FROM (SELECT ?::timestamptz AS at) n", id, cardId, userId, shopId, reason, reason, AppointmentStore.at(now));
    }

    /**
     * Reports our team wasn't emailed about: taken by this server.
     * @param notRight those that say a card isn't right to show
     */
    public record Untold(int notRight, int others) {
    }

    public Untold takeUntold(Instant now) {
        List<String> reasons = jdbc.queryForList("UPDATE salon_card_sends SET report_told_at = ? WHERE reported_at IS NOT NULL "
                + "AND report_told_at IS NULL RETURNING report_reason", String.class, AppointmentStore.at(now));
        int notRight = (int) reasons.stream().filter("NOT_RIGHT"::equals).count();
        return new Untold(notRight, reasons.size() - notRight);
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
     * What came of this owner's cards that were seen in that time (ix_salon_card_sends_shown). It ends at the last midnight:
     * "10 or more" on the evening Asha booked would tell him that she saw it. A booking cancelled since still counts. "Booked": a booking they made
     * at the salon after they saw it, within {@link #THEN_BOOKED}, and that wasn't cancelled. Without the salon's own people:
     * they know what they did themselves, so "5 or more" would tell them of the fifth.
     */
    public Map<CardKind, Totals> totals(UUID shopId, UUID ownerId, Instant since, Instant until) {
        Map<CardKind, Totals> out = new EnumMap<>(CardKind.class);
        jdbc.query("SELECT kind, count(DISTINCT user_id) AS shown, count(DISTINCT user_id) FILTER (WHERE opened_at < "
                        + "before) AS opened, count(DISTINCT user_id) FILTER (WHERE link_at < before) AS link, "
                        + "count(DISTINCT user_id) FILTER (WHERE called_at < before) AS called, "
                        + "count(DISTINCT user_id) FILTER (WHERE booked) AS booked FROM (SELECT d.*, n.before, EXISTS (SELECT 1 "
                        + "FROM appointments a WHERE a.customer_id = d.user_id AND a.shop_id = d.shop_id "
                        + "AND a.kind = 'BOOKING' AND a.created_at >= d.shown_at AND a.created_at < d.shown_at "
                        + "+ make_interval(days => ?) AND a.created_at < n.before AND (a.status NOT IN ("
                        + "'CANCELLED_BY_CUSTOMER', 'CANCELLED_BY_SALON') OR a.updated_at >= n.before)) AS booked "
                        + "FROM (SELECT ?::timestamptz AS before) n CROSS JOIN salon_card_sends d JOIN salon_cards c ON c.id = d.card_id "
                        + "AND c.owner_id = ? WHERE d.shop_id = ? AND d.shown_at >= ? AND d.shown_at < n.before AND NOT EXISTS (SELECT 1 FROM "
                        + "shop_members m WHERE m.shop_id = d.shop_id AND m.user_id = d.user_id)) x GROUP BY kind",
                rs -> {
                    out.put(CardKind.valueOf(rs.getString("kind")), new Totals(rs.getInt("shown"), rs.getInt("opened"),
                            rs.getInt("link"), rs.getInt("called"), rs.getInt("booked")));
                }, (int) THEN_BOOKED.toDays(), AppointmentStore.at(until), ownerId, shopId, AppointmentStore.at(since));
        return out;
    }

    /** Whose lists show one of these versions. */
    public List<UUID> peopleWith(Collection<UUID> cardIds) {
        return jdbc.query("SELECT DISTINCT user_id FROM salon_card_sends WHERE card_id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", cardIds.toArray())),
                (rs, i) -> rs.getObject(1, UUID.class));
    }

    /** How many people got or saw one of these versions of a salon's cards, without the salon's own. */
    public int viewers(UUID shopId, Collection<UUID> cardIds) {
        Integer n = jdbc.query("SELECT count(*)::int FROM (SELECT user_id FROM salon_card_sends WHERE card_id = ANY (?) "
                + "UNION SELECT user_id FROM salon_ad_seen WHERE shop_id = ? AND card_id = ANY (?)) p WHERE NOT EXISTS "
                + "(SELECT 1 FROM shop_members m WHERE m.shop_id = ? AND m.user_id = p.user_id)", ps -> {
                    Array ids = ps.getConnection().createArrayOf("uuid", cardIds.toArray());
                    ps.setArray(1, ids);
                    ps.setObject(2, shopId);
                    ps.setArray(3, ids);
                    ps.setObject(4, shopId);
                }, rs -> rs.next() ? rs.getInt(1) : 0);
        return n == null ? 0 : n;
    }

    // ---------- clean-up ----------

    /** A deleted account: every card it got, and what it did with them. */
    public void forget(UUID userId) {
        jdbc.update("DELETE FROM salon_card_sends WHERE user_id = ?", userId);
    }

    /** Up to {@code max} rows sent before then (ix_salon_card_sends_sent); a report stays as long from when it came. */
    public int purge(Instant before, int max) {
        return jdbc.update("DELETE FROM salon_card_sends WHERE id IN (SELECT id FROM salon_card_sends WHERE sent_at < ? "
                + "AND (told_at IS NULL OR told_at < ?) LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before),
                AppointmentStore.at(before), max);
    }
}
