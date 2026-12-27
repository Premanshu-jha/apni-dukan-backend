package in.apnidukan.salon.repo;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.salon.domain.CommonService;
import in.apnidukan.salon.domain.PriceGroupRule.Priced;
import in.apnidukan.salon.domain.PriceGroupRule.Range;
import in.apnidukan.salon.domain.PriceGroupState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Salons' price groups (V298): what they are worked out from, the state of each, what our team and the owners said. */
@Repository
public class PriceGroupStore {

    private static final Integer NOWHERE = -1;

    private final JdbcTemplate jdbc;

    public PriceGroupStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One at a time for each salon, until the transaction ends. Taken before the prices are read: of two services saved at once, the
     * second then sees the first's price. The last lock a change takes but for its counter's (V21).
     */
    public void lock(UUID shopId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?::text, 298))", rs -> { }, shopId.toString());
    }

    /** @param choseALevel the owner picked one while there were levels */
    public record Salon(UUID id, String name, SalonCategory kind, boolean live, boolean choseALevel, Integer cityId) {
    }

    public Optional<Salon> salon(UUID shopId) {
        return jdbc.query("SELECT s.id, s.name, s.category, s.status = 'APPROVED' AS live, s.level IS NOT NULL AS chose, "
                + "salon_city(s.pincode, s.location) AS city FROM shops s WHERE s.id = ? AND s.type = 'SALON'", (rs, i) -> {
            String kind = rs.getString("category");
            return new Salon(rs.getObject("id", UUID.class), rs.getString("name"),
                    kind == null ? null : SalonCategory.valueOf(kind), rs.getBoolean("live"), rs.getBoolean("chose"),
                    (Integer) rs.getObject("city"));
        }, shopId).stream().findFirst();
    }

    /** The salon's active services. */
    public List<Priced> prices(UUID shopId) {
        return jdbc.query("SELECT id, name, price_paise, price_is_from, duration_min FROM salon_services WHERE shop_id = ? AND active",
                (rs, i) -> new Priced(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getBoolean(4), rs.getInt(5)),
                shopId);
    }

    /** Whether it offers something for a wedding: customers find such a salon by searching, not by a price group. */
    public boolean bridal(UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_services WHERE shop_id = ? AND active "
                + "AND (icon = 'BRIDAL' OR lower(name) LIKE '%bridal%'))", Boolean.class, shopId));
    }

    /** Each common service's range in this city: its own, else everywhere's. A name this version doesn't know is left out. */
    public Map<CommonService, Range> ranges(Integer cityId) {
        Map<CommonService, Range> out = new EnumMap<>(CommonService.class);
        jdbc.query("SELECT service, mid_from_paise, higher_from_paise FROM price_group_ranges WHERE city_id IS NULL OR city_id = ? "
                + "ORDER BY city_id NULLS FIRST", rs -> {
            String name = rs.getString(1);
            Range range = new Range(rs.getLong(2), rs.getLong(3));
            Arrays.stream(CommonService.values()).filter(s -> s.name().equals(name)).forEach(s -> out.put(s, range));
        }, cityId == null ? NOWHERE : cityId);
        return out;
    }

    public Optional<PriceGroupState> state(UUID shopId) {
        return jdbc.query("SELECT price_group, follows_until, next_group, next_since, held, held_against, level_card, checked_at "
                + "FROM salon_price_groups WHERE shop_id = ?", (rs, i) -> new PriceGroupState(group(rs, "price_group"),
                instant(rs, "follows_until"), group(rs, "next_group"), instant(rs, "next_since"), rs.getBoolean("held"),
                group(rs, "held_against"), rs.getBoolean("level_card"), instant(rs, "checked_at")), shopId).stream().findFirst();
    }

    public void save(UUID shopId, PriceGroupState s) {
        jdbc.update("INSERT INTO salon_price_groups (shop_id, price_group, follows_until, moving, next_group, next_since, held, "
                        + "held_against, level_card, checked_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (shop_id) DO UPDATE "
                        + "SET price_group = EXCLUDED.price_group, follows_until = EXCLUDED.follows_until, "
                        + "moving = EXCLUDED.moving, next_group = EXCLUDED.next_group, next_since = EXCLUDED.next_since, "
                        + "held = EXCLUDED.held, held_against = EXCLUDED.held_against, level_card = EXCLUDED.level_card, "
                        + "checked_at = EXCLUDED.checked_at", shopId, number(s.group()), at(s.followsUntil()), s.moving(),
                number(s.next()), at(s.nextSince()), s.held(), number(s.heldAgainst()), s.levelCard(), at(s.checkedAt()));
    }

    // ---------- the job's lists, by id ----------

    /** Live salons after this id. */
    public List<UUID> live(UUID after, int most) {
        return jdbc.queryForList("SELECT shop_id FROM salon_list WHERE shop_id > ? ORDER BY shop_id LIMIT ?", UUID.class, after, most);
    }

    /** Those of them without a group worked out: live since before there were groups, or approved by an older server. */
    public List<UUID> unset(UUID after, int most) {
        return jdbc.queryForList("SELECT l.shop_id FROM salon_list l WHERE l.shop_id > ? AND NOT EXISTS (SELECT 1 FROM "
                + "salon_price_groups g WHERE g.shop_id = l.shop_id) ORDER BY l.shop_id LIMIT ?", UUID.class, after, most);
    }

    /** Those moving since this moment or longer (ix_salon_price_groups_next). */
    public List<UUID> movingSince(Instant since, UUID after, int most) {
        return jdbc.queryForList("SELECT shop_id FROM salon_price_groups WHERE moving AND next_since <= ? AND shop_id > ? "
                + "ORDER BY shop_id LIMIT ?", UUID.class, at(since), after, most);
    }

    // ---------- what happened ----------

    /**
     * @param kind FIRST, FOLLOWED, MOVED or CORRECTED
     * @param by   who of our team corrected it; null for the others
     */
    public record Event(String kind, PriceGroup from, PriceGroup to, UUID by, String reason, Instant at) {
    }

    public void add(UUID shopId, Event e) {
        jdbc.update("INSERT INTO salon_price_group_events (shop_id, kind, from_group, to_group, by_user, reason, at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", shopId, e.kind(), number(e.from()), number(e.to()), e.by(), e.reason(), at(e.at()));
    }

    /** The latest first. */
    public List<Event> events(UUID shopId, int most) {
        return jdbc.query("SELECT kind, from_group, to_group, by_user, reason, at FROM salon_price_group_events WHERE shop_id = ? "
                + "ORDER BY id DESC LIMIT ?", (rs, i) -> new Event(rs.getString("kind"), group(rs, "from_group"),
                group(rs, "to_group"), rs.getObject("by_user", UUID.class), rs.getString("reason"), instant(rs, "at")), shopId, most);
    }

    // ---------- "Is this wrong? Tell us" ----------

    /** @param answer null while it waits; RIGHT: the group stays; CORRECTED */
    public record Note(UUID id, UUID shopId, String words, Instant at, String answer, String reason, Instant decidedAt) {
    }

    private static final String NOTE = "SELECT id, shop_id, words, at, answer, reason, decided_at FROM salon_price_group_notes ";

    /** The salon's note; one still waiting gets these words instead. */
    public void tell(UUID shopId, String words, UUID by, Instant now) {
        jdbc.update("INSERT INTO salon_price_group_notes (id, shop_id, words, by_user, at) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (shop_id) WHERE answer IS NULL DO UPDATE SET words = EXCLUDED.words, by_user = EXCLUDED.by_user",
                UUID.randomUUID(), shopId, words, by, at(now));
    }

    public Optional<Note> lastNote(UUID shopId) {
        return jdbc.query(NOTE + "WHERE shop_id = ? ORDER BY at DESC, id LIMIT 1", (rs, i) -> note(rs), shopId).stream().findFirst();
    }

    public Optional<Note> note(UUID id) {
        return jdbc.query(NOTE + "WHERE id = ?", (rs, i) -> note(rs), id).stream().findFirst();
    }

    /** The longest waiting first. */
    public List<Note> openNotes(int skip, int most) {
        return jdbc.query(NOTE + "WHERE answer IS NULL ORDER BY at, id OFFSET ? LIMIT ?", (rs, i) -> note(rs), skip, most);
    }

    public int openNotes() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_price_group_notes WHERE answer IS NULL", Integer.class);
        return n == null ? 0 : n;
    }

    /** False when somebody decided it meanwhile. */
    public boolean decide(UUID noteId, String answer, String reason, UUID by, Instant now) {
        return jdbc.update("UPDATE salon_price_group_notes SET answer = ?, reason = ?, decided_by = ?, decided_at = ? "
                + "WHERE id = ? AND answer IS NULL", answer, reason, by, at(now), noteId) == 1;
    }

    /** The salon's waiting note, if any, is answered by a correction; false: none waited. */
    public boolean decideOpen(UUID shopId, String reason, UUID by, Instant now) {
        return jdbc.update("UPDATE salon_price_group_notes SET answer = 'CORRECTED', reason = ?, decided_by = ?, decided_at = ? "
                + "WHERE shop_id = ? AND answer IS NULL", reason, by, at(now), shopId) > 0;
    }

    /** A closed shop's personal data goes (ShopRetirement): the owner's own words. */
    public void forgetWords(UUID shopId) {
        jdbc.update("UPDATE salon_price_group_notes SET words = '' WHERE shop_id = ?", shopId);
    }

    // ---------- "We think this price is typed wrong" ----------

    /** @param nowPaise the service's price now; null: it isn't offered any more */
    public record Suggestion(UUID id, UUID shopId, UUID serviceId, String serviceName, long oldPaise, long newPaise, UUID by,
                             Instant at, String answer, Instant answeredAt, Long nowPaise) {

        /** There is something to ask: nobody answered, and the price is still the one we asked about. */
        public boolean open() {
            return answer == null && nowPaise != null && nowPaise == oldPaise;
        }
    }

    private static final String SUGGESTION = "SELECT g.id, g.shop_id, g.service_id, v.name, g.old_paise, g.new_paise, "
            + "g.suggested_by, g.suggested_at, g.answer, g.answered_at, CASE WHEN v.active THEN v.price_paise END AS now_paise "
            + "FROM salon_price_suggestions g JOIN salon_services v ON v.id = g.service_id ";

    /** The latest first. */
    public List<Suggestion> suggestions(UUID shopId, int most) {
        return jdbc.query(SUGGESTION + "WHERE g.shop_id = ? ORDER BY g.suggested_at DESC, g.id LIMIT ?", (rs, i) -> suggestion(rs),
                shopId, most);
    }

    /**
     * The newest question about each of its services, and the newest the owner answered. By service (ix_salon_price_suggestions_shop), however
     * many there ever were: a service has few.
     */
    public List<Suggestion> latestSuggestions(UUID shopId) {
        return jdbc.query(SUGGESTION + "WHERE g.id IN (SELECT DISTINCT ON (l.service_id, l.answer IN ('YES', 'NO')) l.id FROM "
                + "salon_price_suggestions l WHERE l.shop_id = ? ORDER BY l.service_id, l.answer IN ('YES', 'NO'), l.suggested_at DESC, l.id) "
                + "ORDER BY g.suggested_at DESC, g.id", (rs, i) -> suggestion(rs), shopId);
    }

    /** The one about this service nobody answered; the caller holds the service's row. */
    public Optional<Suggestion> openSuggestion(UUID serviceId) {
        return jdbc.query(SUGGESTION + "WHERE g.service_id = ? AND g.answer IS NULL", (rs, i) -> suggestion(rs), serviceId).stream()
                .findFirst();
    }

    public Optional<Suggestion> suggestion(UUID id) {
        return jdbc.query(SUGGESTION + "WHERE g.id = ?", (rs, i) -> suggestion(rs), id).stream().findFirst();
    }

    /**
     * The service's price, its row held until the transaction ends: a suggestion is made and answered under it, so that the price
     * can't change in between. Empty: no such active service of this salon.
     */
    public Optional<Long> lockPrice(UUID shopId, UUID serviceId) {
        return jdbc.queryForList("SELECT price_paise FROM salon_services WHERE id = ? AND shop_id = ? AND active FOR UPDATE",
                Long.class, serviceId, shopId).stream().findFirst();
    }

    /** A new one; an unanswered one about the same service is over. The caller holds the service's row. */
    public UUID suggest(UUID shopId, UUID serviceId, long oldPaise, long newPaise, UUID by, Instant now) {
        jdbc.update("UPDATE salon_price_suggestions SET answer = 'REPLACED', answered_at = ? WHERE service_id = ? AND answer IS NULL",
                at(now), serviceId);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_price_suggestions (id, shop_id, service_id, old_paise, new_paise, suggested_by, suggested_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", id, shopId, serviceId, oldPaise, newPaise, by, at(now));
        return id;
    }

    /** False when it was answered already. */
    public boolean answer(UUID id, boolean yes, UUID by, Instant now) {
        return jdbc.update("UPDATE salon_price_suggestions SET answer = ?, answered_by = ?, answered_at = ? "
                + "WHERE id = ? AND answer IS NULL", yes ? "YES" : "NO", by, at(now), id) == 1;
    }

    // ---------- helpers ----------

    private static Suggestion suggestion(ResultSet rs) throws SQLException {
        return new Suggestion(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                rs.getObject("service_id", UUID.class), rs.getString("name"), rs.getLong("old_paise"), rs.getLong("new_paise"),
                rs.getObject("suggested_by", UUID.class), instant(rs, "suggested_at"), rs.getString("answer"),
                instant(rs, "answered_at"), (Long) rs.getObject("now_paise"));
    }

    private static Note note(ResultSet rs) throws SQLException {
        return new Note(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class), rs.getString("words"),
                instant(rs, "at"), rs.getString("answer"), rs.getString("reason"), instant(rs, "decided_at"));
    }

    private static PriceGroup group(ResultSet rs, String column) throws SQLException {
        return PriceGroup.of((Number) rs.getObject(column));
    }

    private static Short number(PriceGroup g) {
        return g == null ? null : g.number();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime at(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
