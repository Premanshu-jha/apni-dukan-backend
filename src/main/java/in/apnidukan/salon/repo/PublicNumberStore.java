package in.apnidukan.salon.repo;

import in.apnidukan.common.context.NumberNeeded;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Owners' answers to "Which number can customers call?" (salon_public_numbers, V304). */
@Repository
public class PublicNumberStore {

    /**
     * @param same   the number he signs in with
     * @param number another one, confirmed; null: none yet
     * @param next   the one that waits for its code, or for our team's call when it is a landline
     * @param takenBack he wants none any more: our team took it off when he wrote to us
     */
    public record Answer(UUID shopId, UUID ownerId, boolean same, String number, boolean landline, String next, boolean nextLandline,
                         Instant nextAt, boolean refused, boolean takenBack) {

        /** There is a number customers can have. */
        public boolean settled() {
            return same || number != null;
        }
    }

    private final JdbcTemplate jdbc;

    public PublicNumberStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Answer> of(UUID shopId) {
        return jdbc.query("SELECT * FROM salon_public_numbers WHERE shop_id = ?", (rs, i) -> new Answer(rs.getObject("shop_id", UUID.class),
                rs.getObject("owner_id", UUID.class), rs.getBoolean("same"), rs.getString("number"), rs.getBoolean("landline"),
                rs.getString("next_number"), rs.getBoolean("next_landline"), SalonOwnCardStore.instant(rs, "next_at"),
                rs.getBoolean("refused"), rs.getObject("taken_back_at") != null), shopId).stream().findFirst();
    }

    /** The answer of the owner the salon has now, once there is a number: never one of somebody who left. */
    public Optional<Answer> settled(UUID shopId) {
        return of(shopId).filter(Answer::settled).filter(a -> !jdbc.queryForList("SELECT 1 FROM shop_members WHERE shop_id = ? AND user_id "
                + "= ? AND role = 'OWNER'", Integer.class, shopId, a.ownerId()).isEmpty());
    }

    /** Another owner's answer, from before a hand-over, is gone first. The caller holds the owner. */
    private void begin(UUID shopId, UUID ownerId, Instant now) {
        jdbc.update("DELETE FROM salon_public_numbers WHERE shop_id = ? AND owner_id <> ?", shopId, ownerId);
        jdbc.update("INSERT INTO salon_public_numbers (shop_id, owner_id, answered_at) VALUES (?, ?, ?) ON CONFLICT (shop_id) DO NOTHING",
                shopId, ownerId, AppointmentStore.at(now));
    }

    public void same(UUID shopId, UUID ownerId, Instant now) {
        begin(shopId, ownerId, now);
        jdbc.update("UPDATE salon_public_numbers SET same = true, number = NULL, landline = false, confirmed_at = NULL, confirmed_by = NULL, "
                + "next_number = NULL, next_landline = false, next_at = NULL, refused = false, taken_back_at = NULL, answered_at = ? WHERE shop_id = "
                + "?", AppointmentStore.at(now), shopId);
    }

    /**
     * No number any more, neither the one customers see nor the one that waits, and nothing of before brings one back. The caller holds the
     * owner. A salon live before the rule doesn't go on without one until its day: its owner knows what taking it back means.
     */
    public void takeBack(UUID shopId, UUID ownerId, Instant now) {
        begin(shopId, ownerId, now);
        jdbc.update("UPDATE salon_public_numbers SET same = false, number = NULL, landline = false, confirmed_at = NULL, confirmed_by = NULL, "
                + "next_number = NULL, next_landline = false, next_at = NULL, refused = false, taken_back_at = ? WHERE shop_id = ?",
                AppointmentStore.at(now), shopId);
        jdbc.update("DELETE FROM salon_number_grace WHERE shop_id = ?", shopId);
    }

    /** Waits; the same landline again keeps its place in our team's list. */
    public void next(UUID shopId, UUID ownerId, String number, boolean landline, Instant now) {
        begin(shopId, ownerId, now);
        jdbc.update("UPDATE salon_public_numbers SET next_at = CASE WHEN next_number = ? AND next_landline = ? THEN next_at ELSE ? END, "
                        + "next_number = ?, next_landline = ?, refused = false, taken_back_at = NULL, answered_at = ? WHERE shop_id = ?", number, landline,
                AppointmentStore.at(now), number, landline, AppointmentStore.at(now), shopId);
    }

    /** The waiting number is the salon's from now on, if it is still this one. @param by who of our team called; null: a code */
    public boolean confirmed(UUID shopId, String number, UUID by, Instant now) {
        return jdbc.update("UPDATE salon_public_numbers SET same = false, number = next_number, landline = next_landline, confirmed_at = ?, "
                + "confirmed_by = ?, next_number = NULL, next_landline = false, next_at = NULL WHERE shop_id = ? AND next_number = ?",
                AppointmentStore.at(now), by, shopId, number) == 1;
    }

    /** The same for a landline only: our team never confirms a mobile number, whose code shows more. */
    public boolean confirmedLandline(UUID shopId, String number, UUID by, Instant now) {
        return of(shopId).filter(Answer::nextLandline).isPresent() && confirmed(shopId, number, by, now);
    }

    /** Our team called a landline that isn't the salon's. */
    public boolean refused(UUID shopId, String number) {
        return jdbc.update("UPDATE salon_public_numbers SET next_number = NULL, next_landline = false, next_at = NULL, refused = true "
                + "WHERE shop_id = ? AND next_number = ? AND next_landline", shopId, number) == 1;
    }

    /** What waiting for our call means for the salon. */
    public enum Urgency {
        /** It takes no online bookings until we called. */
        STOPPED,
        /** It was live before the rule: the same from the day for everybody. */
        UNTIL_THE_DAY,
        /** Customers see another number meanwhile, it isn't live, or nobody needs one yet. */
        NONE
    }

    public record ToCall(UUID shopId, String salonName, long shopCode, String number, Instant since, Urgency urgency) {
    }

    /** Whose bookings have stopped first, then those with a day ahead, then the rest; the longest waiting first in each. */
    public List<ToCall> toCall(NumberNeeded needed, int skip, int most) {
        String who = needed.who().name();
        return jdbc.query("SELECT x.* FROM (SELECT n.shop_id, s.name, s.shop_code, n.next_number, n.next_at, CASE WHEN ? = 'NOBODY' OR s.status "
                + "<> 'APPROVED' OR " + NumberNeeded.HAS + "s.id) THEN 'NONE' WHEN ? = 'NEW_SALONS' AND " + NumberNeeded.LIVE_BEFORE
                + "s.id) THEN 'UNTIL_THE_DAY' ELSE 'STOPPED' END AS urgency FROM salon_public_numbers n JOIN shops s ON s.id = n.shop_id "
                + "WHERE n.next_landline AND n.next_number IS NOT NULL) x ORDER BY CASE x.urgency WHEN 'STOPPED' THEN 0 WHEN 'UNTIL_THE_DAY' "
                + "THEN 1 ELSE 2 END, x.next_at, x.shop_id OFFSET ? LIMIT ?",
                (rs, i) -> new ToCall(rs.getObject("shop_id", UUID.class), rs.getString("name"), rs.getLong("shop_code"),
                        rs.getString("next_number"), SalonOwnCardStore.instant(rs, "next_at"),
                        Urgency.valueOf(rs.getString("urgency"))), who, needed.version(), who, skip, most);
    }

    public int waiting() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_public_numbers WHERE next_landline AND next_number IS NOT NULL",
                Integer.class);
        return n == null ? 0 : n;
    }

    /** He left the salon, or deleted his account: his number goes with him. */
    public void forgetOwner(UUID shopId, UUID ownerId) {
        jdbc.update("DELETE FROM salon_public_numbers WHERE shop_id = ? AND owner_id = ?", shopId, ownerId);
        jdbc.update("DELETE FROM salon_number_notices WHERE shop_id = ? AND owner_id = ?", shopId, ownerId);
    }

    // ---------- salons live before the rule (NumberNeeded) ----------

    public boolean liveBefore(UUID shopId) {
        return !jdbc.queryForList("SELECT 1 FROM salon_number_grace WHERE shop_id = ?", Integer.class, shopId).isEmpty();
    }

    /** Approved before anybody could answer. */
    public void wasLiveBefore(UUID shopId) {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?) ON CONFLICT DO NOTHING", shopId);
    }

    /**
     * Every salon approved before then that isn't on the list of those live before, whichever version of the server approved it (V309 lists
     * them once, and an older server can't). Never one whose owner took his number back: he knows that bookings stop. @param policy null: nobody
     * could answer yet, so all of them
     */
    public int keepLiveBefore(Instant policy) {
        int missing = jdbc.update("INSERT INTO salon_number_grace (shop_id) SELECT s.id FROM shops s WHERE s.type = 'SALON' AND s.ever_approved AND "
                + "s.status <> 'CLOSED' AND NOT EXISTS (SELECT 1 FROM salon_number_grace g WHERE g.shop_id = s.id) AND NOT EXISTS (SELECT 1 FROM "
                + "salon_public_numbers b WHERE b.shop_id = s.id AND b.taken_back_at IS NOT NULL) AND (?::timestamptz IS NULL OR "
                + "EXISTS (SELECT 1 FROM shop_events e WHERE e.shop_id = s.id AND e.event = 'APPROVED' AND e.at < ?::timestamptz)) "
                + "ON CONFLICT DO NOTHING", policy == null ? null : AppointmentStore.at(policy), policy == null ? null : AppointmentStore.at(policy));
        // One taken back at the very moment that statement ran couldn't be seen by it: this one, or the next round's, does
        jdbc.update("DELETE FROM salon_number_grace g USING salon_public_numbers b WHERE b.shop_id = g.shop_id AND b.taken_back_at IS NOT NULL");
        return missing;
    }

    // ---------- telling owners (NumberNotices) ----------

    public enum Told { NOTICE, REMINDER }

    /**
     * @param liveBefore it goes on taking bookings until the day for everybody
     * @param waiting    he chose a landline that our team hasn't called yet
     */
    public record Untold(UUID shopId, UUID ownerId, boolean liveBefore, boolean waiting) {
    }

    private static final String UNTOLD = "SELECT x.* FROM (SELECT s.id, m.user_id, " + NumberNeeded.LIVE_BEFORE + "s.id) AS live_before, EXISTS (SELECT 1 FROM "
            + "salon_public_numbers w WHERE w.shop_id = s.id AND w.owner_id = m.user_id AND w.next_landline AND w.next_number IS NOT NULL) AS "
            + "waiting FROM "
            + "shops s JOIN shop_members m ON m.shop_id = s.id AND m.role = 'OWNER' WHERE s.type = 'SALON' AND s.status = 'APPROVED' AND NOT "
            + "EXISTS (SELECT 1 FROM salon_number_notices n WHERE n.shop_id = s.id AND n.owner_id = m.user_id AND n.kind = ? AND n.about = ?) "
            + "AND NOT EXISTS (SELECT 1 FROM salon_public_numbers b WHERE b.shop_id = s.id AND b.owner_id = m.user_id AND b.taken_back_at IS "
            + "NOT NULL) AND NOT " + NumberNeeded.HAS + "s.id)) x WHERE (x.live_before OR NOT ?) AND (NOT x.waiting OR ?) ORDER BY x.id LIMIT ?";

    /**
     * Live salons without a number whose present owner wasn't told this yet. One whose landline waits for our own team's call did his part:
     * he gets only the reminder, before he would lose bookings because of us. Who took his number back is told nothing: he knows.
     * @param version    of the policy, as NumberNeeded.HAS wants it
     * @param onlyBefore only those live before the rule
     */
    public List<Untold> untold(Told what, LocalDate about, String version, boolean onlyBefore, int most) {
        return jdbc.query(UNTOLD, (rs, i) -> new Untold(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getBoolean(3),
                rs.getBoolean(4)), what.name(), about, version, onlyBefore, what == Told.REMINDER, most);
    }

    /** False: another server was first. */
    public boolean told(Untold who, Told what, LocalDate about, Instant now) {
        return jdbc.update("INSERT INTO salon_number_notices (shop_id, owner_id, kind, about, sent_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO "
                + "NOTHING", who.shopId(), who.ownerId(), what.name(), about, AppointmentStore.at(now)) == 1;
    }

    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_number_grace WHERE shop_id = ?", shopId);
        jdbc.update("DELETE FROM salon_number_notices WHERE shop_id = ?", shopId);
        jdbc.update("DELETE FROM salon_public_numbers WHERE shop_id = ?", shopId);
    }
}
