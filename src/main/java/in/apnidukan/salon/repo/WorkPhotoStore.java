package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PhotoReport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Work photos on salons' pages, and what customers told us of them (salon_work_photos, salon_work_photo_reports, V305, V318). */
@Repository
public class WorkPhotoStore {

    public enum State { CHECKING, ON, REFUSED, HIDDEN }

    /**
     * @param reason    why it was refused, or taken off by our team
     * @param hiddenFor what somebody told us, while it is hidden for that
     * @param fineMe    our team put it back once: "This is me" can't hide it by itself any more; fineMinor: nor "under 18"; fineNude: "nude
     *                  or faked" only from somebody who came there and was never wrong
     * @param taken     its owner took it away while something serious about it was open: it is here for our team only
     * @param version   moves with each decision of our team
     * @param toldFor   what its owner was told it is hidden for; null: he wasn't told
     * @param quiet     our team decided, or locked it, and its owner doesn't know yet
     */
    public record Photo(UUID id, UUID shopId, UUID ownerId, UUID fileId, UUID serviceId, State state, CardRefusal reason,
                        PhotoReport hiddenFor, Instant hiddenAt, boolean fineMe, boolean fineMinor, String reply, Instant repliedAt,
                        UUID checkId, boolean removed, boolean fineNude, boolean taken, long version,
                        PhotoReport toldFor, boolean quiet) {

        /** He reads "We're checking it": what we were told, or decided, is ours until our team tells him. */
        public boolean untold() {
            return quiet || state == State.HIDDEN && toldFor == null;
        }

        /** A guard our team's look put on it. */
        public boolean fine(PhotoReport why) {
            return why == PhotoReport.ME && fineMe || why == PhotoReport.UNDER_18 && fineMinor;
        }
    }

    private static final String COLUMNS = "p.id, p.shop_id, p.owner_id, p.file_id, p.service_id, p.state, p.reason, p.hidden_for, p.hidden_at, "
            + "p.fine_me, p.fine_minor, p.reply, p.replied_at, p.check_id, p.removed_at IS NOT NULL AS removed, p.fine_nude, p.taken_at IS NOT NULL AS taken, "
            + "p.version, p.told_for, p.quiet";

    private final JdbcTemplate jdbc;

    public WorkPhotoStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What its owner has, in the order to show them. */
    public List<Photo> of(UUID shopId) {
        return ofSalon(shopId).stream().filter(p -> !p.taken()).toList();
    }

    /** For our team: also what he took away and we still have to decide on. */
    public List<Photo> ofSalon(UUID shopId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.shop_id = ? AND p.removed_at IS NULL ORDER BY p.place, "
                + "p.created_at, p.id", (rs, i) -> photo(rs), shopId);
    }

    public Optional<Photo> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.id = ?", (rs, i) -> photo(rs), id).stream().findFirst();
    }

    /** Its row held until the transaction ends: a report, a verdict and the owner's changes are one after the other. */
    public Optional<Photo> lock(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.id = ? FOR UPDATE", (rs, i) -> photo(rs), id).stream()
                .findFirst();
    }

    /** The photo with this file, unless it is gone from its salon. */
    public Optional<UUID> withFile(UUID fileId) {
        return jdbc.queryForList("SELECT id FROM salon_work_photos WHERE file_id = ? AND removed_at IS NULL", UUID.class, fileId).stream().findFirst();
    }

    /** Those of one service, but for those that were refused or taken off. */
    public List<UUID> ofService(UUID shopId, UUID serviceId) {
        return jdbc.queryForList("SELECT id FROM salon_work_photos WHERE shop_id = ? AND service_id = ? AND removed_at IS NULL AND taken_at IS NULL "
                + "AND state <> 'REFUSED' ORDER BY id", UUID.class, shopId, serviceId);
    }

    /** The fingerprint of a work photo this owner uploaded for this salon; empty for any other file. */
    public Optional<String> print(UUID fileId, UUID shopId, UUID ownerId) {
        return jdbc.queryForList("SELECT sha256 FROM files WHERE id = ? AND shop_id = ? AND uploaded_by = ? AND purpose = 'WORK_PHOTO'",
                String.class, fileId, shopId, ownerId).stream().findFirst();
    }

    /** The same picture, refused, hidden or taken off before, of this salon or this person, also when he took it away since. */
    public Optional<Photo> badBefore(String print, UUID shopId, UUID ownerId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.print = ? AND p.state IN ('REFUSED', 'HIDDEN') AND "
                        + "(p.shop_id = ? OR p.owner_id = ?) ORDER BY p.created_at DESC LIMIT 1", (rs, i) -> photo(rs), print, shopId, ownerId)
                .stream().findFirst();
    }

    /** At the end of the others. */
    public void add(Photo p, String print, Instant now) {
        jdbc.update("INSERT INTO salon_work_photos (id, shop_id, owner_id, file_id, print, service_id, place, state, reason, check_id, "
                        + "agreed_at, created_at) VALUES (?, ?, ?, ?, ?, ?, (SELECT COALESCE(max(place), 0) + 1 FROM salon_work_photos WHERE "
                        + "shop_id = ? AND removed_at IS NULL), ?, ?, ?, ?, ?)", p.id(), p.shopId(), p.ownerId(), p.fileId(), print,
                p.serviceId(), p.shopId(), p.state().name(), p.reason() == null ? null : p.reason().name(), p.checkId(),
                AppointmentStore.at(now), AppointmentStore.at(now));
    }

    public void service(UUID id, UUID serviceId) {
        jdbc.update("UPDATE salon_work_photos SET service_id = ? WHERE id = ?", serviceId, id);
    }

    public void first(UUID id, UUID shopId) {
        jdbc.update("UPDATE salon_work_photos SET place = (SELECT min(place) - 1 FROM salon_work_photos WHERE shop_id = ? AND removed_at IS "
                + "NULL) WHERE id = ?", shopId, id);
    }

    /** Off the owner's page for good; what customers told us of it is settled. */
    public void remove(UUID id, Instant now) {
        jdbc.update("UPDATE salon_work_photos SET removed_at = ?, reply = NULL, replied_at = NULL WHERE id = ?", AppointmentStore.at(now), id);
        decide(id, "REMOVED", now);
    }

    /** Gone from the owner's page, and hidden for the worst that was said of it, until our team decided. */
    public void takenAway(UUID id, PhotoReport why, Instant now) {
        jdbc.update("UPDATE salon_work_photos SET taken_at = COALESCE(taken_at, ?), state = 'HIDDEN', reason = NULL, hidden_for = ?, hidden_at "
                + "= COALESCE(hidden_at, ?) WHERE id = ?", AppointmentStore.at(now), why.name(), AppointmentStore.at(now), id);
    }

    // ---------- what becomes of it: the caller holds its row ----------

    public void on(UUID id) {
        jdbc.update("UPDATE salon_work_photos SET state = 'ON', reason = NULL, hidden_for = NULL, hidden_at = NULL, reply = NULL, "
                + "replied_at = NULL, told_for = NULL, quiet = false WHERE id = ?", id);
    }

    /** Its owner took it away, and nothing was wrong with it: gone, and the same picture may come again. */
    public void fineAndGone(UUID id, Instant now) {
        jdbc.update("UPDATE salon_work_photos SET state = 'ON', reason = NULL, hidden_for = NULL, hidden_at = NULL, reply = NULL, "
                + "replied_at = NULL, removed_at = ? WHERE id = ?", AppointmentStore.at(now), id);
    }

    /** Being checked again: the owner says a refusal is a mistake. */
    public void checking(UUID id) {
        jdbc.update("UPDATE salon_work_photos SET state = 'CHECKING', reason = NULL, quiet = false WHERE id = ?", id);
    }

    public void refused(UUID id, CardRefusal why) {
        jdbc.update("UPDATE salon_work_photos SET state = 'REFUSED', reason = ?, hidden_for = NULL, hidden_at = NULL WHERE id = ?", why.name(),
                id);
    }

    /** @param told its owner is told that it is hidden for this; else what he was told before, if anything, stays */
    public void hide(UUID id, PhotoReport why, Instant now, boolean told) {
        jdbc.update("UPDATE salon_work_photos SET state = 'HIDDEN', reason = NULL, hidden_for = ?, hidden_at = ?, told_for = COALESCE(?, told_for) "
                + "WHERE id = ?", why.name(), AppointmentStore.at(now), told ? why.name() : null, id);
    }

    /** Our team decided something about it: a screen opened before can't decide again. @param quiet its owner isn't told yet */
    public void decided(UUID id, boolean quiet) {
        jdbc.update("UPDATE salon_work_photos SET version = version + 1, quiet = ? WHERE id = ?", quiet, id);
    }

    public void toldNow(UUID id) {
        jdbc.update("UPDATE salon_work_photos SET quiet = false WHERE id = ?", id);
    }

    /** Our team looked and it is fine: what was said of it can't hide it by itself again. */
    public void fine(UUID id) {
        jdbc.update("UPDATE salon_work_photos p SET fine_me = fine_me OR " + SAID + "'ME'), fine_minor = fine_minor OR " + SAID
                + "'UNDER_18'), fine_nude = fine_nude OR " + SAID + "'NUDITY_OR_FAKE') WHERE id = ?", id);
    }

    /** By somebody, or by one who deleted their account since: then only what it is hidden for says so. */
    private static final String SAID = "EXISTS (SELECT 1 FROM (SELECT r.reason FROM salon_work_photo_reports r WHERE r.photo_id = p.id UNION "
            + "ALL SELECT p.hidden_for) said WHERE said.reason = ";

    public void reply(UUID id, String words, Instant now) {
        jdbc.update("UPDATE salon_work_photos SET reply = ?, replied_at = ? WHERE id = ?", words, AppointmentStore.at(now), id);
    }

    // ---------- what customers told us ----------

    /** How we were told. Stored by name (salon_work_photo_reports.how). */
    public enum How { APP, EMAIL, PHONE, CHAT }

    /**
     * @param userId      null: not told in the app; we keep no name then
     * @param falseBefore our team found an earlier report of this person false
     * @param note        what our team wrote beside one that didn't come in the app; may be null
     */
    public record Report(UUID photoId, UUID userId, PhotoReport reason, boolean hid, Instant at, boolean falseBefore, How how, String note) {
    }

    private static final String REPORT = "SELECT r.photo_id, r.user_id, r.reason, r.hid, r.at, EXISTS (SELECT 1 FROM salon_work_photo_reports "
            + "f WHERE f.user_id = r.user_id AND f.was_false) AS false_before, r.how, r.note FROM salon_work_photo_reports r ";

    public Optional<Report> report(UUID photoId, UUID userId) {
        return jdbc.query(REPORT + "WHERE r.photo_id = ? AND r.user_id = ?", (rs, i) -> report(rs), photoId, userId).stream().findFirst();
    }

    public boolean falseBefore(UUID userId) {
        return !jdbc.queryForList("SELECT 1 FROM salon_work_photo_reports WHERE user_id = ? AND was_false LIMIT 1", Integer.class,
                userId).isEmpty();
    }

    /** A new one, or a worse one in the place of what this person said before. */
    public void tell(UUID photoId, UUID userId, UUID shopId, PhotoReport why, boolean hid, Instant now) {
        jdbc.update("INSERT INTO salon_work_photo_reports (photo_id, user_id, shop_id, reason, hid, at) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT "
                + "(photo_id, user_id) DO UPDATE SET reason = EXCLUDED.reason, hid = EXCLUDED.hid, at = EXCLUDED.at, told_at = NULL, verdict = "
                + "NULL, decided_at = NULL", photoId, userId, shopId, why.name(), hid, AppointmentStore.at(now));
    }

    /** Told to our team in another way at {@code at}; no email goes about it. The same way and reason again, undecided: nothing. False then. */
    public boolean toldUs(Photo p, PhotoReport why, How how, boolean hid, Instant at, UUID by, String note, Instant now) {
        return jdbc.update("INSERT INTO salon_work_photo_reports (photo_id, shop_id, reason, hid, at, told_at, how, by_user, note) VALUES (?, ?, ?, ?, "
                + "?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", p.id(), p.shopId(), why.name(), hid, AppointmentStore.at(at), AppointmentStore.at(now),
                how.name(), by, note) == 1;
    }

    /** Whether this person ever booked at this salon, whatever came of it. */
    public boolean everBooked(UUID userId, UUID shopId) {
        return !jdbc.queryForList("SELECT 1 FROM appointments WHERE customer_id = ? AND shop_id = ? LIMIT 1", Integer.class, userId, shopId)
                .isEmpty();
    }

    /** These people's reports of it, not looked at yet, are false; what others said of it isn't touched. */
    public void decideFalse(UUID photoId, Collection<UUID> of, Instant now) {
        jdbc.update("UPDATE salon_work_photo_reports SET verdict = 'FALSE', was_false = true, decided_at = ? WHERE photo_id = ? AND verdict IS "
                + "NULL AND user_id = ANY (?)", ps -> {
                    ps.setObject(1, AppointmentStore.at(now));
                    ps.setObject(2, photoId);
                    ps.setArray(3, ps.getConnection().createArrayOf("uuid", of.toArray()));
                });
    }

    /** Shown, and somebody said before then that it is nude or faked, and nobody decided. */
    public List<UUID> nudityWaiting(Instant until, int most) {
        return jdbc.queryForList("SELECT p.id FROM salon_work_photos p WHERE p.state = 'ON' AND p.removed_at IS NULL AND " + NUDITY_WAITS
                + " ORDER BY p.id LIMIT ?", UUID.class, AppointmentStore.at(until), most);
    }

    private static final String NUDITY_WAITS = "p.id IN (SELECT r.photo_id FROM salon_work_photo_reports r WHERE r.verdict IS NULL AND r.reason "
            + "= 'NUDITY_OR_FAKE' AND r.at <= ?)";

    /** Those reports hide it now. False: it is decided, hidden or gone. The caller holds its row. */
    public boolean nudityHides(UUID photoId, Instant until) {
        if (jdbc.queryForList("SELECT p.id FROM salon_work_photos p WHERE p.id = ? AND p.state = 'ON' AND p.removed_at IS NULL AND "
                + NUDITY_WAITS, UUID.class, photoId, AppointmentStore.at(until)).isEmpty()) {
            return false;
        }
        jdbc.update("UPDATE salon_work_photo_reports SET hid = true WHERE photo_id = ? AND verdict IS NULL AND reason = 'NUDITY_OR_FAKE' AND at "
                + "<= ?", photoId, AppointmentStore.at(until));
        return true;
    }

    /** Everything told of it and not looked at yet has this verdict. */
    public int decide(UUID photoId, String verdict, Instant now) {
        return jdbc.update("UPDATE salon_work_photo_reports SET verdict = ?, was_false = was_false OR ? = 'FALSE', decided_at = ? "
                + "WHERE photo_id = ? AND verdict IS NULL", verdict, verdict, AppointmentStore.at(now), photoId);
    }

    /** Photos somebody told us of, those hidden for that, or whose check left them to a person, that nobody decided on yet. */
    public List<Photo> forTeam(int most) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.removed_at IS NULL AND (p.state = 'HIDDEN' OR p.id IN (SELECT "
                + "photo_id FROM salon_work_photo_reports WHERE verdict IS NULL) OR p.id IN (SELECT photo FROM salon_page_checks WHERE state = 'PERSON')) "
                + "ORDER BY p.created_at, p.id LIMIT ?", (rs, i) -> photo(rs), most);
    }

    public List<Report> open(List<UUID> photoIds) {
        return jdbc.query(REPORT + "WHERE r.verdict IS NULL AND r.photo_id = ANY (?) ORDER BY r.at, r.user_id",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", photoIds.toArray())), (rs, i) -> report(rs));
    }

    /** @param reported how many customers told us of; checks: how many our team must decide after the check */
    public record Counts(int reported, int checks) {
    }

    public Counts waiting() {
        return jdbc.query("SELECT (SELECT count(*) FROM (SELECT photo_id FROM salon_work_photo_reports WHERE verdict IS NULL UNION SELECT id FROM "
                + "salon_work_photos WHERE state = 'HIDDEN' AND removed_at IS NULL) open), (SELECT count(*) FROM "
                + "salon_page_checks WHERE state = 'PERSON' AND photo IS NOT NULL)", (rs, i) -> new Counts(rs.getInt(1), rs.getInt(2))).get(0);
    }

    /** Taken off or kept off in the last days, for undoing a mistake; the latest decision first. */
    public List<Photo> takenOff(Instant since, int skip, int most) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p JOIN salon_page_checks k ON k.id = p.check_id WHERE p.removed_at IS "
                + "NULL AND p.state = 'REFUSED' AND k.decided_by = 'TEAM' AND k.state = 'REFUSED' AND k.decided_at >= ? ORDER BY k.decided_at "
                + "DESC, p.id OFFSET ? LIMIT ?", (rs, i) -> photo(rs), AppointmentStore.at(since), skip, most);
    }

    /** Reports the super admins got no email about yet, the oldest first. */
    public List<Report> untold(int most) {
        return jdbc.query(REPORT + "WHERE r.told_at IS NULL ORDER BY r.at, r.photo_id, r.user_id LIMIT ?", (rs, i) -> report(rs), most);
    }

    /** The email about exactly these went. One that said something worse meanwhile is a new report, and stays untold. */
    public void told(List<Report> reports, Instant now) {
        jdbc.batchUpdate("UPDATE salon_work_photo_reports SET told_at = ? WHERE photo_id = ? AND user_id = ? AND at = ? AND told_at IS NULL",
                reports.stream().map(r -> new Object[] {AppointmentStore.at(now), r.photoId(), r.userId(), AppointmentStore.at(r.at())}).toList());
    }

    /**
     * @param since when we were told the last time
     * @param nude  since when it is said to be nude or faked; null: nobody says so
     * @param child since when somebody in it is said to be under 18; null: nobody says so
     */
    public record Waiting(UUID photoId, String salonName, Instant since, Instant nude, Instant child) {
    }

    /** What we were told of and haven't decided on; also what is hidden for it when who told us has deleted their account. */
    public List<Waiting> reported(int most) {
        return jdbc.query("SELECT x.photo_id, s.name, max(x.at) AS since, min(x.at) FILTER (WHERE x.reason = 'NUDITY_OR_FAKE') AS nude, "
                + "min(x.at) FILTER (WHERE x.reason = 'UNDER_18') AS child FROM (SELECT photo_id, shop_id, reason, at FROM salon_work_photo_reports "
                + "WHERE verdict IS NULL UNION ALL SELECT id, shop_id, hidden_for, hidden_at FROM salon_work_photos WHERE state = 'HIDDEN' AND "
                + "removed_at IS NULL) x JOIN shops s ON s.id = x.shop_id GROUP BY x.photo_id, s.name ORDER BY since, x.photo_id LIMIT ?",
                (rs, i) -> new Waiting(rs.getObject("photo_id", UUID.class), rs.getString("name"), SalonOwnCardStore.instant(rs, "since"),
                        SalonOwnCardStore.instant(rs, "nude"), SalonOwnCardStore.instant(rs, "child")), most);
    }

    /** The salons' numbers, as a caller says them. */
    public Map<UUID, Long> shopCodes(Collection<UUID> shopIds) {
        Map<UUID, Long> out = new HashMap<>();
        jdbc.query("SELECT id, shop_code FROM shops WHERE id = ANY (?)", ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                shopIds.toArray())), rs -> {
                    out.put(rs.getObject(1, UUID.class), rs.getLong(2));
                });
        return out;
    }

    // ---------- files, and the end ----------

    public boolean isPhoto(UUID fileId) {
        return !jdbc.queryForList("SELECT 1 FROM files WHERE id = ? AND purpose = 'WORK_PHOTO'", Integer.class, fileId).isEmpty();
    }

    private static final String UNUSED = "NOT f.locked AND NOT EXISTS (SELECT 1 FROM salon_work_photos p WHERE p.file_id = f.id AND "
            + "p.removed_at IS NULL)";

    /** Uploaded before then and never sent. */
    public List<UUID> unused(Instant before, int most) {
        return jdbc.queryForList("SELECT f.id FROM files f WHERE f.purpose = 'WORK_PHOTO' AND f.created_at < ? AND " + UNUSED
                + " ORDER BY f.created_at LIMIT ?", UUID.class, AppointmentStore.at(before), most);
    }

    /** Holds the file, then looks again: a save holds it too (FileRefs.tryKeep), so one of the two came first. */
    public boolean holdUnused(UUID fileId) {
        jdbc.queryForList("SELECT 1 FROM files WHERE id = ? FOR UPDATE", Integer.class, fileId);
        return !jdbc.queryForList("SELECT 1 FROM files f WHERE f.id = ? AND " + UNUSED, Integer.class, fileId).isEmpty();
    }

    /**
     * Refused, or taken off by our team, and decided before then ({@code k.decided_at}). Not while anything about it is open: the owner
     * wrote to us, or a customer did; nor one that is locked away.
     */
    private static final String REFUSED = " FROM salon_work_photos p LEFT JOIN salon_page_checks k ON k.id = p.check_id WHERE p.state = "
            + "'REFUSED' AND p.removed_at IS NULL AND COALESCE(k.decided_at, p.created_at) <= ? AND COALESCE(k.state, 'REFUSED') NOT IN "
            + "('WAITING', 'PERSON') AND NOT EXISTS (SELECT 1 FROM salon_work_photo_reports r WHERE r.photo_id = p.id AND r.verdict IS NULL) "
            + "AND NOT EXISTS (SELECT 1 FROM files f WHERE f.id = p.file_id AND f.locked)";

    public List<Photo> refusedUntil(Instant then, int most) {
        return jdbc.query("SELECT " + COLUMNS + REFUSED + " ORDER BY p.id LIMIT ?", (rs, i) -> photo(rs), AppointmentStore.at(then), most);
    }

    /** Still so; the caller holds its row. */
    public boolean refusedUntil(Instant then, UUID id) {
        return !jdbc.queryForList("SELECT 1" + REFUSED + " AND p.id = ?", Integer.class, AppointmentStore.at(then), id).isEmpty();
    }

    /** This owner's photos for this salon. Not of a closed one: those go with the rest of its files (ShopRetirement). */
    public List<Photo> ofOwner(UUID shopId, UUID ownerId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p JOIN shops s ON s.id = p.shop_id WHERE p.shop_id = ? AND p.owner_id = ? "
                + "AND p.removed_at IS NULL AND s.status <> 'CLOSED'",
                (rs, i) -> photo(rs), shopId, ownerId);
    }

    /** A person who deleted their account told us nothing any more; what became of the photo stays. */
    public void forgetReporter(UUID userId) {
        jdbc.update("DELETE FROM salon_work_photo_reports WHERE user_id = ?", userId);
    }

    /**
     * A closed salon's: what was written and told of them, and the rows themselves. Their files go with the salon's others. Not of those
     * our team must decide on first ({@link #takenAway}).
     */
    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_work_photos WHERE shop_id = ? AND (taken_at IS NULL OR removed_at IS NOT NULL OR state <> 'HIDDEN')",
                shopId);
    }

    /** The files of a closed salon's photos that our team still has to decide on. */
    public List<UUID> filesToDecideOn(UUID shopId) {
        return jdbc.queryForList("SELECT file_id FROM salon_work_photos WHERE shop_id = ? AND taken_at IS NOT NULL AND removed_at IS NULL AND "
                + "state = 'HIDDEN'", UUID.class, shopId);
    }

    /**
     * Taken away by their owners: before {@code before}, and before {@code badBefore} when something was wrong with it. One about which
     * somebody told us something false stays as long as that counts ({@link #purgeReports}).
     */
    public int purge(Instant before, Instant badBefore, int most) {
        return jdbc.update("DELETE FROM salon_work_photos WHERE id IN (SELECT id FROM salon_work_photos WHERE removed_at < ? AND (state IN "
                + "('ON', 'CHECKING') OR removed_at < ?) AND NOT EXISTS (SELECT 1 FROM salon_work_photo_reports r WHERE r.photo_id = "
                + "salon_work_photos.id AND r.was_false) LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before),
                AppointmentStore.at(badBefore), most);
    }

    /** Reports decided before then. */
    public int purgeReports(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_work_photo_reports WHERE id IN (SELECT id FROM "
                + "salon_work_photo_reports WHERE verdict IS NOT NULL AND decided_at < ? LIMIT ? FOR UPDATE SKIP LOCKED)",
                AppointmentStore.at(before), most);
    }

    private static Photo photo(ResultSet rs) throws SQLException {
        String reason = rs.getString("reason");
        String hiddenFor = rs.getString("hidden_for");
        String toldFor = rs.getString("told_for");
        return new Photo(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getObject("file_id", UUID.class), rs.getObject("service_id", UUID.class), State.valueOf(rs.getString("state")),
                reason == null ? null : CardRefusal.valueOf(reason), hiddenFor == null ? null : PhotoReport.valueOf(hiddenFor),
                SalonOwnCardStore.instant(rs, "hidden_at"), rs.getBoolean("fine_me"), rs.getBoolean("fine_minor"), rs.getString("reply"),
                SalonOwnCardStore.instant(rs, "replied_at"), rs.getObject("check_id", UUID.class), rs.getBoolean("removed"),
                rs.getBoolean("fine_nude"), rs.getBoolean("taken"), rs.getLong("version"), toldFor == null ? null : PhotoReport.valueOf(toldFor),
                rs.getBoolean("quiet"));
    }

    private static Report report(ResultSet rs) throws SQLException {
        return new Report(rs.getObject("photo_id", UUID.class), rs.getObject("user_id", UUID.class),
                PhotoReport.valueOf(rs.getString("reason")), rs.getBoolean("hid"), SalonOwnCardStore.instant(rs, "at"),
                rs.getBoolean("false_before"), How.valueOf(rs.getString("how")), rs.getString("note"));
    }
}
