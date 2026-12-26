package in.apnidukan.salon.repo;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.GoodToKnow;
import in.apnidukan.salon.domain.PublicPage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What an owner tells customers of his salon (salon_pages, salon_women_staff, V303). Whoever changes a row holds the salon's
 * calendar lock (AppointmentStore.lockSalonCalendar), so that it and a change of the salon's services or staff see each other.
 */
@Repository
public class SalonPageStore {

    private static final String WOMEN_OF = "ARRAY(SELECT w.staff_id FROM salon_women_staff w WHERE w.shop_id = ";
    private static final String OLDEST_FIRST = " ORDER BY w.said_yes_at, w.staff_id)";

    private final JdbcTemplate jdbc;

    public SalonPageStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What customers may see of these salons, in one read; every salon asked for is in the answer. */
    public Map<UUID, PublicPage> shown(Collection<UUID> shopIds) {
        Map<UUID, PublicPage> out = new HashMap<>();
        shopIds.forEach(id -> out.put(id, PublicPage.EMPTY));
        jdbc.query("SELECT a.id, p.ready_line, p.own_words, p.known_for, p.ticks, p.landmark, g.price_group, "
                + "ARRAY(SELECT concat_ws(',', o.id, o.file_id, o.service_id) FROM salon_work_photos o WHERE o.shop_id = p.shop_id AND "
                + "o.state = 'ON' AND o.removed_at IS NULL ORDER BY o.place, o.created_at, o.id) AS photos, "
                + "CASE WHEN p.women_hidden_at IS NULL AND NOT p.women_stopped THEN " + WOMEN_OF + "a.id" + OLDEST_FIRST + " END AS women "
                + "FROM unnest(?) AS a(id) LEFT JOIN salon_pages p ON p.shop_id = a.id LEFT JOIN salon_price_groups g "
                + "ON g.shop_id = a.id WHERE p.shop_id IS NOT NULL OR g.price_group IS NOT NULL",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", shopIds.toArray())),
                rs -> {
                    out.put(rs.getObject("id", UUID.class), new PublicPage(rs.getString("ready_line"), rs.getString("own_words"),
                            uuids(rs, "known_for"), ticks(rs), new HashSet<>(uuids(rs, "women")), rs.getString("landmark"),
                            PriceGroup.of((Number) rs.getObject("price_group")), photos(rs)));
                });
        return out;
    }

    /**
     * All of it, for its owner and our team.
     *
     * @param nextCheck   the check that nextWords wait for
     * @param nextRefused null while they wait
     * @param women       who is ticked, also while it is hidden
     * @param womenOff    who was switched off last, when nobody was left after that
     */
    public record Row(UUID shopId, String readyLine, String ownWords, String nextWords, UUID nextCheck, CardRefusal nextRefused,
                      List<UUID> knownFor, Set<GoodToKnow> ticks, String landmark, List<UUID> women, Instant womenHiddenAt,
                      String womenComplaint, String womenReply, Instant womenRepliedAt, boolean womenStopped, UUID womenOff,
                      long version) {
        public Row {
            knownFor = List.copyOf(knownFor);
            ticks = Set.copyOf(ticks);
            women = List.copyOf(women);
        }

        public static Row none(UUID shopId) {
            return new Row(shopId, null, null, null, null, null, List.of(), Set.of(), null, List.of(), null, null, null, null, false,
                    null, 0);
        }
    }

    private static final String ROW = "SELECT p.*, " + WOMEN_OF + "p.shop_id" + OLDEST_FIRST + " AS women FROM salon_pages p ";

    public Row of(UUID shopId) {
        return jdbc.query(ROW + "WHERE p.shop_id = ?", (rs, i) -> row(rs), shopId).stream().findFirst()
                .orElseGet(() -> Row.none(shopId));
    }

    /** The salon has a row from now on, for the updates below. */
    public void begin(UUID shopId, UUID by, Instant now) {
        jdbc.update("INSERT INTO salon_pages (shop_id, updated_by, updated_at) VALUES (?, ?, ?) ON CONFLICT (shop_id) DO NOTHING",
                shopId, by, AppointmentStore.at(now));
    }

    /** Our team took it off: these words don't come back. False: it says something else now. */
    public boolean landmarkOff(UUID shopId, String landmark) {
        return jdbc.update("UPDATE salon_pages SET landmark_off = landmark, landmark = NULL, version = version + 1 WHERE shop_id = ? AND landmark "
                + "= ?", shopId, landmark) == 1;
    }

    /** The very words our team took off last. */
    public boolean landmarkWasOff(UUID shopId, String landmark) {
        return !jdbc.queryForList("SELECT 1 FROM salon_pages WHERE shop_id = ? AND lower(landmark_off) = lower(?)", Integer.class, shopId,
                landmark).isEmpty();
    }

    private static final String MOVED = "version = version + 1, updated_by = ?, updated_at = ? WHERE shop_id = ?";

    /** A ready line, words found fine before, or neither; what waited for a check is gone. */
    public void says(UUID shopId, String readyLine, String ownWords, UUID by, Instant now) {
        jdbc.update("UPDATE salon_pages SET ready_line = ?, own_words = ?, next_words = NULL, next_check = NULL, next_refused = NULL, "
                + MOVED, readyLine, ownWords, by, AppointmentStore.at(now), shopId);
    }

    /** His own words from their check on; what customers see goes on. */
    public void wordsWait(UUID shopId, String words, UUID check, UUID by, Instant now) {
        jdbc.update("UPDATE salon_pages SET next_words = ?, next_check = ?, next_refused = NULL, " + MOVED, words, check, by,
                AppointmentStore.at(now), shopId);
    }

    public void knownFor(UUID shopId, List<UUID> services, UUID by, Instant now) {
        update("UPDATE salon_pages SET known_for = ?, " + MOVED, "uuid", services.toArray(), by, now, shopId);
    }

    public void ticks(UUID shopId, Set<GoodToKnow> ticks, UUID by, Instant now) {
        update("UPDATE salon_pages SET ticks = ?, " + MOVED, "varchar", ticks.stream().sorted().map(Enum::name).toArray(), by, now, shopId);
    }

    public void landmark(UUID shopId, String landmark, UUID by, Instant now) {
        jdbc.update("UPDATE salon_pages SET landmark = ?, " + MOVED, landmark, by, AppointmentStore.at(now), shopId);
    }

    private void update(String sql, String type, Object[] values, UUID by, Instant now, UUID shopId) {
        jdbc.update(sql, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf(type, values));
            ps.setObject(2, by);
            ps.setObject(3, AppointmentStore.at(now));
            ps.setObject(4, shopId);
        });
    }

    // ---------- the check of his own words ----------

    /** Found fine: customers see them from now on. False: he chose something else meanwhile. */
    public boolean wordsFine(UUID shopId, UUID check) {
        return jdbc.update("UPDATE salon_pages SET own_words = next_words, ready_line = NULL, next_words = NULL, next_check = NULL, "
                + "next_refused = NULL, version = version + 1 WHERE shop_id = ? AND next_check = ?", shopId, check) == 1;
    }

    public boolean wordsRefused(UUID shopId, UUID check, CardRefusal why) {
        return jdbc.update("UPDATE salon_pages SET next_refused = ?, version = version + 1 WHERE shop_id = ? AND next_check = ?",
                why.name(), shopId, check) == 1;
    }

    // ---------- women staff ----------

    /** These and no others; one who was ticked before keeps the day of her yes. */
    public void women(UUID shopId, Collection<UUID> staff, UUID by, Instant now) {
        jdbc.update("DELETE FROM salon_women_staff WHERE shop_id = ? AND NOT staff_id = ANY (?)", ps -> {
            ps.setObject(1, shopId);
            ps.setArray(2, ps.getConnection().createArrayOf("uuid", staff.toArray()));
        });
        for (UUID id : staff) {
            jdbc.update("INSERT INTO salon_women_staff (staff_id, shop_id, said_yes_at, told_by) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (staff_id) DO NOTHING", id, shopId, AppointmentStore.at(now), by);
        }
        jdbc.update("UPDATE salon_pages SET women_off = NULL, " + MOVED, by, AppointmentStore.at(now), shopId);
    }

    /** She was switched off or removed: her tick goes, and with the last one the claim, by itself. The owner reads why. */
    public void womanOff(UUID shopId, UUID staffId) {
        womanOff(shopId, staffId, true);
    }

    /** She left, deleted her account or doesn't want it. */
    public void notAWoman(UUID shopId, UUID staffId) {
        womanOff(shopId, staffId, false);
    }

    /** The salon where this person signs in as one of the staff; no entity is loaded, so what is read under the lock next is fresh. */
    public Optional<UUID> salonOf(UUID userId) {
        return jdbc.queryForList("SELECT shop_id FROM salon_staff WHERE user_id = ?", UUID.class, userId).stream().findFirst();
    }

    private void womanOff(UUID shopId, UUID staffId, boolean switchedOff) {
        if (jdbc.update("DELETE FROM salon_women_staff WHERE staff_id = ? AND shop_id = ?", staffId, shopId) == 1) {
            jdbc.update("UPDATE salon_pages SET version = version + 1, women_off = CASE WHEN EXISTS (SELECT 1 FROM salon_women_staff w "
                    + "WHERE w.shop_id = salon_pages.shop_id) THEN NULL ELSE ?::uuid END WHERE shop_id = ?", switchedOff ? staffId : null, shopId);
        }
    }

    /** The owner told us she is a woman, with her yes; also while customers don't see it because our team looks at a complaint. */
    public boolean ticked(UUID shopId, UUID staffId) {
        return !jdbc.queryForList("SELECT 1 FROM salon_women_staff WHERE staff_id = ? AND shop_id = ?", Integer.class, staffId, shopId)
                .isEmpty();
    }

    /** Of these people, those ticked as in {@link #ticked(UUID, UUID)}. */
    public java.util.Set<UUID> tickedOf(Collection<UUID> staffIds) {
        return new HashSet<>(jdbc.query("SELECT staff_id FROM salon_women_staff WHERE staff_id = ANY (?)", ps -> ps.setArray(1,
                ps.getConnection().createArrayOf("uuid", staffIds.toArray())), (rs, i) -> rs.getObject(1, UUID.class)));
    }

    public boolean womenHide(UUID shopId, String complaint, Instant now) {
        return jdbc.update("UPDATE salon_pages SET women_hidden_at = ?, women_complaint = ?, version = version + 1 WHERE shop_id = ? "
                + "AND women_hidden_at IS NULL AND NOT women_stopped AND EXISTS (SELECT 1 FROM salon_women_staff w WHERE w.shop_id = "
                + "salon_pages.shop_id)", AppointmentStore.at(now), complaint, shopId) == 1;
    }

    /** Shown again, or allowed to be ticked again after we took it off. */
    public boolean womenBack(UUID shopId) {
        return jdbc.update("UPDATE salon_pages SET women_hidden_at = NULL, women_complaint = NULL, women_reply = NULL, women_replied_at "
                + "= NULL, women_stopped = false, version = version + 1 WHERE shop_id = ? AND (women_hidden_at IS NOT NULL OR "
                + "women_stopped)", shopId) == 1;
    }

    /** It wasn't true: the ticks go, and he can't tick again until our team allows it. */
    public boolean womenStop(UUID shopId) {
        boolean stopped = jdbc.update("UPDATE salon_pages SET women_hidden_at = NULL, women_complaint = NULL, women_reply = NULL, "
                + "women_replied_at = NULL, women_stopped = true, version = version + 1 WHERE shop_id = ? AND NOT women_stopped", shopId) == 1;
        jdbc.update("DELETE FROM salon_women_staff WHERE shop_id = ?", shopId);
        return stopped;
    }

    /** What he answers to the complaint; written again, the new words count. False: it isn't hidden. */
    public boolean womenReply(UUID shopId, String words, Instant now) {
        return jdbc.update("UPDATE salon_pages SET women_reply = ?, women_replied_at = ?, version = version + 1 WHERE shop_id = ? "
                + "AND women_hidden_at IS NOT NULL", words, AppointmentStore.at(now), shopId) == 1;
    }

    /** Hidden while our team looks, the longest first; then those we took it off from. */
    public List<Row> womenForTeam(int skip, int most) {
        return jdbc.query(ROW + "WHERE p.women_hidden_at IS NOT NULL OR p.women_stopped ORDER BY p.women_hidden_at NULLS LAST, p.shop_id "
                + "OFFSET ? LIMIT ?", (rs, i) -> row(rs), skip, most);
    }

    public int womenHidden() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_pages WHERE women_hidden_at IS NOT NULL", Integer.class);
        return n == null ? 0 : n;
    }

    public record Ticked(UUID staffId, String name, Instant saidYesAt) {
    }

    public List<Ticked> ticked(UUID shopId) {
        return jdbc.query("SELECT w.staff_id, st.name, w.said_yes_at FROM salon_women_staff w JOIN salon_staff st ON st.id = w.staff_id "
                + "WHERE w.shop_id = ? ORDER BY w.said_yes_at, w.staff_id", (rs, i) -> new Ticked(rs.getObject(1, UUID.class),
                rs.getString(2), SalonOwnCardStore.instant(rs, "said_yes_at")), shopId);
    }

    // ---------- what our team decided ----------

    public record Decision(String about, UUID item, String decision, UUID by, String note, Instant at) {
    }

    public void decided(UUID shopId, Decision d) {
        jdbc.update("INSERT INTO salon_page_decisions (shop_id, about, item, decision, by_user, note, at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                shopId, d.about(), d.item(), d.decision(), d.by(), d.note(), AppointmentStore.at(d.at()));
    }

    /** One decision about a salon at a time, until the transaction ends. */
    public void lockDecisions(UUID shopId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?::text, 303))", rs -> { }, shopId.toString());
    }

    /** The latest first. */
    public List<Decision> decisions(UUID shopId, int most) {
        return decisions(shopId, 0, most);
    }

    public List<Decision> decisions(UUID shopId, int skip, int most) {
        return jdbc.query("SELECT about, item, decision, by_user, note, at FROM salon_page_decisions WHERE shop_id = ? ORDER BY id DESC "
                + "OFFSET ? LIMIT ?", (rs, i) -> new Decision(rs.getString("about"), rs.getObject("item", UUID.class), rs.getString("decision"),
                rs.getObject("by_user", UUID.class), rs.getString("note"), SalonOwnCardStore.instant(rs, "at")), shopId, skip, most);
    }

    // ---------- the end ----------

    /** A service the salon doesn't offer any more leaves "Known for"; offered again, he taps it again. */
    public void forgetService(UUID shopId, UUID serviceId) {
        jdbc.update("UPDATE salon_pages SET known_for = array_remove(known_for, ?::uuid), version = version + 1 WHERE shop_id = ? "
                + "AND ?::uuid = ANY (known_for)", serviceId, shopId, serviceId);
    }

    /** A closed salon's: everything somebody wrote or said yes to. What our team decided stays with the salon, without words. */
    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_women_staff WHERE shop_id = ?", shopId);
        jdbc.update("DELETE FROM salon_pages WHERE shop_id = ?", shopId);
        jdbc.update("UPDATE salon_page_decisions SET note = NULL WHERE shop_id = ? AND note IS NOT NULL", shopId);
    }

    // ---------- helpers ----------

    private static Row row(ResultSet rs) throws SQLException {
        String refused = rs.getString("next_refused");
        return new Row(rs.getObject("shop_id", UUID.class), rs.getString("ready_line"), rs.getString("own_words"),
                rs.getString("next_words"), rs.getObject("next_check", UUID.class),
                refused == null ? null : CardRefusal.valueOf(refused), uuids(rs, "known_for"), ticks(rs), rs.getString("landmark"),
                uuids(rs, "women"), SalonOwnCardStore.instant(rs, "women_hidden_at"), rs.getString("women_complaint"),
                rs.getString("women_reply"), SalonOwnCardStore.instant(rs, "women_replied_at"), rs.getBoolean("women_stopped"),
                rs.getObject("women_off", UUID.class), rs.getLong("version"));
    }

    private static List<PublicPage.Photo> photos(ResultSet rs) throws SQLException {
        return Arrays.stream((String[]) rs.getArray("photos").getArray()).map(p -> {
            String[] ids = p.split(",");
            return new PublicPage.Photo(UUID.fromString(ids[0]), UUID.fromString(ids[1]), UUID.fromString(ids[2]));
        }).toList();
    }

    private static List<UUID> uuids(ResultSet rs, String column) throws SQLException {
        Array a = rs.getArray(column);
        return a == null ? List.of() : Arrays.asList((UUID[]) a.getArray());
    }

    /** One this version doesn't know, from a newer server, is left out. */
    private static Set<GoodToKnow> ticks(ResultSet rs) throws SQLException {
        Array a = rs.getArray("ticks");
        Set<GoodToKnow> out = EnumSet.noneOf(GoodToKnow.class);
        if (a != null) {
            List<String> names = Arrays.asList((String[]) a.getArray());
            Arrays.stream(GoodToKnow.values()).filter(g -> names.contains(g.name())).forEach(out::add);
        }
        return out;
    }
}
