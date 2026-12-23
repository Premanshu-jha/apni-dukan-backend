package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.CardOffReason;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.domain.SocialLink;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The salon_cards table (V290): the versions of a salon's own cards. A version's content never changes. Only versions its
 * present owner chose are read for him or sent: an older server that hands a salon over (after a rollback) leaves the old
 * owner's behind.
 */
@Repository
public class SalonOwnCardStore {

    static final String BY_ITS_OWNER = "EXISTS (SELECT 1 FROM shop_members m WHERE m.shop_id = c.shop_id "
            + "AND m.user_id = c.owner_id AND m.role = 'OWNER')";

    private static final String COLUMNS = "SELECT c.id, c.shop_id, c.kind, c.owner_id, c.design, c.line, c.words, "
            + "c.photo_file_id, c.made_with_ai, c.show_phone, c.link, c.link_site, c.link_page, c.services, c.check_state, c.is_current, c.on_since, "
            + "c.created_at, c.taken_off_at, c.taken_off_reason, c.hidden_at FROM salon_cards c ";

    /** The salon's ({@code s}) front photo as customers see it, as ShopDirectory gives it. */
    private static final String FRONT = "COALESCE(s.shown_photo_file_id, s.shop_photo_file_id)";

    private final JdbcTemplate jdbc;

    public SalonOwnCardStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- the owner's cards ----------

    /** The salon's cards now, one a kind at most. */
    public List<SalonCard> current(UUID shopId) {
        return jdbc.query(COLUMNS + "WHERE c.shop_id = ? AND c.is_current AND " + BY_ITS_OWNER, (rs, i) -> read(rs),
                shopId);
    }

    public Optional<SalonCard> current(UUID shopId, CardKind kind) {
        return jdbc.query(COLUMNS + "WHERE c.shop_id = ? AND c.kind = ? AND c.is_current AND " + BY_ITS_OWNER,
                (rs, i) -> read(rs), shopId, kind.name()).stream().findFirst();
    }

    /** What our team took off this salon while it was this owner's. */
    public List<SalonCard> takenOff(UUID shopId, UUID ownerId) {
        return jdbc.query(COLUMNS + "WHERE c.shop_id = ? AND c.owner_id = ? AND c.taken_off_at IS NOT NULL "
                + "AND c.ended_at IS NULL", (rs, i) -> read(rs), shopId, ownerId);
    }

    /** This version is the salon's card of its kind now. The caller holds the salon's row (one save at a time). */
    public void replace(SalonCard c) {
        retireCurrent(c.shopId(), c.kind(), c.createdAt());
        insert(c, false, false);
    }

    private void insert(SalonCard c, boolean next, boolean nextOn) {
        CardContent x = c.content();
        jdbc.update("INSERT INTO salon_cards (id, shop_id, kind, owner_id, design, line, words, photo_file_id, "
                        + "made_with_ai, show_phone, link, link_site, link_page, check_state, is_current, is_on, on_since, created_at, ai_found, "
                        + "is_next, next_on, services) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, string_to_array(?, ',')::uuid[])",
                c.id(), c.shopId(), c.kind().name(), c.ownerId(), x.design(), name(x.line()), x.words(),
                x.photoFileId(), x.madeWithAi(), x.showPhone(), x.link() == null ? null : x.link().url(),
                x.link() == null ? null : x.link().site().name(), x.link() == null ? null : x.link().page().name(),
                c.check().name(), c.current(), c.on(), at(c.onSince()), at(c.createdAt()), next, nextOn,
                x.services().stream().map(UUID::toString).collect(Collectors.joining(",")));
    }

    // ---------- the next card: not checked yet, or refused ----------

    /**
     * What he chose last, beside the card he has now.
     * @param goesOn it goes with the messages as soon as it is checked
     */
    public record Next(SalonCard card, boolean goesOn) {
    }

    /** One a kind at most. */
    public List<Next> next(UUID shopId) {
        return jdbc.query("SELECT c.* FROM salon_cards c WHERE c.shop_id = ? AND c.is_next AND " + BY_ITS_OWNER,
                (rs, i) -> new Next(read(rs), rs.getBoolean("next_on")), shopId);
    }

    public Optional<Next> next(UUID shopId, CardKind kind) {
        return next(shopId).stream().filter(n -> n.card().kind() == kind).findFirst();
    }

    /** The caller holds the salon's row and dropped the one before ({@link #dropNext}). */
    public void addNext(SalonCard c, boolean goesOn) {
        insert(c, true, goesOn);
    }

    /** It isn't his next card any more; returns its id. */
    public Optional<UUID> dropNext(UUID shopId, CardKind kind, Instant now) {
        return jdbc.queryForList("UPDATE salon_cards SET is_next = false, next_on = false, replaced_at = ? WHERE shop_id = ? "
                + "AND kind = ? AND is_next RETURNING id", UUID.class, at(now), shopId, kind.name()).stream().findFirst();
    }

    public void nextGoesOn(UUID cardId, boolean on) {
        jdbc.update("UPDATE salon_cards SET next_on = ? WHERE id = ? AND is_next AND next_on <> ?", on, cardId, on);
    }

    /** It is the salon's card now, in place of the one before. False: it isn't the next one any more. */
    public boolean nextPassed(Next n, Instant since, boolean madeWithAi, Instant now) {
        retireCurrent(n.card().shopId(), n.card().kind(), now);
        return jdbc.update("UPDATE salon_cards SET is_next = false, next_on = false, check_state = 'OK', is_current = true, "
                        + "is_on = ?, on_since = ?, made_with_ai = made_with_ai OR ?, ai_found = ai_found OR ? WHERE id = ? "
                        + "AND is_next", since != null, at(since), madeWithAi, madeWithAi, n.card().id()) == 1;
    }

    /** REFUSED, or CHECKING again once our team looks at it. */
    public void nextIs(UUID cardId, SalonCard.Check check) {
        jdbc.update("UPDATE salon_cards SET check_state = ? WHERE id = ? AND is_next", check.name(), cardId);
    }

    /** Whether this owner's picture, or words, were found fine on a card of this salon. */
    public boolean fine(UUID shopId, UUID ownerId, UUID picture, String words) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_cards WHERE shop_id = ? "
                        + "AND owner_id = ? AND check_state = 'OK' AND ended_at IS NULL AND ((design = 0 "
                        + "AND photo_file_id = ?) OR words = ?))", Boolean.class, shopId, ownerId, picture, words));
    }

    /**
     * Whether only the AI passed this picture, while a card of this salon or owner is hidden: it may be the hidden one with a
     * pixel less, kept for that. Not the hidden picture itself, which stays hidden wherever he puts it, nor one that people
     * see on a card of his now.
     */
    public boolean spareWhileHidden(UUID shopId, UUID ownerId, UUID picture) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_cards WHERE hidden_at IS NOT NULL "
                        + "AND taken_off_at IS NULL AND ended_at IS NULL AND (shop_id = ? OR owner_id = ?)) AND NOT EXISTS (SELECT 1 "
                        + "FROM salon_cards WHERE shop_id = ? AND design = 0 AND photo_file_id = ? AND ended_at IS NULL "
                        + "AND taken_off_at IS NULL AND (hidden_at IS NOT NULL OR fine_at IS NOT NULL OR is_current AND is_on)) "
                        + "AND NOT EXISTS (SELECT 1 FROM salon_card_checks WHERE shop_id = ? AND picture = ? AND state = 'PASSED' "
                        + "AND decided_by = 'TEAM')", Boolean.class, shopId, ownerId, shopId, picture, shopId, picture));
    }

    /** Whether we found, ourselves, that this photo was made with AI. */
    public boolean foundMadeWithAi(UUID shopId, UUID photo) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_cards WHERE shop_id = ? "
                + "AND photo_file_id = ? AND ai_found)", Boolean.class, shopId, photo));
    }

    /**
     * Whether the photo of a card that was sent ({@code d}) is known to be made with AI: he said so on a card he has now,
     * whichever, or we found it, on any card he ever had.
     */
    static final String KNOWN_AI = "EXISTS (SELECT 1 FROM salon_cards a WHERE a.shop_id = d.shop_id AND a.photo_file_id = "
            + "d.photo_file_id AND a.made_with_ai AND (a.is_current OR a.ai_found))";

    /** All of a salon's photos known so (as {@link #KNOWN_AI}): wherever one shows, it says so. */
    public Set<UUID> madeWithAi(UUID shopId) {
        return new HashSet<>(jdbc.queryForList("SELECT DISTINCT a.photo_file_id FROM salon_cards a WHERE a.shop_id = ? "
                + "AND a.photo_file_id IS NOT NULL AND a.made_with_ai AND (a.is_current OR a.ai_found)", UUID.class, shopId));
    }

    /** Our team says so: on every card of the salon with this photo. Returns those cards. */
    public List<UUID> markMadeWithAi(UUID shopId, UUID photo) {
        return jdbc.queryForList("UPDATE salon_cards SET made_with_ai = true, ai_found = true WHERE shop_id = ? "
                + "AND photo_file_id = ? AND ended_at IS NULL RETURNING id", UUID.class, shopId, photo);
    }

    // ---------- own pictures ----------

    /** Up to {@code most} own pictures from before then that are on no card. */
    public List<UUID> unusedPictures(Instant before, int most) {
        return jdbc.queryForList("SELECT f.id FROM files f WHERE f.purpose = 'CARD_PHOTO' AND f.created_at < ? AND " + UNUSED
                + " ORDER BY f.created_at LIMIT ?", UUID.class, at(before), most);
    }

    /**
     * Holds the picture's file, then looks again (a statement of its own sees a card saved while we waited): true when it is
     * still on no card. A save holds the file too (FileRefs.tryKeep), so it either came first or finds the file gone.
     */
    public boolean holdUnused(UUID picture) {
        jdbc.queryForList("SELECT 1 FROM files WHERE id = ? FOR UPDATE", Integer.class, picture);
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM files f WHERE f.id = ? AND " + UNUSED
                + ")", Boolean.class, picture));
    }

    private static final String UNUSED = "NOT f.locked AND NOT EXISTS (SELECT 1 FROM salon_cards c WHERE c.design = 0 "
            + "AND c.photo_file_id = f.id)";

    /** Not of a closed salon: those go with the rest of its files, into its locked copy. */
    public List<UUID> picturesOf(UUID shopId, UUID ownerId) {
        return jdbc.queryForList("SELECT f.id FROM files f JOIN shops s ON s.id = f.shop_id WHERE f.shop_id = ? "
                + "AND f.uploaded_by = ? AND f.purpose = 'CARD_PHOTO' AND s.status <> 'CLOSED'",
                UUID.class, shopId, ownerId);
    }

    public boolean isPicture(UUID fileId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM files WHERE id = ? "
                + "AND purpose = 'CARD_PHOTO')", Boolean.class, fileId));
    }

    /** Whether it is this owner's own picture for this salon. */
    public boolean isPictureOf(UUID fileId, UUID shopId, UUID ownerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM files WHERE id = ? AND shop_id = ? "
                + "AND uploaded_by = ? AND purpose = 'CARD_PHOTO')", Boolean.class, fileId, shopId, ownerId));
    }

    /** The salon has no card of this kind any more; those already sent stay as they are. */
    public void retireCurrent(UUID shopId, CardKind kind, Instant now) {
        jdbc.update("UPDATE salon_cards SET is_current = false, is_on = false, on_since = NULL, replaced_at = ? "
                + "WHERE shop_id = ? AND kind = ? AND is_current", at(now), shopId, kind.name());
    }

    /** @param since null: it goes with no message from now */
    public void turn(UUID cardId, Instant since) {
        jdbc.update("UPDATE salon_cards SET is_on = ?, on_since = ? WHERE id = ? AND is_current", since != null, at(since),
                cardId);
    }

    /**
     * "Show my number", on the card he has now and on the one that waits, so it doesn't come back with that one. The number is
     * the card's switch, like on and off, not a part of what was sent.
     */
    public void showPhone(UUID shopId, CardKind kind, boolean show) {
        jdbc.update("UPDATE salon_cards SET show_phone = ? WHERE shop_id = ? AND kind = ? AND (is_current OR is_next) "
                + "AND show_phone <> ?", show, shopId, kind.name(), show);
    }

    // ---------- facts of the salon a card needs ----------

    /** The names of its first services, in its own order. */
    public List<String> firstServices(UUID shopId, int most) {
        return jdbc.queryForList("SELECT name FROM salon_services WHERE shop_id = ? AND active "
                + "ORDER BY sort_order, name LIMIT ?", String.class, shopId, most);
    }

    /** Whether it does bridal work: by the service's picture, or its name for one saved without a picture. */
    public boolean bridal(UUID shopId) {
        return exists("SELECT EXISTS (SELECT 1 FROM salon_services WHERE shop_id = ? AND active AND (icon = 'BRIDAL' "
                + "OR lower(name) ~ 'brid(e|al)|ब्राइड|दुल्हन|वधू|नवरी|బ్రైడ|పెళ్లి|பிரைட|மணப்பெண்|ಬ್ರೈಡ|ವಧು'))", shopId);
    }

    /** Whether any service brings its customers a come-back reminder. */
    public boolean reminds(UUID shopId) {
        return exists("SELECT EXISTS (SELECT 1 FROM salon_services WHERE shop_id = ? AND active "
                + "AND return_after_days > 0)", shopId);
    }

    /** The photo that goes out for the chosen one: itself while customers may see it, else the front one, else null. */
    public UUID photoNow(UUID shopId, UUID chosen) {
        if (chosen == null) {
            return null;
        }
        return jdbc.query("SELECT CASE WHEN EXISTS (SELECT 1 FROM shop_photos p WHERE p.shop_id = s.id AND p.file_id = ? "
                        + "AND p.kind = 'INSIDE' AND p.shown) THEN ?::uuid ELSE " + FRONT + " END FROM shops s WHERE s.id = ?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, chosen, chosen, shopId);
    }

    /**
     * An ad that may be shown at this moment.
     * @param photoFileId as {@link #photoNow}
     * @param madeWithAi  that photo must say so
     */
    public record Ad(SalonCard card, UUID photoFileId, boolean madeWithAi) {
    }

    /**
     * The ads of these salons that are on: checked, not taken off or hidden, of a live salon and its present owner. Whether the plan has
     * it, and whether the salon can be booked, aren't asked here. One statement, by uq_salon_cards_current.
     */
    public Map<UUID, Ad> ads(java.util.Collection<UUID> shopIds) {
        Map<UUID, Ad> out = new java.util.HashMap<>();
        if (shopIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT c.*, p.photo_now, p.photo_now IS NOT NULL AND EXISTS (SELECT 1 FROM salon_cards a "
                + "WHERE a.shop_id = c.shop_id AND a.photo_file_id = p.photo_now AND a.made_with_ai AND (a.is_current "
                + "OR a.ai_found)) AS photo_ai FROM salon_cards c JOIN shops s ON s.id = c.shop_id CROSS JOIN LATERAL (SELECT "
                + "CASE WHEN c.photo_file_id IS NULL OR c.design = 0 OR EXISTS (SELECT 1 FROM shop_photos i WHERE i.shop_id = s.id "
                + "AND i.file_id = c.photo_file_id AND i.kind = 'INSIDE') THEN c.photo_file_id ELSE " + FRONT
                + " END AS photo_now) p WHERE c.shop_id = ANY (?) AND c.kind = 'NEW_PEOPLE' AND (c.is_current AND c.is_on "
                + "AND c.check_state = 'OK' OR c.is_next) AND c.taken_off_at IS NULL AND c.hidden_at IS NULL AND s.status = 'APPROVED' AND "
                + BY_ITS_OWNER,
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", shopIds.toArray())), rs -> {
                    out.put(rs.getObject("shop_id", UUID.class), new Ad(read(rs), rs.getObject("photo_now", UUID.class),
                            rs.getBoolean("photo_ai")));
                });
        return out;
    }

    private boolean exists(String sql, UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, shopId));
    }

    // ---------- the salon ends ----------

    /** This owner left the salon: his cards are seen by nobody any more. Not while it is closing: {@link #retire}. */
    public void forgetOwner(UUID shopId, UUID userId, Instant now) {
        jdbc.update("UPDATE salon_card_checks k SET " + NOT_CHECKED + " FROM shops s WHERE k.shop_id = ? AND k.owner_id = ? "
                + "AND " + OPEN + " AND s.id = k.shop_id AND s.status <> 'CLOSED'", shopId, userId);
        jdbc.update("UPDATE salon_cards c SET " + ENDED + " FROM shops s WHERE c.shop_id = ? AND c.owner_id = ? "
                + "AND c.ended_at IS NULL AND s.id = c.shop_id AND s.status <> 'CLOSED'", at(now), shopId, userId);
    }

    private static final String ENDED = "ended_at = ?, is_current = false, is_next = false, next_on = false, is_on = false, on_since = NULL, words = NULL, "
            + "link = NULL, link_site = NULL, link_page = NULL, show_phone = false, made_with_ai = false, "
            + "photo_file_id = NULL, services = '{}'";
    private static final String NOT_CHECKED = CardCheckStore.CLOSED;
    private static final String OPEN = "k.state IN ('WAITING', 'PERSON')";

    /** A closed salon: the cards it had, for its locked copy; no card of it is seen any more. */
    public List<Map<String, Object>> retire(UUID shopId, Instant now) {
        List<Map<String, Object>> kept = jdbc.query(COLUMNS + "WHERE c.shop_id = ? AND c.is_current", (rs, i) -> {
            SalonCard c = read(rs);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kind", c.kind().name());
            out.put("design", c.content().design());
            out.put("words", c.content().words());
            out.put("link", c.content().link() == null ? null : c.content().link().url());
            return out;
        }, shopId);
        jdbc.update("UPDATE salon_card_checks k SET " + NOT_CHECKED + " WHERE k.shop_id = ? AND " + OPEN, shopId);
        jdbc.update("UPDATE salon_cards SET " + ENDED + " WHERE shop_id = ? AND ended_at IS NULL", at(now), shopId);
        return kept;
    }

    // ---------- our team ----------

    public Optional<SalonCard> find(UUID cardId) {
        return jdbc.query(COLUMNS + "WHERE c.id = ? AND c.ended_at IS NULL", (rs, i) -> read(rs), cardId).stream()
                .findFirst();
    }

    /**
     * Off: this version, and every other of its salon and owner with the same picture, words or link (by the reason).
     * Returns those that were still seen, as they were.
     */
    public List<SalonCard> takeOff(SalonCard c, CardOffReason reason, UUID by, Instant now) {
        List<SalonCard> off = jdbc.query(COLUMNS + "WHERE c.shop_id = ? AND c.owner_id = ? AND c.taken_off_at IS NULL "
                        + "AND c.ended_at IS NULL AND NOT c.is_next AND (c.id = ? OR (? = 'PICTURE' AND c.photo_file_id = ?) "
                        + "OR (? = 'WORDS' AND c.words = ?) OR (? = 'LINK' AND c.link = ?)) ORDER BY c.id FOR UPDATE",
                (rs, i) -> read(rs), c.shopId(), c.ownerId(), c.id(), reason.name(), c.content().photoFileId(),
                reason.name(), c.content().words(), reason.name(),
                c.content().link() == null ? null : c.content().link().url());
        jdbc.update("UPDATE salon_cards SET taken_off_at = ?, taken_off_by = ?, taken_off_reason = ?, is_on = false, "
                + "on_since = NULL WHERE id = ANY (?)", ps -> {
                    ps.setObject(1, at(now));
                    ps.setObject(2, by);
                    ps.setString(3, reason.name());
                    ps.setArray(4, ps.getConnection().createArrayOf("uuid", off.stream().map(SalonCard::id).toArray()));
                });
        return off;
    }

    private static final String SAME = "((c.design = 0 AND c.photo_file_id = ?) OR c.words = ?)";

    /**
     * A verdict on a picture, or on words, ends every version of the salon with the same, but for the next cards: taken off by
     * nobody of our team. Returns those that were still seen, as they were.
     */
    public List<SalonCard> endWith(UUID shopId, UUID ownerId, UUID picture, String words, CardOffReason reason, Instant now) {
        List<SalonCard> off = jdbc.query(COLUMNS + "WHERE c.shop_id = ? AND c.owner_id = ? AND c.taken_off_at IS NULL "
                        + "AND c.ended_at IS NULL AND NOT c.is_next AND c.check_state = 'OK' AND " + SAME
                        + " ORDER BY c.id FOR UPDATE", (rs, i) -> read(rs), shopId, ownerId, picture, words);
        if (!off.isEmpty()) {
            jdbc.update("UPDATE salon_cards SET taken_off_at = ?, taken_off_reason = ?, is_on = false, on_since = NULL "
                    + "WHERE id = ANY (?)", ps -> {
                        ps.setObject(1, at(now));
                        ps.setString(2, reason.name());
                        ps.setArray(3, ps.getConnection().createArrayOf("uuid", off.stream().map(SalonCard::id).toArray()));
                    });
        }
        return off;
    }

    /** Our team says yes to it after all: what {@link #endWith} ended for it is seen again where it was sent. */
    public void undoEnd(UUID shopId, UUID picture, String words) {
        jdbc.update("UPDATE salon_cards c SET taken_off_at = NULL, taken_off_reason = NULL WHERE c.shop_id = ? "
                + "AND c.taken_off_at IS NOT NULL AND c.taken_off_by IS NULL AND c.ended_at IS NULL AND ((c.design = 0 "
                + "AND c.photo_file_id = ? AND c.taken_off_reason = 'PICTURE') OR (c.words = ? AND c.taken_off_reason = 'WORDS'))", shopId,
                picture, words);
    }

    /** Undoes the take-off this version went with, all of it. The card stays stopped: turning it on is the owner's. */
    public List<UUID> putBack(SalonCard c) {
        return jdbc.queryForList("UPDATE salon_cards SET taken_off_at = NULL, taken_off_by = NULL, "
                        + "taken_off_reason = NULL, hidden_at = NULL WHERE shop_id = ? AND taken_off_at = ? AND ended_at IS NULL RETURNING id",
                UUID.class, c.shopId(), at(c.takenOff().at()));
    }

    /**
     * A card as our team sees it.
     * @param reports how many people told us about it
     * @param fineAt  when our team last found nothing wrong with what was reported; null: never
     */
    public record Seen(SalonCard card, String salonName, long shopCode, int reports, Instant lastReport, Instant fineAt) {
        /** Since when our team should look at it. */
        public Instant since() {
            return lastReport != null ? lastReport : card.hiddenAt();
        }
    }

    private static final String SEEN = "SELECT c.*, s.name AS salon_name, s.shop_code, r.reports, r.last_report "
            + "FROM salon_cards c JOIN shops s ON s.id = c.shop_id ";

    /** One salon's: the ones now and those that went with a message, the newest first. */
    public List<Seen> ofSalon(UUID shopId, int most) {
        return jdbc.query(SEEN + "CROSS JOIN LATERAL (SELECT count(d.reported_at)::int AS reports, max(d.reported_at) "
                        + "AS last_report, count(*) AS sent FROM salon_card_sends d WHERE d.card_id = c.id) r "
                        + "WHERE c.shop_id = ? AND c.ended_at IS NULL AND (c.is_current OR c.taken_off_at IS NOT NULL "
                        + "OR r.sent > 0) ORDER BY c.is_current DESC, c.created_at DESC, c.id LIMIT ?",
                (rs, i) -> seen(rs), shopId, most);
    }

    /** Several cards, by id: without who told us about them. */
    public Map<UUID, Seen> seen(java.util.Collection<UUID> cardIds) {
        Map<UUID, Seen> out = new java.util.HashMap<>();
        jdbc.query("SELECT c.*, s.name AS salon_name, s.shop_code, 0 AS reports, NULL::timestamptz AS last_report "
                + "FROM salon_cards c JOIN shops s ON s.id = c.shop_id WHERE c.id = ANY (?) AND c.ended_at IS NULL",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", cardIds.toArray())), rs -> {
                    out.put(rs.getObject("id", UUID.class), seen(rs));
                });
        return out;
    }

    public Optional<UUID> ownerOf(UUID shopId) {
        return jdbc.queryForList("SELECT user_id FROM shop_members WHERE shop_id = ? AND role = 'OWNER'", UUID.class, shopId)
                .stream().findFirst();
    }

    public boolean isShop(UUID shopId) {
        return exists("SELECT EXISTS (SELECT 1 FROM shops WHERE id = ?)", shopId);
    }

    public Optional<Seen> seen(UUID cardId) {
        return jdbc.query(SEEN + "CROSS JOIN LATERAL (SELECT count(d.reported_at)::int AS reports, max(d.reported_at) "
                        + "AS last_report FROM salon_card_sends d WHERE d.card_id = c.id) r WHERE c.id = ? "
                        + "AND c.ended_at IS NULL", (rs, i) -> seen(rs), cardId).stream().findFirst();
    }

    /**
     * The cards our team must look at ({@code w}): those customers told us about ({@code r}) since they were last found fine,
     * and every hidden one, also when who told us has deleted their account since. Of the hidden ones without a report of
     * their own: not one that nobody has or gets, nor one that is seen with a card on this list (CardHideStore.SEEN_WITH).
     */
    private static final String TO_LOOK_AT = "FROM (SELECT card_id FROM salon_card_sends WHERE reported_at IS NOT NULL "
            + "UNION SELECT id FROM salon_cards WHERE hidden_at IS NOT NULL) w JOIN salon_cards c ON c.id = w.card_id "
            + "JOIN shops s ON s.id = c.shop_id CROSS JOIN LATERAL (SELECT count(d.reported_at)::int AS reports, "
            + "max(d.reported_at) AS last_report, COALESCE(bool_or(d.report_reason = 'NOT_RIGHT' "
            + "AND (c.fine_to IS NULL OR d.reported_at > c.fine_to)), false) AS not_right "
            + "FROM salon_card_sends d WHERE d.card_id = c.id AND d.reported_at IS NOT NULL) r WHERE c.taken_off_at IS NULL AND c.ended_at IS NULL "
            + "AND (r.last_report IS NOT NULL AND (c.fine_to IS NULL OR r.last_report > c.fine_to) "
            + "OR c.hidden_at IS NOT NULL AND (c.is_current OR EXISTS (SELECT 1 FROM salon_card_sends m "
            + "WHERE m.card_id = c.id)) AND NOT EXISTS (SELECT 1 FROM salon_cards o "
            + "JOIN salon_card_sends t ON t.card_id = o.id AND t.reported_at IS NOT NULL "
            + "AND (o.fine_to IS NULL OR t.reported_at > o.fine_to) "
            + "WHERE o.shop_id = c.shop_id AND o.taken_off_at IS NULL AND o.ended_at IS NULL AND " + CardHideStore.SEEN_WITH
            + "))";

    private static final String FIRST_TO_LOOK_AT = " ORDER BY NOT r.not_right, c.hidden_at IS NULL, "
            + "COALESCE(r.last_report, c.hidden_at) DESC, c.id ";

    /** Those somebody says aren't right to show first, hidden or not; then the other hidden ones; then the latest report. */
    public List<Seen> reported(int from, int most) {
        return jdbc.query("SELECT c.*, s.name AS salon_name, s.shop_code, r.reports, r.last_report " + TO_LOOK_AT
                + FIRST_TO_LOOK_AT + "LIMIT ? OFFSET ?", (rs, i) -> seen(rs), most, from);
    }

    /** How many there are in all. */
    public int reported() {
        Integer n = jdbc.queryForObject("SELECT count(*)::int " + TO_LOOK_AT, Integer.class);
        return n == null ? 0 : n;
    }

    /**
     * What our team took off since then and can put back, the latest first (ix_salon_cards_taken_off). One a take-off,
     * however many versions went with it: the salon's card now, if it is among them, else the newest. Not one whose picture
     * is locked.
     */
    public List<Seen> takenOffByUs(Instant since, int most) {
        return jdbc.query("SELECT * FROM (SELECT DISTINCT ON (c.taken_off_at, c.shop_id) c.*, s.name AS salon_name, s.shop_code, "
                        + "r.reports, r.last_report FROM salon_cards c JOIN shops s ON s.id = c.shop_id CROSS JOIN LATERAL "
                        + "(SELECT count(d.reported_at)::int AS reports, max(d.reported_at) AS last_report "
                        + "FROM salon_card_sends d WHERE d.card_id = c.id) r WHERE c.taken_off_by IS NOT NULL "
                        + "AND c.taken_off_at >= ? AND c.ended_at IS NULL AND NOT EXISTS (SELECT 1 FROM files f "
                        + "WHERE f.id = c.photo_file_id AND f.locked) ORDER BY c.taken_off_at DESC, c.shop_id, "
                        + "c.is_current DESC, c.created_at DESC, c.id) x ORDER BY x.taken_off_at DESC, x.id LIMIT ?",
                (rs, i) -> seen(rs), at(since), most);
    }

    /** Whether nobody may see its picture. */
    public boolean lockedPicture(UUID fileId) {
        return exists("SELECT EXISTS (SELECT 1 FROM files WHERE id = ? AND locked)", fileId);
    }

    private static Seen seen(ResultSet rs) throws SQLException {
        return new Seen(read(rs), rs.getString("salon_name"), rs.getLong("shop_code"), rs.getInt("reports"),
                instant(rs, "last_report"), instant(rs, "fine_at"));
    }

    // ---------- clean-up ----------

    /**
     * Versions nobody can see any more: not the card now, and no message left that went with them. One never checked, or of
     * an ended salon, goes once {@code dropped}; one that was fine, or refused, 30 days after it was replaced or refused
     * ({@code unused}): until then he may choose it again without another check, and the same can't be tried again. One our
     * team took off stays {@code offBefore}'s time.
     */
    public int purge(Instant dropped, Instant unused, Instant offBefore, int max) {
        return jdbc.update("DELETE FROM salon_cards WHERE id IN (SELECT c.id FROM salon_cards c WHERE NOT c.is_current "
                + "AND NOT c.is_next AND c.created_at < ? AND CASE WHEN c.ended_at IS NOT NULL OR c.check_state = 'CHECKING' "
                + "THEN COALESCE(c.replaced_at, c.created_at) < ? WHEN c.check_state = 'REFUSED' THEN NOT EXISTS (SELECT 1 "
                + "FROM salon_card_checks k WHERE k.card_id = c.id AND k.decided_at >= ?) "
                + "ELSE COALESCE(c.replaced_at, c.created_at) < ? END "
                + "AND (c.taken_off_at IS NULL OR c.ended_at IS NOT NULL OR c.taken_off_at < ?) "
                + "AND NOT EXISTS (SELECT 1 FROM salon_card_sends d WHERE d.card_id = c.id) LIMIT ? "
                + "FOR UPDATE SKIP LOCKED)", at(dropped), at(dropped), at(unused), at(unused), at(offBefore), max);
    }

    /** A refusal he left there, decided before then, is no longer shown to him. */
    public int forgetRefused(Instant before, Instant now) {
        return jdbc.update("UPDATE salon_cards c SET is_next = false, next_on = false, replaced_at = ? FROM salon_card_checks k "
                + "WHERE k.card_id = c.id AND c.is_next AND c.check_state = 'REFUSED' AND k.decided_at < ?", at(now), at(before));
    }

    // ---------- the plan, for the public copies of own pictures ----------

    /** The salons whose card for the next visit is an own picture now, and whether it is marked as in the plan. */
    public Map<UUID, Boolean> ownOnCard() {
        Map<UUID, Boolean> out = new java.util.HashMap<>();
        jdbc.query("SELECT shop_id, in_plan FROM salon_cards WHERE is_current AND kind = 'NEXT_VISIT' AND design = 0",
                rs -> {
                    out.put(rs.getObject("shop_id", UUID.class), rs.getBoolean("in_plan"));
                });
        return out;
    }

    public void inPlan(UUID shopId, boolean in) {
        jdbc.update("UPDATE salon_cards SET in_plan = ? WHERE shop_id = ? AND is_current AND kind = 'NEXT_VISIT' AND design = 0 "
                + "AND in_plan <> ?", in, shopId, in);
    }

    private static SalonCard read(ResultSet rs) throws SQLException {
        String line = rs.getString("line");
        String link = rs.getString("link");
        Instant off = instant(rs, "taken_off_at");
        return new SalonCard(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                CardKind.valueOf(rs.getString("kind")), rs.getObject("owner_id", UUID.class),
                new CardContent(rs.getInt("design"), line == null ? null : CardLine.valueOf(line),
                        rs.getString("words"), rs.getObject("photo_file_id", UUID.class), rs.getBoolean("made_with_ai"),
                        rs.getBoolean("show_phone"),
                        link(link, rs.getString("link_site"), rs.getString("link_page")),
                        List.of((UUID[]) rs.getArray("services").getArray())),
                SalonCard.Check.valueOf(rs.getString("check_state")), rs.getBoolean("is_current"),
                instant(rs, "on_since"), instant(rs, "created_at"),
                off == null ? null : new SalonCard.TakenOff(off, CardOffReason.valueOf(rs.getString("taken_off_reason"))),
                instant(rs, "hidden_at"));
    }

    static SocialLink link(String url, String site, String page) {
        return url == null ? null : new SocialLink(SocialLink.Site.valueOf(site), SocialLink.Page.valueOf(page), url);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static OffsetDateTime at(Instant t) {
        return t == null ? null : AppointmentStore.at(t);
    }
}
