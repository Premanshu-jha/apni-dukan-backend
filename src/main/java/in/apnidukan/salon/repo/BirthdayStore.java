package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Birthdays (V123), day and month only, never the year: walk-ins' (walk_in_birthdays, one per number per salon, kept
 * only with a yes under the current words) and app customers' (user_birthdays), and the wishes sent (birthday_sent,
 * once per salon, person and year).
 */
@Repository
public class BirthdayStore {

    private final JdbcTemplate jdbc;

    public BirthdayStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- walk-ins ----------

    public void saveWalkIn(UUID shopId, String phone, MonthDay day, UUID by, Instant now) {
        jdbc.update("""
                        INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (shop_id, phone) DO UPDATE SET month = excluded.month, day = excluded.day,
                            added_by = excluded.added_by, added_at = excluded.added_at""",
                shopId, phone, day.getMonthValue(), day.getDayOfMonth(), by, at(now));
    }

    public Optional<MonthDay> walkIn(UUID shopId, String phone) {
        return jdbc.query("SELECT month, day FROM walk_in_birthdays WHERE shop_id = ? AND phone = ?",
                (rs, i) -> MonthDay.of(rs.getInt(1), rs.getInt(2)), shopId, phone).stream().findFirst();
    }

    /** Removes this salon's birthday for the number; whether there was one. */
    public boolean deleteWalkIn(UUID shopId, String phone) {
        return jdbc.update("DELETE FROM walk_in_birthdays WHERE shop_id = ? AND phone = ?", shopId, phone) == 1;
    }

    /** The number replied STOP: its birthdays at every salon go (M4). */
    public int deleteForPhone(String phone) {
        return jdbc.update("DELETE FROM walk_in_birthdays WHERE phone = ?", phone);
    }

    /**
     * Birthdays whose number has no walk-in row left at that salon (the number went: a cancelled or no-show walk-in,
     * the 12-month delete, support deleting it): the birthday goes with it (M10). Up to {@code limit}.
     */
    /**
     * Every walk-in birthday, up to {@code limit} (Siddharth's L4, Sneha's M3): this code never writes one (V270 erased
     * them, DPDP s. 8(7)), but a server from before this round still does during the switch or after a rollback. The
     * salons' "wished this year" marks for numbers go with them. Returns how many birthdays went.
     */
    public int eraseWalkInBirthdays(int limit) {
        int n = jdbc.update("DELETE FROM walk_in_birthdays WHERE (shop_id, phone) IN (SELECT shop_id, phone FROM "
                + "walk_in_birthdays LIMIT ?)", limit);
        if (n > 0) {
            jdbc.update("DELETE FROM birthday_sent WHERE who LIKE 'P%'");
        }
        return n;
    }

    public int deleteOrphans(int limit) {
        return jdbc.update("""
                DELETE FROM walk_in_birthdays b WHERE (b.shop_id, b.phone) IN (
                    SELECT x.shop_id, x.phone FROM walk_in_birthdays x
                    WHERE NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.shop_id = x.shop_id
                                      AND w.phone = x.phone)
                    LIMIT ?)""", limit);
    }

    /** A closed salon's walk-in birthdays: deleted, and returned for the locked copy (M10). */
    public List<Map<String, Object>> retire(UUID shopId) {
        return jdbc.query("DELETE FROM walk_in_birthdays WHERE shop_id = ? RETURNING phone, month, day",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("phone", rs.getString(1));
                    m.put("month", rs.getInt(2));
                    m.put("day", rs.getInt(3));
                    return m;
                }, shopId);
    }

    /** A walk-in birthday that is today (with 29 February on the 28th in other years). */
    public record WalkInBirthday(UUID shopId, String phone) {
    }

    /**
     * Up to {@code limit} walk-in birthdays on {@code today} not wished yet this year, by salon, at live salons only
     * (APPROVED: a suspended, sent-back or closed salon wishes no one, and isn't marked as having wished: Nikhil's N2).
     */
    public List<WalkInBirthday> walkInsToWish(LocalDate today, int limit) {
        return jdbc.query("""
                        SELECT b.shop_id, b.phone FROM walk_in_birthdays b
                        JOIN shops s ON s.id = b.shop_id AND s.status = 'APPROVED'
                        WHERE ((b.month = ? AND b.day = ?) OR (? AND b.month = 2 AND b.day = 29))
                          AND NOT EXISTS (SELECT 1 FROM birthday_sent s WHERE s.shop_id = b.shop_id
                                          AND s.who = 'P' || b.phone AND s.year = ?)
                        ORDER BY b.shop_id, b.phone LIMIT ?""",
                (rs, i) -> new WalkInBirthday(rs.getObject(1, UUID.class), rs.getString(2)),
                today.getMonthValue(), today.getDayOfMonth(), feb28OfCommonYear(today), today.getYear(), limit);
    }

    // ---------- app customers ----------

    public void saveUser(UUID userId, MonthDay day, Instant now) {
        jdbc.update("""
                        INSERT INTO user_birthdays (user_id, month, day, updated_at) VALUES (?, ?, ?, ?)
                        ON CONFLICT (user_id) DO UPDATE SET month = excluded.month, day = excluded.day,
                            updated_at = excluded.updated_at""",
                userId, day.getMonthValue(), day.getDayOfMonth(), at(now));
    }

    public Optional<MonthDay> user(UUID userId) {
        return jdbc.query("SELECT month, day FROM user_birthdays WHERE user_id = ?",
                (rs, i) -> MonthDay.of(rs.getInt(1), rs.getInt(2)), userId).stream().findFirst();
    }

    public boolean deleteUser(UUID userId) {
        return jdbc.update("DELETE FROM user_birthdays WHERE user_id = ?", userId) == 1;
    }

    /** An app customer's birthday today, and a salon where they completed a visit in the last 12 months. */
    /** @param phone their number (the queue's key for the day's order); {@code language}: what they read, null: English */
    public record UserBirthday(UUID userId, UUID shopId, String salonName, String phone, String language) {
    }

    /**
     * Up to {@code limit} (customer, salon) pairs to wish today: the customer's birthday is today, they completed a
     * visit at that live salon since {@code since} (a booking of the account, or a walk-in with its number added after
     * the account was made: Premanshu, 21 Dec 2026), they don't work there, their account isn't deleted, they
     * haven't stopped that salon's messages (V284; not marked, so starting again the same day still brings it), and that
     * salon hasn't wished them this year. The day's order, spacing and limit are the queue's (APP_WISH).
     */
    public List<UserBirthday> usersToWish(LocalDate today, Instant since, int limit) {
        return jdbc.query("""
                        SELECT DISTINCT b.user_id, v.shop_id, s.name, u.phone, u.language FROM user_birthdays b
                        JOIN users u ON u.id = b.user_id AND u.deleted_at IS NULL
                        JOIN LATERAL (
                            SELECT a.shop_id FROM appointments a WHERE a.customer_id = b.user_id
                              AND a.status = 'COMPLETED' AND a.ends_at >= ?
                            UNION
                            SELECT w.shop_id FROM walk_in_contacts w JOIN appointments a ON a.id = w.appointment_id
                            WHERE w.phone = u.phone AND a.status = 'COMPLETED' AND a.ends_at >= ?
                              AND w.created_at > u.created_at) v ON true
                        JOIN shops s ON s.id = v.shop_id AND s.status = 'APPROVED'
                        WHERE ((b.month = ? AND b.day = ?) OR (? AND b.month = 2 AND b.day = 29))
                          AND NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.user_id = b.user_id
                                          AND m.shop_id = v.shop_id)
                          AND NOT EXISTS (SELECT 1 FROM salon_offer_mutes z WHERE z.user_id = b.user_id
                                          AND z.shop_id = v.shop_id AND z.stopped_at IS NOT NULL)
                          AND NOT EXISTS (SELECT 1 FROM birthday_sent x WHERE x.shop_id = v.shop_id
                                          AND x.who = 'U' || b.user_id::text AND x.year = ?)
                        ORDER BY b.user_id, v.shop_id LIMIT ?""",
                (rs, i) -> new UserBirthday(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), rs.getString(4), rs.getString(5)),
                at(since), at(since), today.getMonthValue(), today.getDayOfMonth(), feb28OfCommonYear(today),
                today.getYear(), limit);
    }

    // ---------- wishes ----------

    /** Marks the wish as done for this year; false when another server (or an earlier round) did it first. */
    public boolean markWished(UUID shopId, String who, int year, Instant now) {
        return jdbc.update("INSERT INTO birthday_sent (shop_id, who, year, sent_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT DO NOTHING", shopId, who, year, at(now)) == 1;
    }

    /** When this salon last wished this person ("P" + phone, "U" + user id), or null. */
    public Instant lastWished(UUID shopId, String who) {
        return jdbc.query("SELECT max(sent_at) FROM birthday_sent WHERE shop_id = ? AND who = ?",
                rs -> {
                    if (!rs.next()) {
                        return null;
                    }
                    OffsetDateTime t = rs.getObject(1, OffsetDateTime.class);
                    return t == null ? null : t.toInstant();
                }, shopId, who);
    }

    /** M11: this salon's wish records for the number ('P' + it: who and when a wish went). */
    public void forgetWishes(UUID shopId, String phone) {
        jdbc.update("DELETE FROM birthday_sent WHERE shop_id = ? AND who = ?", shopId, "P" + phone);
    }

    /** M10: a closed salon's wish records for walk-ins' numbers. */
    public void retireWishes(UUID shopId) {
        jdbc.update("DELETE FROM birthday_sent WHERE shop_id = ? AND who LIKE 'P%'", shopId);
    }

    /**
     * Wish records of numbers the salon holds no walk-in row for any more (M5 and the like: Pooja's P2), up to
     * {@code limit}; returns how many went.
     */
    public int deleteOrphanWishes(int limit) {
        return jdbc.update("""
                DELETE FROM birthday_sent s WHERE (s.shop_id, s.who, s.year) IN (
                    SELECT x.shop_id, x.who, x.year FROM birthday_sent x WHERE x.who LIKE 'P%'
                      AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.shop_id = x.shop_id
                                      AND w.phone = substr(x.who, 2))
                    LIMIT ?)""", limit);
    }

    /** Wishes of years before {@code beforeYear}: forgotten (only this year's stop a second wish). */
    public int forgetOld(int beforeYear) {
        return jdbc.update("DELETE FROM birthday_sent WHERE year < ?", beforeYear);
    }

    /** 28 February in a year without a 29th: the day 29 February birthdays are wished. */
    static boolean feb28OfCommonYear(LocalDate today) {
        return today.getMonthValue() == 2 && today.getDayOfMonth() == 28 && !today.isLeapYear();
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
