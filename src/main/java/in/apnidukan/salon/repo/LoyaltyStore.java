package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Pro loyalty (V140): each salon's rule and its time on Pro (loyalty_settings), the visits counted (loyalty_visits, one
 * a day per customer) and the rewards (loyalty_rewards: EARNED, HELD by a visit not done yet, USED). A customer is
 * {@code who}: 'P' + the 10-digit phone (a walk-in with a number) or 'U' + the user id (an app customer). Everything
 * reads and writes the main database (a reward is used once, under its row's lock). Loyalty ends when the salon leaves Pro
 * or its owner switches it off (V325); pro_until is the one start of the 30 days for both.
 */
@Repository
public class LoyaltyStore {

    /** The default rule: every 6th visit 50% off (Premanshu, 17 Dec 2026). */
    public static final int DEFAULT_EVERY = 6;
    public static final int DEFAULT_PERCENT = 50;
    /** Loyalty.HONOUR: earned rewards are given this long after the salon left Pro (the same 30 days in SQL). */
    public static final java.time.Duration HONOUR = java.time.Duration.ofDays(30);

    /**
     * A salon's rule and time on Pro.
     * @param proFrom  when loyalty first saw it on Pro this time (visits count from then); null: never on Pro
     * @param proUntil the end of the India day loyalty ended on: it left Pro, or its owner switched loyalty off (null:
     *                 it runs, or never did); earned rewards are given 30 days after it
     * @param offFrom  when its owner last switched it off (null: never)
     * @param offUntil when he switched it on again; null while it is off
     */
    public record Settings(int every, int percent, Instant proFrom, Instant proUntil, Instant offFrom,
                           Instant offUntil) {

        /** Never switched off. */
        public Settings(int every, int percent, Instant proFrom, Instant proUntil) {
            this(every, percent, proFrom, proUntil, null, null);
        }

        /** Its owner switched loyalty off (whatever its plan is). */
        public boolean off() {
            return offFrom != null && offUntil == null;
        }

        /** Whether a visit done at {@code t} was done while loyalty was switched off, now or the last time: never counted. */
        public boolean doneWhileOff(Instant t) {
            return offFrom != null && !t.isBefore(offFrom) && (offUntil == null || t.isBefore(offUntil));
        }
    }

    /**
     * A reward of one customer: EARNED, HELD (appointmentId: the visit it is priced into) or USED.
     * @param ends when it stops being good (loyalty_reward_end, V325); null: no end is set
     */
    public record Reward(UUID id, UUID shopId, String who, int percent, String status, Instant earnedAt,
                         UUID appointmentId, Instant ends) {

        /** Without an end. */
        public Reward(UUID id, UUID shopId, String who, int percent, String status, Instant earnedAt,
                      UUID appointmentId) {
            this(id, shopId, who, percent, status, earnedAt, appointmentId, null);
        }
    }

    /** A counted visit: when, and whether it was the visit that used a reward. */
    public record Counted(Instant at, boolean reward) {
    }

    /**
     * A reward given, for the owner's list ("Rewards given"). {@code customerId}: the visit it was used on, which
     * opens that customer as on Customers (the customer page takes any of their completed visits' ids); null once the
     * walk-in's number was deleted (M11) or the salon retired (M10).
     */
    public record Given(UUID id, String name, int percent, long offPaise, LocalDate day, String barber,
                        Instant usedAt, UUID customerId) {
    }

    /**
     * A completed visit LoyaltyJob reads (from visit_follow_ups and walk_in_follow_ups, which get a row for every
     * completed online booking and every completed walk-in with a number, in the statement that completes it).
     * @param day    the visit's India date (of its start, as the Dashboard places visits)
     * @param priced a service of it has a price (its list price, so a free reward visit is still one)
     * @param reward a reward is held by or was used on this visit
     * @param doneAt when its services were over: the automatic end notes it later (completedAt)
     */
    public record Done(UUID appointmentId, UUID shopId, String who, Instant completedAt, LocalDate day,
                       boolean priced, boolean reward, Instant doneAt) {
    }

    /**
     * A held reward whose visit is over: COMPLETED (used), or CANCELLED_* / NO_SHOW (given back).
     * @param bySalon a booking the salon cancelled, or one made by phone that it took off
     */
    public record Settled(UUID rewardId, UUID appointmentId, UUID shopId, String who, String status, LocalDate day,
                          boolean bySalon) {
    }

    private final JdbcTemplate jdbc;

    public LoyaltyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- the rule and the time on Pro ----------

    public Optional<Settings> settings(UUID shopId) {
        return jdbc.query(SETTINGS, LoyaltyStore::settings, shopId).stream().findFirst();
    }

    /** As above, its row locked until the transaction ends: the owner's changes of it, one after the other. */
    public Optional<Settings> lockSettings(UUID shopId) {
        return jdbc.query(SETTINGS + " FOR UPDATE", LoyaltyStore::settings, shopId).stream().findFirst();
    }

    private static final String SETTINGS = "SELECT every_visit, percent, pro_from, pro_until, off_from, off_until "
            + "FROM loyalty_settings WHERE shop_id = ?";

    private static Settings settings(ResultSet rs, int n) throws SQLException {
        return new Settings(rs.getInt("every_visit"), rs.getInt("percent"), instant(rs, "pro_from"),
                instant(rs, "pro_until"), instant(rs, "off_from"), instant(rs, "off_until"));
    }

    /**
     * The salon is on Pro now: its row says so from {@code now} if it didn't yet (a first time, or back after leaving
     * Pro: a new start); a salon already on Pro keeps its start. Returns the row as it is after.
     * <p>
     * Back on Pro after the 30 days that followed leaving it (Loyalty.windowClosed: pro_until at or before now less
     * 30 days), every EARNED reward then open has expired (Siddharth's F1 and F6: nobody earns while off Pro): this
     * statement only moves expired_before up to the moment those 30 days closed (pro_until + 30 days, never back), in
     * O(1). Every read treats an EARNED reward earned before it as expired ({@link #openReward}, {@link
     * #freeTimesRead}, Loyalty.shown), a HELD one given back after it is deleted ({@link #giveBack}, the V245
     * trigger), and LoyaltyJob deletes them, with the visits that earned them, in batches ({@link #expireBatch}). A
     * reward earned from now on is earned at or after now, so never before it. One statement under the row's lock:
     * with two servers at once, the second finds the row already back on Pro and changes nothing. Switched off by its
     * owner: nothing changes either, whatever its plan is ({@link #switchOn} is the only way back).
     */
    public Settings onPro(UUID shopId, Instant now) {
        jdbc.update("""
                INSERT INTO loyalty_settings (shop_id, pro_from, updated_at) VALUES (?, ?, ?)
                ON CONFLICT (shop_id) DO UPDATE SET pro_from = EXCLUDED.pro_from, pro_until = NULL,
                    expired_before = CASE WHEN loyalty_settings.pro_until <= ?::timestamptz
                        THEN GREATEST(loyalty_settings.expired_before, loyalty_settings.pro_until + ?::interval)
                        ELSE loyalty_settings.expired_before END
                WHERE (loyalty_settings.pro_from IS NULL OR loyalty_settings.pro_until IS NOT NULL)
                  AND (loyalty_settings.off_from IS NULL OR loyalty_settings.off_until IS NOT NULL)
                """, shopId, at(now), at(now), at(now.minus(HONOUR)), HONOUR.toSeconds() + " seconds");
        return settings(shopId).orElseThrow();
    }

    /**
     * The salon is not on Pro (any more): its row says since when ({@code since}: when its plan changed, never before
     * its time on Pro started), if it was on Pro and didn't say so yet.
     */
    public void offPro(UUID shopId, Instant since) {
        jdbc.update("UPDATE loyalty_settings SET pro_until = GREATEST(?, pro_from) WHERE shop_id = ? "
                + "AND pro_from IS NOT NULL AND pro_until IS NULL", at(since), shopId);
    }

    /**
     * The owner switches loyalty off at {@code now}: earned rewards are given for 30 days from {@code endOfDay}, or for
     * what is left of them if it had ended already. Off already: nothing changes, so the 30 days never start again.
     */
    public void switchOff(UUID shopId, Instant now, Instant endOfDay, UUID by) {
        jdbc.update("UPDATE loyalty_settings SET off_from = ?, off_until = NULL, pro_until = coalesce(pro_until, ?), "
                + "updated_by = ?, updated_at = ? WHERE shop_id = ? AND pro_from IS NOT NULL "
                + "AND (off_from IS NULL OR off_until IS NOT NULL)", at(now), at(endOfDay), by, at(now), shopId);
    }

    /** ...and on again: from here as a return to Pro ({@link #onPro}: within the 30 days, after them). On already: nothing. */
    public void switchOn(UUID shopId, Instant now, UUID by) {
        jdbc.update("""
                UPDATE loyalty_settings SET off_until = GREATEST(off_from, ?), pro_from = ?, pro_until = NULL,
                    expired_before = CASE WHEN pro_until <= ?::timestamptz
                        THEN GREATEST(expired_before, pro_until + ?::interval) ELSE expired_before END,
                    updated_by = ?, updated_at = ?
                WHERE shop_id = ? AND off_from IS NOT NULL AND off_until IS NULL
                """, at(now), at(now), at(now.minus(HONOUR)), HONOUR.toSeconds() + " seconds", by, at(now), shopId);
    }

    /**
     * Switched off, but its 30 days don't run: only an older server, which doesn't know the switch, leaves that (it takes
     * the salon for one back on Pro). They start now.
     */
    public int endSwitchedOff(Instant endOfDay) {
        return jdbc.update("UPDATE loyalty_settings SET pro_until = ? WHERE off_from IS NOT NULL AND off_until IS NULL "
                + "AND pro_from IS NOT NULL AND pro_until IS NULL", at(endOfDay));
    }

    /** The owner's change of the two numbers (kept when the salon leaves Pro, for when it comes back). */
    public void saveRule(UUID shopId, int every, int percent, UUID by, Instant now) {
        jdbc.update("""
                INSERT INTO loyalty_settings (shop_id, every_visit, percent, updated_by, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (shop_id) DO UPDATE SET every_visit = EXCLUDED.every_visit, percent = EXCLUDED.percent,
                    updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at
                """, shopId, every, percent, by, at(now));
    }

    /** Up to {@code limit} salons loyalty thinks are on Pro, after {@code afterShop} (null: from the first). */
    public List<UUID> onProAfter(UUID afterShop, int limit) {
        return jdbc.queryForList("SELECT shop_id FROM loyalty_settings WHERE pro_from IS NOT NULL AND pro_until IS NULL "
                + "AND (?::uuid IS NULL OR shop_id > ?::uuid) ORDER BY shop_id LIMIT ?", UUID.class, afterShop,
                afterShop, limit);
    }

    // ---------- visits and rewards ----------

    /**
     * Counts a visit, once per visit and once per India day per customer; false when it was counted already, or the
     * customer has a visit counted that day.
     */
    public boolean countVisit(UUID appointmentId, UUID shopId, String who, LocalDate day, Instant at, boolean reward) {
        return jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at, reward) "
                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", appointmentId, shopId, who, day, at(at),
                reward) == 1;
    }

    /** When the customer's latest reward (of any status) was earned; null if never. */
    public Instant lastEarned(UUID shopId, String who) {
        return jdbc.query("SELECT max(earned_at) AS at FROM loyalty_rewards WHERE shop_id = ? AND who = ?",
                rs -> rs.next() ? instant(rs, "at") : null, shopId, who);
    }

    /** The customer's counted visits after {@code after} (null: all), newest first, at most {@code limit}. */
    public List<Counted> visitsAfter(UUID shopId, String who, Instant after, int limit) {
        return jdbc.query("SELECT counted_at, reward FROM loyalty_visits WHERE shop_id = ? AND who = ? "
                        + "AND (?::timestamptz IS NULL OR counted_at > ?::timestamptz) ORDER BY counted_at DESC LIMIT ?",
                (rs, n) -> new Counted(instant(rs, "counted_at"), rs.getBoolean("reward")), shopId, who, at(after),
                at(after), limit);
    }

    /**
     * The customer's open reward (EARNED or HELD), if any, also one whose end is over (Loyalty.good); {@code lock}: under
     * its row's lock (to use it).
     */
    public Optional<Reward> openReward(UUID shopId, String who, boolean lock) {
        return jdbc.query(lock ? OPEN_LOCKED : OPEN, LoyaltyStore::reward, shopId, who).stream().findFirst();
    }

    /** A reward's end (V325), of loyalty_rewards r and its salon's loyalty_settings s. */
    static final String ENDS = "loyalty_reward_end(r.good_until, r.earned_at, s.expired_before, s.pro_until)";

    private static final String REWARD = "SELECT r.id, r.shop_id, r.who, r.percent, r.status, r.earned_at, "
            + "r.appointment_id, " + ENDS + " AS ends FROM loyalty_rewards r "
            + "LEFT JOIN loyalty_settings s ON s.shop_id = r.shop_id ";
    private static final String OPEN = REWARD + "WHERE r.shop_id = ? AND r.who = ? AND r.status <> 'USED'";
    private static final String OPEN_LOCKED = OPEN + " FOR UPDATE OF r";

    /** A new reward; false when the customer has one open already (the open one stays). */
    public boolean earn(UUID shopId, String who, int percent, Instant now) {
        return jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) "
                + "VALUES (?, ?, ?, ?, 'EARNED', ?) ON CONFLICT DO NOTHING", UUID.randomUUID(), shopId, who, percent,
                at(now)) == 1;
    }

    /** The earned reward priced into a visit not done yet; false if it isn't EARNED any more. */
    public boolean hold(UUID rewardId, UUID appointmentId, UUID staffId, long offPaise) {
        return jdbc.update("UPDATE loyalty_rewards SET status = 'HELD', appointment_id = ?, staff_id = ?, "
                + "off_paise = ? WHERE id = ? AND status = 'EARNED'", appointmentId, staffId, offPaise, rewardId) == 1;
    }

    /**
     * Kavya's rewardEnds: for each of these visits holding a reward (HELD), when that reward stops being good; visits
     * whose reward has no end set (loyalty runs) aren't in the map. One indexed read, only for visits priced with one.
     */
    public java.util.Map<UUID, Instant> heldEnds(java.util.Collection<UUID> appointmentIds) {
        java.util.Map<UUID, Instant> out = new java.util.HashMap<>();
        if (appointmentIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT r.appointment_id, " + ENDS + " AS ends FROM loyalty_rewards r "
                + "LEFT JOIN loyalty_settings s ON s.shop_id = r.shop_id "
                + "WHERE r.status = 'HELD' AND r.appointment_id = ANY(?)", ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid", appointmentIds.toArray()));
                }, rs -> {
                    Instant ends = instant(rs, "ends");
                    if (ends != null) {
                        out.put(rs.getObject("appointment_id", UUID.class), ends);
                    }
                });
        return out;
    }

    /** The reward held by this visit, if any, read only (no lock). */
    public Optional<Reward> heldReadOnly(UUID appointmentId) {
        return jdbc.query(REWARD + "WHERE r.appointment_id = ? AND r.status = 'HELD'", LoyaltyStore::reward,
                appointmentId).stream().findFirst();
    }

    /** The reward held by this visit, if any, under its row's lock. */
    public Optional<Reward> heldBy(UUID appointmentId) {
        return jdbc.query(REWARD + "WHERE r.appointment_id = ? AND r.status = 'HELD' FOR UPDATE OF r",
                LoyaltyStore::reward, appointmentId).stream().findFirst();
    }

    /** A held reward's amount after its visit was priced again (moved to another time). */
    public void reheld(UUID rewardId, long offPaise) {
        jdbc.update("UPDATE loyalty_rewards SET off_paise = ? WHERE id = ? AND status = 'HELD'", offPaise, rewardId);
    }

    /**
     * A held reward back: its visit was cancelled or missed, or priced again without it (loyalty_return, V325, which the
     * cancel's trigger uses too). Back to EARNED with the end it had; expired while loyalty is on again: deleted, with the
     * visits that earned it (Siddharth's F2); a booking the salon cancelled ({@code bySalon}) after the reward's last
     * day: good for 30 more days. True when it was held.
     */
    public boolean giveBack(UUID rewardId, boolean bySalon, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT loyalty_return(?, ?, ?)", Boolean.class, rewardId,
                bySalon, at(now)));
    }

    /** A held reward used: its visit was done. */
    public boolean use(UUID rewardId, Instant at) {
        return jdbc.update("UPDATE loyalty_rewards SET status = 'USED', used_at = ? WHERE id = ? AND status = 'HELD'",
                at(at), rewardId) == 1;
    }

    /**
     * Up to {@code limit} held rewards whose visit is over (completed, cancelled or a no-show), oldest first, each
     * locked (another server's are skipped): LoyaltyJob uses or gives them back in the same transaction.
     */
    public List<Settled> heldAndOver(int limit) {
        return jdbc.query("""
                SELECT r.id, r.appointment_id, r.shop_id, r.who, a.status,
                       (a.kind = 'BOOKING' OR a.by_phone) AND a.status = 'CANCELLED_BY_SALON' AS by_salon,
                       (a.starts_at AT TIME ZONE 'Asia/Kolkata')::date AS day
                FROM loyalty_rewards r JOIN appointments a ON a.id = r.appointment_id
                WHERE r.status = 'HELD' AND a.status IN ('COMPLETED', 'CANCELLED_BY_CUSTOMER', 'CANCELLED_BY_SALON',
                                                         'NO_SHOW')
                ORDER BY r.earned_at LIMIT ? FOR UPDATE OF r SKIP LOCKED
                """, (rs, n) -> new Settled(rs.getObject("id", UUID.class), rs.getObject("appointment_id", UUID.class),
                rs.getObject("shop_id", UUID.class), rs.getString("who"), rs.getString("status"),
                rs.getObject("day", LocalDate.class), rs.getBoolean("by_salon")), limit);
    }

    /**
     * The completed visits LoyaltyJob hasn't read yet: online bookings and walk-ins with a number completed from
     * {@code from} to {@code until} (both included) and not in loyalty_seen, oldest first, at most {@code limit}. The
     * caller reads from well before its last position (LoyaltyJob.RESCAN), so a visit whose completion committed late
     * (a long automatic-end round stamps all its batches with one moment) is still found; loyalty_seen keeps each
     * visit read once.
     */
    public List<Done> unread(Instant from, Instant until, int limit) {
        return jdbc.query("""
                SELECT x.appointment_id, x.shop_id, x.who, x.completed_at,
                       (a.starts_at AT TIME ZONE 'Asia/Kolkata')::date AS day,
                       EXISTS (SELECT 1 FROM appointment_services s WHERE s.appointment_id = x.appointment_id
                               AND coalesce(s.list_price_paise, s.price_paise) > 0) AS priced,
                       EXISTS (SELECT 1 FROM loyalty_rewards r WHERE r.appointment_id = x.appointment_id) AS reward,
                       LEAST(x.completed_at, a.ends_at) AS done_at
                FROM (
                    (SELECT f.appointment_id, f.shop_id, 'U' || f.customer_id::text AS who, f.completed_at
                     FROM visit_follow_ups f
                     WHERE f.completed_at >= ? AND f.completed_at <= ?
                       AND NOT EXISTS (SELECT 1 FROM loyalty_seen n WHERE n.appointment_id = f.appointment_id)
                     ORDER BY f.completed_at, f.appointment_id LIMIT ?)
                    UNION ALL
                    (SELECT w.appointment_id, w.shop_id, 'P' || w.phone AS who, w.completed_at
                     FROM walk_in_follow_ups w
                     WHERE w.completed_at >= ? AND w.completed_at <= ?
                       AND NOT EXISTS (SELECT 1 FROM loyalty_seen n WHERE n.appointment_id = w.appointment_id)
                     ORDER BY w.completed_at, w.appointment_id LIMIT ?)
                ) x JOIN appointments a ON a.id = x.appointment_id
                ORDER BY x.completed_at, x.appointment_id LIMIT ?
                """, (rs, n) -> new Done(rs.getObject("appointment_id", UUID.class), rs.getObject("shop_id", UUID.class),
                rs.getString("who"), instant(rs, "completed_at"), rs.getObject("day", LocalDate.class),
                rs.getBoolean("priced"), rs.getBoolean("reward"), instant(rs, "done_at")),
                at(from), at(until), limit, at(from), at(until), limit, limit);
    }

    /** These completed visits were read (counted or not): never read again. */
    public void seen(java.util.Collection<UUID> appointmentIds, Instant now) {
        if (appointmentIds.isEmpty()) {
            return;
        }
        jdbc.update("INSERT INTO loyalty_seen (appointment_id, seen_at) SELECT x, ? FROM unnest(?::uuid[]) AS x "
                + "ON CONFLICT DO NOTHING", ps -> {
                    ps.setObject(1, at(now));
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", appointmentIds.toArray()));
                });
    }

    /** Read marks older than this are of no use (far behind the re-read window): at most {@code limit} go. */
    public int forgetSeen(Instant before, int limit) {
        return jdbc.update("DELETE FROM loyalty_seen WHERE ctid IN (SELECT ctid FROM loyalty_seen WHERE seen_at < ? "
                + "LIMIT ?)", at(before), limit);
    }

    /** The read position, under its row's lock (one round at a time even without the job lease). */
    public Optional<Position> lockMark() {
        return jdbc.query("SELECT done_until, done_id FROM loyalty_marks WHERE name = 'visits' FOR UPDATE",
                (rs, n) -> new Position(instant(rs, "done_until"), rs.getObject("done_id", UUID.class)))
                .stream().findFirst();
    }

    /** Where LoyaltyJob has read to: the last visit read (its completion and id). */
    public record Position(Instant at, UUID id) {
    }

    public void saveMark(Position p) {
        jdbc.update("INSERT INTO loyalty_marks (name, done_until, done_id) VALUES ('visits', ?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET done_until = EXCLUDED.done_until, done_id = EXCLUDED.done_id",
                at(p.at()), p.id());
    }

    /** The percent of the reward each of these visits holds or used (visits without one aren't in the map). */
    public java.util.Map<UUID, Integer> percents(java.util.Collection<UUID> appointmentIds) {
        java.util.Map<UUID, Integer> out = new java.util.HashMap<>();
        if (appointmentIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT appointment_id, percent FROM loyalty_rewards WHERE appointment_id = ANY(?)", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", appointmentIds.toArray()));
        }, rs -> {
            out.put(rs.getObject(1, UUID.class), rs.getInt(2));
        });
        return out;
    }

    /** How many rewards the customer was given at the salon. */
    public int given(UUID shopId, String who) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM loyalty_rewards WHERE shop_id = ? AND who = ? "
                + "AND status = 'USED'", Integer.class, shopId, who);
        return n == null ? 0 : n;
    }

    // ---------- the owner's list ----------

    /**
     * The rewards given at the salon, newest first, after ({@code afterAt}, {@code afterId}) (null: the first page),
     * at most {@code limit}: who (an online customer's name now, a walk-in's typed name on that visit), how much, the
     * visit's India day and barber.
     */
    public List<Given> given(UUID shopId, Instant afterAt, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT r.id, r.percent, coalesce(r.off_paise, 0) AS off_paise, r.used_at,
                       (a.starts_at AT TIME ZONE 'Asia/Kolkata')::date AS day,
                       CASE WHEN a.kind = 'BOOKING' THEN u.name ELSE nullif(btrim(a.guest_name), '') END AS name,
                       st.name AS barber,
                       CASE WHEN r.who LIKE 'D%' THEN NULL ELSE a.id END AS customer_id
                FROM loyalty_rewards r
                JOIN appointments a ON a.id = r.appointment_id
                LEFT JOIN users u ON u.id = a.customer_id
                LEFT JOIN salon_staff st ON st.id = a.staff_id
                WHERE r.shop_id = ? AND r.status = 'USED'
                  AND (?::timestamptz IS NULL OR (r.used_at, r.id) < (?::timestamptz, ?::uuid))
                ORDER BY r.used_at DESC, r.id DESC
                LIMIT ?
                """, (rs, n) -> new Given(rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("percent"),
                rs.getLong("off_paise"), rs.getObject("day", LocalDate.class), rs.getString("barber"),
                instant(rs, "used_at"), rs.getObject("customer_id", UUID.class)), shopId, at(afterAt), at(afterAt),
                afterId, limit);
    }

    // ---------- the expiry (Siddharth's F1) ----------

    /** A salon with rewards expired by onPro still to delete: those earned before {@code before}. */
    public record Expiring(UUID shopId, Instant before) {
    }

    /** Up to {@code limit} salons with an expiry still to finish, after {@code afterShop} (null: from the first). */
    public List<Expiring> expiring(UUID afterShop, int limit) {
        return jdbc.query("SELECT shop_id, expired_before FROM loyalty_settings WHERE expired_before IS NOT NULL "
                        + "AND (?::uuid IS NULL OR shop_id > ?::uuid) ORDER BY shop_id LIMIT ?",
                (rs, n) -> new Expiring(rs.getObject("shop_id", UUID.class), instant(rs, "expired_before")),
                afterShop, afterShop, limit);
    }

    /**
     * LoyaltyJob (in LongStatements' longer limit): up to {@code limit} of the salon's EARNED rewards earned before
     * {@code before} deleted, each with the visits that earned it (the customer's, counted up to its earning), in one
     * statement, so the count never reads those visits again. Rewards then visits (the one lock order); a reward row
     * another transaction holds is skipped (SKIP LOCKED) and goes in a later round. One still good for a while, as the
     * salon cancelled its booking (good_until), stays until that is over. Returns how many rewards went.
     */
    public int expireBatch(UUID shopId, Instant before, Instant now, int limit) {
        Integer n = jdbc.queryForObject("""
                WITH gone AS (
                    DELETE FROM loyalty_rewards r WHERE r.ctid = ANY(ARRAY(
                        SELECT x.ctid FROM loyalty_rewards x
                        WHERE x.shop_id = ? AND x.status = 'EARNED' AND x.earned_at < ?
                          AND (x.good_until IS NULL OR x.good_until <= ?)
                        LIMIT ? FOR UPDATE SKIP LOCKED))
                      AND r.status = 'EARNED'
                    RETURNING r.who, r.earned_at
                ), visits AS (
                    DELETE FROM loyalty_visits v USING gone g
                    WHERE v.shop_id = ? AND v.who = g.who AND v.counted_at <= g.earned_at
                    RETURNING 1
                )
                SELECT count(*) FROM gone""", Integer.class, shopId, at(before), at(now), limit, shopId);
        return n == null ? 0 : n;
    }

    /**
     * The salon's expiry is finished: no EARNED or HELD reward earned before {@code before} is left (a HELD one
     * stays with its booking until it is used or given back, which deletes it), so expired_before is cleared; only
     * while it is still {@code before} (a later return to Pro may have moved it). True when cleared.
     */
    public boolean expiryDone(UUID shopId, Instant before) {
        return jdbc.update("UPDATE loyalty_settings s SET expired_before = NULL WHERE s.shop_id = ? "
                + "AND s.expired_before = ? AND NOT EXISTS (SELECT 1 FROM loyalty_rewards r WHERE r.shop_id = s.shop_id "
                + "AND r.status <> 'USED' AND r.earned_at < s.expired_before)", shopId, at(before)) == 1;
    }

    // ---------- telling who holds a reward (LoyaltyEndsJob) ----------

    /** An app customer whose earned reward has a last day now. */
    public record ToTell(UUID rewardId, UUID userId, int percent, Instant ends, boolean stopped) {
    }

    /**
     * Up to {@code limit} salons, after {@code afterShop} (null: from the first), whose loyalty ended at or before
     * {@code endedBy} and that have an app customer with an earned reward, still good at {@code now}, who wasn't told since.
     * (OFFSET 0: one look into the index for each salon, never every reward at once.)
     */
    public List<UUID> endedToTell(Instant endedBy, Instant now, UUID afterShop, int limit) {
        return jdbc.queryForList("SELECT s.shop_id FROM loyalty_settings s WHERE s.pro_until <= ? AND s.pro_until > ? "
                        + "AND (?::uuid IS NULL OR s.shop_id > ?::uuid) AND EXISTS (SELECT 1 FROM loyalty_rewards r "
                        + "WHERE r.shop_id = s.shop_id AND " + TO_TELL + " OFFSET 0) ORDER BY s.shop_id LIMIT ?", UUID.class,
                at(endedBy), at(now.minus(TELL_FOR)), afterShop, afterShop, at(now.minus(NOT_AGAIN_FOR)), at(now), limit);
    }

    /** A salon's cancel can give a reward 30 more days long after loyalty ended; nobody books this far ahead. */
    private static final java.time.Duration TELL_FOR = java.time.Duration.ofDays(180);
    /** The same reward isn't announced as ending twice within so long. */
    static final java.time.Duration NOT_AGAIN_FOR = java.time.Duration.ofDays(7);

    /**
     * ix_loyalty_rewards_to_tell (V326) and still good: not told since loyalty ended this time (they are told after s.pro_until, the
     * midnight it ended), and not within {@link #NOT_AGAIN_FOR} either: an owner who taps the switch every day doesn't write to his
     * customers every day (Nikhil's N4). Later she is told, if it is still off: the true new day, never earlier than the one she knows. A reward
     * with a day of its own (good_until) keeps it whenever loyalty ends again: told once. Two parameters: now less NOT_AGAIN_FOR, now.
     */
    private static final String TO_TELL = "r.status = 'EARNED' AND coalesce(r.ends_told_at, '-infinity'::timestamptz) < least(s.pro_until, ?::timestamptz) "
            + "AND (r.ends_told_at IS NULL OR r.good_until IS NULL) AND r.who LIKE 'U%' AND " + ENDS + " > ?";

    /**
     * Up to {@code limit} of the salon's customers to tell, each reward locked (one in use is skipped: it is told later, if it
     * is given back). Nobody when loyalty is on again: the salon's row is held, so switching it on waits for the caller.
     */
    public List<ToTell> toTell(UUID shopId, Instant now, int limit) {
        List<UUID> ended = jdbc.queryForList("SELECT shop_id FROM loyalty_settings WHERE shop_id = ? "
                + "AND pro_until IS NOT NULL FOR SHARE", UUID.class, shopId);
        if (ended.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT r.id, substr(r.who, 2)::uuid AS user_id, r.percent, " + ENDS + " AS ends, "
                        + "EXISTS (SELECT 1 FROM salon_offer_mutes x WHERE x.user_id = substr(r.who, 2)::uuid "
                        + "AND x.shop_id = r.shop_id AND x.stopped_at IS NOT NULL) AS stopped "
                        + "FROM loyalty_rewards r JOIN loyalty_settings s ON s.shop_id = r.shop_id WHERE r.shop_id = ? AND "
                        + TO_TELL + " ORDER BY r.who LIMIT ? FOR UPDATE OF r SKIP LOCKED",
                (rs, n) -> new ToTell(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class),
                        rs.getInt("percent"), instant(rs, "ends"), rs.getBoolean("stopped")), shopId, at(now.minus(NOT_AGAIN_FOR)), at(now), limit);
    }

    /** Which of these rewards have no last day to tell any more: used, held by a booking, over, or loyalty is on again. */
    public java.util.Set<UUID> nothingToTell(java.util.Collection<UUID> rewardIds, Instant now) {
        if (rewardIds.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(jdbc.query("SELECT t.id FROM unnest(?::uuid[]) AS t(id) WHERE NOT EXISTS (SELECT 1 "
                + "FROM loyalty_rewards r JOIN loyalty_settings s ON s.shop_id = r.shop_id WHERE r.id = t.id "
                + "AND r.status = 'EARNED' AND s.pro_until IS NOT NULL AND " + ENDS + " > ?)", ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid", rewardIds.toArray()));
                    ps.setObject(2, at(now));
                }, (rs, n) -> rs.getObject(1, UUID.class)));
    }

    /** These rewards' customers were told, or aren't to be: once each time loyalty ends, and not within 7 days. */
    public void told(java.util.Collection<UUID> rewardIds, Instant now) {
        jdbc.update("UPDATE loyalty_rewards SET ends_told_at = ? WHERE id = ANY (?)", ps -> {
            ps.setObject(1, at(now));
            ps.setArray(2, ps.getConnection().createArrayOf("uuid", rewardIds.toArray()));
        });
    }

    // ---------- keeping only what is needed ----------

    /**
     * forgetOld's first step (F2): from the old visits (ix_loyalty_visits_counted), each with one probe for a later
     * reward of the same customer (ix_loyalty_rewards_shop_who_earned, V181), never a pass over every reward.
     * Parameters: settled before, limit.
     */
    static final String FORGET_BEFORE_LATEST_REWARD = """
            DELETE FROM loyalty_visits WHERE ctid = ANY(ARRAY(
                SELECT v.ctid FROM loyalty_visits v
                WHERE v.counted_at < ?
                  AND EXISTS (SELECT 1 FROM loyalty_rewards r WHERE r.shop_id = v.shop_id AND r.who = v.who
                              AND r.earned_at > v.counted_at)
                LIMIT ? FOR UPDATE OF v SKIP LOCKED))
            """;

    /**
     * Everything of customers with no visit counted at that salon since {@code before} (12 months: "visits count for 12
     * months after your last visit"): their visits, unused rewards and rewards used before then, at most {@code limit}
     * rows of each per call. A customer still coming keeps their rewards (a reward's place in the count stays), and a
     * walk-in's number is kept no longer than the walk-in's own rows (M5). A regular's visits counted before their
     * latest reward also go once {@code settledBefore} (a week ago) is past them: the count reads only the visits after
     * the latest reward (Loyalty.count), and the week keeps the "once a day" and "once a visit" rows while a visit of
     * that day can still be read again.
     * <p>
     * Siddharth's F3: every row it deletes is taken FOR UPDATE SKIP LOCKED, so it never waits for a row another
     * transaction holds (the expiry's rewards-then-visits, a give-back, a deleted account): it can't be part of a
     * deadlock whatever order they lock in, and a row skipped goes the next night. It also runs in LoyaltyJob's round,
     * after the expiry ({@link #expireBatch}), on one server at a time: never at the same moment as it.
     */
    public int forgetOld(Instant before, Instant settledBefore, int limit) {
        int n = jdbc.update(FORGET_BEFORE_LATEST_REWARD, at(settledBefore), limit);
        n += jdbc.update("""
                DELETE FROM loyalty_visits WHERE ctid = ANY(ARRAY(
                    SELECT v.ctid FROM loyalty_visits v WHERE v.counted_at < ?
                      AND NOT EXISTS (SELECT 1 FROM loyalty_visits x WHERE x.shop_id = v.shop_id AND x.who = v.who
                                      AND x.counted_at >= ?)
                    LIMIT ? FOR UPDATE OF v SKIP LOCKED))
                """, at(before), at(before), limit);
        n += jdbc.update("""
                DELETE FROM loyalty_rewards WHERE id = ANY(ARRAY(
                    SELECT r.id FROM loyalty_rewards r WHERE r.status = 'EARNED' AND r.earned_at < ?
                      AND NOT EXISTS (SELECT 1 FROM loyalty_visits x WHERE x.shop_id = r.shop_id AND x.who = r.who
                                      AND x.counted_at >= ?)
                    LIMIT ? FOR UPDATE OF r SKIP LOCKED))
                """, at(before), at(before), limit);
        n += jdbc.update("""
                DELETE FROM loyalty_rewards WHERE id = ANY(ARRAY(
                    SELECT r.id FROM loyalty_rewards r WHERE r.status = 'USED' AND r.used_at < ?
                      AND NOT EXISTS (SELECT 1 FROM loyalty_visits x WHERE x.shop_id = r.shop_id AND x.who = r.who
                                      AND x.counted_at >= ?)
                    LIMIT ? FOR UPDATE OF r SKIP LOCKED))
                """, at(before), at(before), limit);
        return n;
    }

    /** A deleted account: its visits counted and its rewards not used yet go (the salons' "Rewards given" stay). */
    public void forget(String who) {
        // Rewards, then visits: the one lock order (settings, rewards, visits), as the expiry and the give-back
        jdbc.update("DELETE FROM loyalty_rewards WHERE who = ? AND status <> 'USED'", who);
        jdbc.update("DELETE FROM loyalty_visits WHERE who = ?", who);
    }

    /**
     * What the customer app's free times show of loyalty (Pooja's H2), in one read: the salon's settings (null
     * without a row; expiredBefore: onPro's), the customer's EARNED reward (null without one; whether it is still
     * given is Loyalty.shown's one rule; rewardGoodUntil: its own end, if it has one; rewardEnds: its end) and their counted visits after their last reward, newest first, at most
     * {@code limit}.
     */
    public record FreeTimesRead(Integer every, Integer percent, Instant proFrom, Instant proUntil,
                                Instant expiredBefore, Integer rewardPercent, Instant rewardEarnedAt,
                                Instant rewardGoodUntil, Instant rewardEnds, Instant lastEarned,
                                List<Counted> visits) {

        public FreeTimesRead {
            visits = List.copyOf(visits);
        }
    }

    public FreeTimesRead freeTimesRead(UUID shopId, String who, int limit) {
        return jdbc.query("""
                WITH s AS (SELECT every_visit, percent, pro_from, pro_until, expired_before FROM loyalty_settings
                           WHERE shop_id = ?),
                     le AS (SELECT max(earned_at) AS at FROM loyalty_rewards WHERE shop_id = ? AND who = ?),
                     r AS (SELECT percent, earned_at, good_until FROM loyalty_rewards
                           WHERE shop_id = ? AND who = ? AND status = 'EARNED' LIMIT 1),
                     v AS (SELECT counted_at, reward FROM loyalty_visits WHERE shop_id = ? AND who = ?
                           AND counted_at > coalesce((SELECT at FROM le), '-infinity'::timestamptz)
                           ORDER BY counted_at DESC LIMIT ?)
                SELECT (SELECT every_visit FROM s) AS every_visit, (SELECT percent FROM s) AS percent,
                       (SELECT pro_from FROM s) AS pro_from, (SELECT pro_until FROM s) AS pro_until,
                       (SELECT expired_before FROM s) AS expired_before,
                       (SELECT percent FROM r) AS reward_percent, (SELECT earned_at FROM r) AS reward_earned_at,
                       (SELECT good_until FROM r) AS reward_good_until,
                       (SELECT loyalty_reward_end(r.good_until, r.earned_at, s.expired_before, s.pro_until)
                        FROM r LEFT JOIN s ON true) AS reward_ends,
                       (SELECT at FROM le) AS last_earned,
                       ARRAY(SELECT counted_at FROM v ORDER BY counted_at DESC) AS visit_at,
                       ARRAY(SELECT reward FROM v ORDER BY counted_at DESC) AS visit_reward""",
                rs -> {
                    rs.next();
                    java.sql.Timestamp[] at = (java.sql.Timestamp[]) rs.getArray("visit_at").getArray();
                    Boolean[] reward = (Boolean[]) rs.getArray("visit_reward").getArray();
                    List<Counted> visits = new java.util.ArrayList<>(at.length);
                    for (int k = 0; k < at.length; k++) {
                        visits.add(new Counted(at[k].toInstant(), Boolean.TRUE.equals(reward[k])));
                    }
                    return new FreeTimesRead((Integer) rs.getObject("every_visit"), (Integer) rs.getObject("percent"),
                            instant(rs, "pro_from"), instant(rs, "pro_until"), instant(rs, "expired_before"),
                            (Integer) rs.getObject("reward_percent"), instant(rs, "reward_earned_at"),
                            instant(rs, "reward_good_until"), instant(rs, "reward_ends"),
                            instant(rs, "last_earned"), List.copyOf(visits));
                }, shopId, shopId, who, shopId, who, shopId, who, limit);
    }

    /**
     * After the owner saved the rule: every customer of the salon with at least {@code every - 1} counted visits since
     * their last reward (within 12 months of each other and of now, as Loyalty.count) and no reward open gets theirs
     * now, at {@code percent}, so what the free times show is what the booking charges. One statement; returns how
     * many rewards it made.
     */
    public int earnDue(UUID shopId, int every, int percent, Instant now) {
        return jdbc.update("""
                INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at)
                SELECT gen_random_uuid(), ?, c.who, ?, 'EARNED', ? FROM (
                    SELECT x.who FROM (
                        SELECT v.who, v.reward,
                               sum(CASE WHEN coalesce(v.newer, ?::timestamptz) - v.counted_at > interval '365 days'
                                        THEN 1 ELSE 0 END)
                                   OVER (PARTITION BY v.who ORDER BY v.counted_at DESC ROWS UNBOUNDED PRECEDING) AS gaps
                        FROM (
                            SELECT lv.who, lv.reward, lv.counted_at,
                                   lag(lv.counted_at) OVER (PARTITION BY lv.who ORDER BY lv.counted_at DESC) AS newer
                            FROM loyalty_visits lv
                            WHERE lv.shop_id = ?
                              AND lv.counted_at > coalesce((SELECT max(r.earned_at) FROM loyalty_rewards r
                                                            WHERE r.shop_id = lv.shop_id AND r.who = lv.who),
                                                           '-infinity'::timestamptz)
                        ) v
                    ) x
                    WHERE x.gaps = 0
                    GROUP BY x.who
                    HAVING count(*) FILTER (WHERE NOT x.reward) >= ?
                ) c
                WHERE NOT EXISTS (SELECT 1 FROM loyalty_rewards o WHERE o.shop_id = ? AND o.who = c.who
                                  AND o.status <> 'USED')
                ON CONFLICT DO NOTHING
                """, shopId, percent, at(now), at(now), shopId, every - 1, shopId);
    }

    /**
     * M11: support deletes a walk-in's number at one salon ({@code who} = 'P' + the number): its counted visits and its
     * rewards not used yet go; the salon's "Rewards given" keep their rows without the number (who becomes 'D' + the
     * row's id). Returns how many rows went or lost the number.
     */
    public int forgetAt(UUID shopId, String who) {
        // Rewards, then visits: the one lock order (settings, rewards, visits)
        int n = jdbc.update("DELETE FROM loyalty_rewards WHERE shop_id = ? AND who = ? AND status <> 'USED'", shopId, who);
        n += jdbc.update("UPDATE loyalty_rewards SET who = 'D' || id::text WHERE shop_id = ? AND who = ?", shopId, who);
        n += jdbc.update("DELETE FROM loyalty_visits WHERE shop_id = ? AND who = ?", shopId, who);
        return n;
    }

    /**
     * M10: a closed salon's loyalty: every counted visit and unused reward goes, and the rewards given keep no customer
     * (who becomes 'D' + the row's id: walk-ins' numbers are in it).
     */
    public void retire(UUID shopId) {
        // Rewards, then visits: the one lock order (settings, rewards, visits)
        jdbc.update("DELETE FROM loyalty_rewards WHERE shop_id = ? AND status <> 'USED'", shopId);
        jdbc.update("UPDATE loyalty_rewards SET who = 'D' || id::text WHERE shop_id = ? AND who NOT LIKE 'D%'",
                shopId);
        jdbc.update("DELETE FROM loyalty_visits WHERE shop_id = ?", shopId);
    }

    // ---------- rows ----------

    private static Reward reward(ResultSet rs, int n) throws SQLException {
        return new Reward(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class), rs.getString("who"),
                rs.getInt("percent"), rs.getString("status"), instant(rs, "earned_at"),
                rs.getObject("appointment_id", UUID.class), instant(rs, "ends"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime at(Instant t) {
        return AppointmentStore.at(t);
    }

}
