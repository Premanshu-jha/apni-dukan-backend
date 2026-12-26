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

/** Work photos on salons' pages, and what customers told us of them (salon_work_photos, salon_work_photo_reports, V305). */
@Repository
public class WorkPhotoStore {

    public enum State { CHECKING, ON, REFUSED, HIDDEN }

    /**
     * @param reason    why it was refused, or taken off by our team
     * @param hiddenFor what somebody told us, while it is hidden for that
     * @param fineMe    our team put it back once: "This is me" can't hide it by itself any more; fineMinor: nor "under 18"
     */
    public record Photo(UUID id, UUID shopId, UUID ownerId, UUID fileId, UUID serviceId, State state, CardRefusal reason,
                        PhotoReport hiddenFor, Instant hiddenAt, boolean fineMe, boolean fineMinor, String reply, Instant repliedAt,
                        UUID checkId, boolean removed) {

        /** A guard our team's look put on it. */
        public boolean fine(PhotoReport why) {
            return why == PhotoReport.ME && fineMe || why == PhotoReport.UNDER_18 && fineMinor;
        }
    }

    private static final String COLUMNS = "p.id, p.shop_id, p.owner_id, p.file_id, p.service_id, p.state, p.reason, p.hidden_for, p.hidden_at, "
            + "p.fine_me, p.fine_minor, p.reply, p.replied_at, p.check_id, p.removed_at IS NOT NULL AS removed";

    private final JdbcTemplate jdbc;

    public WorkPhotoStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** In the order to show them. */
    public List<Photo> of(UUID shopId) {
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

    // ---------- what becomes of it: the caller holds its row ----------

    public void on(UUID id) {
        jdbc.update("UPDATE salon_work_photos SET state = 'ON', reason = NULL, hidden_for = NULL, hidden_at = NULL, reply = NULL, "
                + "replied_at = NULL WHERE id = ?", id);
    }

    /** Being checked again: the owner says a refusal is a mistake. */
    public void checking(UUID id) {
        jdbc.update("UPDATE salon_work_photos SET state = 'CHECKING', reason = NULL WHERE id = ?", id);
    }

    public void refused(UUID id, CardRefusal why) {
        jdbc.update("UPDATE salon_work_photos SET state = 'REFUSED', reason = ?, hidden_for = NULL, hidden_at = NULL WHERE id = ?", why.name(),
                id);
    }

    public void hide(UUID id, PhotoReport why, Instant now) {
        jdbc.update("UPDATE salon_work_photos SET state = 'HIDDEN', reason = NULL, hidden_for = ?, hidden_at = ? WHERE id = ?", why.name(),
                AppointmentStore.at(now), id);
    }

    /** Our team looked and it is fine: what was said of it can't hide it by itself again. */
    public void fine(UUID id) {
        jdbc.update("UPDATE salon_work_photos p SET fine_me = fine_me OR EXISTS (SELECT 1 FROM salon_work_photo_reports r WHERE r.photo_id = "
                + "p.id AND r.reason = 'ME'), fine_minor = fine_minor OR EXISTS (SELECT 1 FROM salon_work_photo_reports r WHERE r.photo_id = "
                + "p.id AND r.reason = 'UNDER_18') WHERE id = ?", id);
    }

    public void reply(UUID id, String words, Instant now) {
        jdbc.update("UPDATE salon_work_photos SET reply = ?, replied_at = ? WHERE id = ?", words, AppointmentStore.at(now), id);
    }

    // ---------- what customers told us ----------

    /** @param falseBefore our team found an earlier report of this person false */
    public record Report(UUID photoId, UUID userId, PhotoReport reason, boolean hid, Instant at, boolean falseBefore) {
    }

    private static final String REPORT = "SELECT r.photo_id, r.user_id, r.reason, r.hid, r.at, EXISTS (SELECT 1 FROM salon_work_photo_reports "
            + "f WHERE f.user_id = r.user_id AND f.was_false) AS false_before FROM salon_work_photo_reports r ";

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

    /** Everything told of it and not looked at yet has this verdict. */
    public int decide(UUID photoId, String verdict, Instant now) {
        return jdbc.update("UPDATE salon_work_photo_reports SET verdict = ?, was_false = was_false OR ? = 'FALSE', decided_at = ? "
                + "WHERE photo_id = ? AND verdict IS NULL", verdict, verdict, AppointmentStore.at(now), photoId);
    }

    /** Photos somebody told us of, or whose check left them to a person, that nobody decided on yet. */
    public List<Photo> forTeam(int most) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.removed_at IS NULL AND (p.id IN (SELECT photo_id FROM "
                + "salon_work_photo_reports WHERE verdict IS NULL) OR p.id IN (SELECT photo FROM salon_page_checks WHERE state = 'PERSON')) "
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
        return jdbc.query("SELECT (SELECT count(DISTINCT photo_id) FROM salon_work_photo_reports WHERE verdict IS NULL), (SELECT count(*) FROM "
                + "salon_page_checks WHERE state = 'PERSON' AND photo IS NOT NULL)", (rs, i) -> new Counts(rs.getInt(1), rs.getInt(2))).get(0);
    }

    /** Taken off or kept off in the last days, for undoing a mistake; the latest decision first. */
    public List<Photo> takenOff(Instant since, int skip, int most) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p JOIN salon_page_checks k ON k.id = p.check_id WHERE p.removed_at IS "
                + "NULL AND p.state = 'REFUSED' AND k.decided_by = 'TEAM' AND k.state = 'REFUSED' AND k.decided_at >= ? ORDER BY k.decided_at "
                + "DESC, p.id OFFSET ? LIMIT ?", (rs, i) -> photo(rs), AppointmentStore.at(since), skip, most);
    }

    /** @param urgent of them, those with nudity or a faked picture */
    public record Untold(int all, int urgent) {
    }

    /** Reports the super admins got no email about yet, marked as told. */
    public Untold takeUntold(Instant now) {
        List<String> reasons = jdbc.queryForList("UPDATE salon_work_photo_reports SET told_at = ? WHERE told_at IS NULL RETURNING reason",
                String.class, AppointmentStore.at(now));
        return new Untold(reasons.size(), (int) reasons.stream().filter(PhotoReport.NUDITY_OR_FAKE.name()::equals).count());
    }

    /** That email didn't go. */
    public void untold(Instant told) {
        jdbc.update("UPDATE salon_work_photo_reports SET told_at = NULL WHERE told_at = ?", AppointmentStore.at(told));
    }

    public record Waiting(UUID photoId, String salonName, Instant since) {
    }

    public List<Waiting> reported(int most) {
        return jdbc.query("SELECT r.photo_id, s.name, max(r.at) AS since FROM salon_work_photo_reports r JOIN shops s ON s.id = r.shop_id WHERE "
                + "r.verdict IS NULL GROUP BY r.photo_id, s.name ORDER BY since, r.photo_id LIMIT ?", (rs, i) -> new Waiting(
                rs.getObject("photo_id", UUID.class), rs.getString("name"), SalonOwnCardStore.instant(rs, "since")), most);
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

    /** All that are refused now, of a salon that closes. */
    public List<Photo> refused(UUID shopId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_work_photos p WHERE p.shop_id = ? AND p.state = 'REFUSED' AND p.removed_at IS NULL",
                (rs, i) -> photo(rs), shopId);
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

    /** A closed salon's: what was written and told of them, and the rows themselves. Their files go with the salon's others. */
    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_work_photos WHERE shop_id = ?", shopId);
    }

    /** Taken away by their owners: before {@code before}, and before {@code badBefore} when something was wrong with it. */
    public int purge(Instant before, Instant badBefore, int most) {
        return jdbc.update("DELETE FROM salon_work_photos WHERE id IN (SELECT id FROM salon_work_photos WHERE removed_at < ? AND (state IN "
                + "('ON', 'CHECKING') OR removed_at < ?) LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before),
                AppointmentStore.at(badBefore), most);
    }

    /** Reports decided before then. */
    public int purgeReports(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_work_photo_reports WHERE (photo_id, user_id) IN (SELECT photo_id, user_id FROM "
                + "salon_work_photo_reports WHERE verdict IS NOT NULL AND decided_at < ? LIMIT ? FOR UPDATE SKIP LOCKED)",
                AppointmentStore.at(before), most);
    }

    private static Photo photo(ResultSet rs) throws SQLException {
        String reason = rs.getString("reason");
        String hiddenFor = rs.getString("hidden_for");
        return new Photo(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getObject("file_id", UUID.class), rs.getObject("service_id", UUID.class), State.valueOf(rs.getString("state")),
                reason == null ? null : CardRefusal.valueOf(reason), hiddenFor == null ? null : PhotoReport.valueOf(hiddenFor),
                SalonOwnCardStore.instant(rs, "hidden_at"), rs.getBoolean("fine_me"), rs.getBoolean("fine_minor"), rs.getString("reply"),
                SalonOwnCardStore.instant(rs, "replied_at"), rs.getObject("check_id", UUID.class), rs.getBoolean("removed"));
    }

    private static Report report(ResultSet rs) throws SQLException {
        return new Report(rs.getObject("photo_id", UUID.class), rs.getObject("user_id", UUID.class),
                PhotoReport.valueOf(rs.getString("reason")), rs.getBoolean("hid"), SalonOwnCardStore.instant(rs, "at"),
                rs.getBoolean("false_before"));
    }
}
