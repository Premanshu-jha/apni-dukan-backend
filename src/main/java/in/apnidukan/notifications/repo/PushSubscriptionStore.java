package in.apnidukan.notifications.repo;

import in.apnidukan.notifications.domain.PushSubscription;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The push_subscriptions table: one row per device that allowed notifications (a browser or an installed app). Nikhil's
 * F1: a device trimmed off the ten or signed out everywhere is moved to push_devices_retired (same id) and kept 30
 * days, for the account-moved message only ({@link #beforeMove}); nothing else ever reads it.
 */
@Repository
public class PushSubscriptionStore {

    private final JdbcTemplate jdbc;

    public PushSubscriptionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Saves this device for this person. A device address is unique: if someone else signed in on the same browser
     * before, the address now belongs to this person (the browser keeps one address per site).
     */
    public void save(UUID userId, String endpoint, String p256dh, String auth, Instant now) {
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbc.update("""
                        INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, created_at,
                                                        first_registered_at)
                        VALUES (?, ?, ?, ?, ?, ?, """ + FIRST + """
                        )
                        ON CONFLICT (endpoint) DO UPDATE
                        SET user_id = EXCLUDED.user_id, p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth,
                            kind = 'WEB', created_at = EXCLUDED.created_at, """ + KEEP_FIRST,
                UUID.randomUUID(), userId, endpoint, p256dh, auth, at, userId, endpoint, at);
        forgetRetired(endpoint);
    }

    /**
     * Nikhil's F1b: when the device was first registered for its person: kept when it registers again (the apps
     * send theirs after every sign-in), and taken from its retired copy when it comes back after a sign-out; new for
     * a person the device moves to.
     */
    private static final String FIRST = """
            COALESCE((SELECT min(COALESCE(r.first_registered_at, r.created_at)) FROM push_devices_retired r
                      WHERE r.user_id = ? AND r.endpoint = ?), ?)""";
    private static final String KEEP_FIRST = """
            first_registered_at = CASE WHEN push_subscriptions.user_id = EXCLUDED.user_id
                THEN COALESCE(push_subscriptions.first_registered_at, push_subscriptions.created_at)
                ELSE EXCLUDED.first_registered_at END""";

    /** Registered again (by this person or another): no longer one of anyone's retired devices. */
    private void forgetRetired(String endpoint) {
        jdbc.update("DELETE FROM push_devices_retired WHERE endpoint = ?", endpoint);
    }

    /** Whether this endpoint (or app token) is one of this person's devices now (registering it again is no new one). */
    public boolean isActive(UUID userId, String endpoint) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM push_subscriptions WHERE user_id = ? "
                + "AND endpoint = ?)", Boolean.class, userId, endpoint);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * Saves this installed app (its FCM token) for this person. Like a browser's address, a token is unique: if
     * someone else signed in on the same phone before, the token now belongs to this person.
     */
    public void saveApp(UUID userId, String token, Instant now) {
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbc.update("""
                        INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at,
                                                        first_registered_at)
                        VALUES (?, ?, ?, NULL, NULL, 'APP', ?, """ + FIRST + """
                        )
                        ON CONFLICT (endpoint) DO UPDATE
                        SET user_id = EXCLUDED.user_id, p256dh = NULL, auth = NULL, kind = 'APP',
                            created_at = EXCLUDED.created_at, """ + KEEP_FIRST,
                UUID.randomUUID(), userId, token, at, userId, token, at);
        forgetRetired(token);
    }

    /**
     * Keeps the person's {@code keep} devices (browsers and apps together): the newest registered go first... except
     * that (Nikhil's F1c) a device first registered before {@code signedInAt}, the sign-in registering one now, is
     * never pushed off to make room for that sign-in's devices: someone who took the number over can't push the
     * owner's phone off the account. Nikhil's N1: nor is {@code registering}, the device registering now (the
     * owner's new phone stays on), so with ten held there can be eleven. The others past {@code keep}, oldest
     * registered first, are pushed off and kept 90 days (TRIMMED) for the account-moved message. {@code signedInAt}
     * null: no device is held back.
     * <p>Siddharth's L1: the DELETE checks user_id too. Its rows are picked by id from the statement's snapshot; if
     * another request moves one of those devices to someone else meanwhile (a sign-in on that browser: ON CONFLICT
     * keeps the row id), Postgres re-checks the WHERE on the row's new version, and only user_id leaves it alone.
     */
    public void trim(UUID userId, int keep, Instant signedInAt, String registering, Instant now) {
        OffsetDateTime before = OffsetDateTime.ofInstant(signedInAt == null ? Instant.EPOCH : signedInAt,
                ZoneOffset.UTC);
        jdbc.update("""
                WITH ranked AS (
                    SELECT id, COALESCE(first_registered_at, created_at) < ? OR endpoint = ? AS held,
                           row_number() OVER (ORDER BY (COALESCE(first_registered_at, created_at) < ?
                                                        OR endpoint = ?) DESC, created_at DESC, id) AS n
                    FROM push_subscriptions WHERE user_id = ?),
                gone AS (
                    DELETE FROM push_subscriptions
                    WHERE user_id = ? AND id IN (SELECT id FROM ranked WHERE n > ? AND NOT held)
                    RETURNING id, user_id, endpoint, p256dh, auth, kind, created_at, first_registered_at)
                """ + RETIRE, before, registering, before, registering, userId, userId, keep,
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC), "TRIMMED");
        // Nikhil's last Lows: a hard cap of HARD_CAP live devices (devices held from earlier sign-ins add up sign-in
        // after sign-in): past it the held one registered longest ago goes, never the one registering
        jdbc.update("""
                WITH ranked AS (
                    SELECT id, endpoint = ? AS registering,
                           row_number() OVER (ORDER BY (endpoint = ?) DESC, created_at DESC, id) AS n
                    FROM push_subscriptions WHERE user_id = ?),
                gone AS (
                    DELETE FROM push_subscriptions
                    WHERE user_id = ? AND id IN (SELECT id FROM ranked WHERE n > ? AND NOT registering)
                    RETURNING id, user_id, endpoint, p256dh, auth, kind, created_at, first_registered_at)
                """ + RETIRE, registering, registering, userId, userId, HARD_CAP,
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC), "TRIMMED");
    }

    /** At most this many live devices per person, held ones included (the ten, plus those held by F1c and N1). */
    public static final int HARD_CAP = 15;
    /** The most recently registered devices from before the acting sign-in that a security message always reaches. */
    public static final int RECENT_BEFORE = 10;

    /** Retires the rows of the CTE {@code gone}: parameters retired_at, then reason (TRIMMED or SIGNED_OUT). */
    private static final String RETIRE = """
            INSERT INTO push_devices_retired (id, user_id, endpoint, p256dh, auth, kind, created_at,
                                              first_registered_at, retired_at, reason)
            SELECT id, user_id, endpoint, p256dh, auth, kind, created_at, first_registered_at, ?, ? FROM gone
            ON CONFLICT (id) DO UPDATE SET retired_at = EXCLUDED.retired_at, reason = EXCLUDED.reason""";

    /**
     * Signed out everywhere: none of this person's devices gets their messages any more (each registers again at its
     * next sign-in); kept 30 days for the account-moved message only (F1).
     */
    public void retireAll(UUID userId, Instant now) {
        jdbc.update("""
                WITH gone AS (
                    DELETE FROM push_subscriptions WHERE user_id = ?
                    RETURNING id, user_id, endpoint, p256dh, auth, kind, created_at, first_registered_at)
                """ + RETIRE, userId, OffsetDateTime.ofInstant(now, ZoneOffset.UTC), "SIGNED_OUT");
    }

    /** One of the account-moved message's candidates, with when it was first registered for its person. */
    public record Candidate(PushSubscription device, Instant firstRegistered) {
    }

    /**
     * A security message's devices (F1, F1b; L3 caps both parts): this person's devices now, those signed out since
     * {@code signedOutSince} and those pushed off since {@code trimmedSince} (one now registered again by anyone
     * is left out). Of those first registered before {@code from} (the acting sign-in's start), the first
     * {@code beforeLimit} by first registration (the owner's long-held phone sorts first) and, Siddharth's last Lows,
     * the {@link #RECENT_BEFORE} registered most recently (a phone the owner uses but registered late); of those after
     * it, the first {@code afterLimit}. First registered first.
     */
    public List<Candidate> beforeMove(UUID userId, Instant signedOutSince, Instant trimmedSince, Instant from,
                                      int beforeLimit, int afterLimit) {
        OffsetDateTime cut = OffsetDateTime.ofInstant(from, ZoneOffset.UTC);
        return jdbc.query("""
                SELECT id, user_id, endpoint, p256dh, auth, kind, first FROM (
                    SELECT d.*, row_number() OVER (PARTITION BY d.first < ? ORDER BY d.first, d.id) AS n,
                           row_number() OVER (PARTITION BY d.first < ? ORDER BY d.created DESC, d.id) AS recent
                    FROM (
                        SELECT id, user_id, endpoint, p256dh, auth, kind,
                               COALESCE(first_registered_at, created_at) AS first, created_at AS created
                        FROM push_subscriptions
                        WHERE user_id = ?
                        UNION ALL
                        SELECT id, user_id, endpoint, p256dh, auth, kind,
                               COALESCE(first_registered_at, created_at) AS first, created_at AS created
                        FROM push_devices_retired r
                        WHERE r.user_id = ?
                          AND r.retired_at >= CASE WHEN r.reason = 'TRIMMED' THEN ? ELSE ? END
                          AND NOT EXISTS (SELECT 1 FROM push_subscriptions p WHERE p.endpoint = r.endpoint)
                    ) d
                ) x WHERE (x.first < ? AND (x.n <= ? OR x.recent <= ?)) OR (x.first >= ? AND x.n <= ?)
                ORDER BY first, id""",
                (rs, i) -> new Candidate(device(rs), rs.getObject("first", OffsetDateTime.class).toInstant()),
                cut, cut, userId, userId, OffsetDateTime.ofInstant(trimmedSince, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(signedOutSince, ZoneOffset.UTC), cut, beforeLimit, RECENT_BEFORE, cut,
                afterLimit);
    }

    /**
     * Siddharth's L2 (DPDP): the devices of deleted accounts still in push_subscriptions (kept only while a waiting
     * message for exactly them needs them, F2b), up to {@code limit}; returns how many went.
     */
    public int forgetDeletedAccountsDevices(int limit) {
        return jdbc.update("""
                DELETE FROM push_subscriptions WHERE id = ANY(ARRAY(
                    SELECT p.id FROM push_subscriptions p JOIN users u ON u.id = p.user_id
                    WHERE u.deleted_at IS NOT NULL
                      AND NOT EXISTS (SELECT 1 FROM notification_jobs j WHERE j.user_id = p.user_id
                                      AND j.status = 'PENDING' AND p.id = ANY (j.to_devices))
                    LIMIT ?))
                  -- M1: re-checked on the row as deleted (a device moved meanwhile to a live account stays)
                  AND EXISTS (SELECT 1 FROM users u WHERE u.id = push_subscriptions.user_id
                              AND u.deleted_at IS NOT NULL)""", limit);
    }

    /** F2: these devices (ids of push_subscriptions or push_devices_retired), whoever has them now. */
    public List<PushSubscription> byIds(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Object[] array = ids.toArray();
        return jdbc.query("""
                SELECT id, user_id, endpoint, p256dh, auth, kind FROM push_subscriptions WHERE id = ANY (?)
                UNION ALL
                SELECT id, user_id, endpoint, p256dh, auth, kind FROM push_devices_retired WHERE id = ANY (?)""",
                ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid", array));
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", array));
                },
                (rs, i) -> device(rs));
    }

    /**
     * Retired devices past their keep (signed out before {@code signedOutBefore}, pushed off before
     * {@code trimmedBefore}), and those of deleted accounts, up to {@code limit} (MessageCleanupJob); never one a
     * waiting account-moved message is for (F2b). Returns how many went.
     */
    public int forgetRetiredBefore(Instant signedOutBefore, Instant trimmedBefore, int limit) {
        return jdbc.update("""
                DELETE FROM push_devices_retired WHERE id = ANY(ARRAY(
                    SELECT r.id FROM push_devices_retired r
                    WHERE (r.retired_at < CASE WHEN r.reason = 'TRIMMED' THEN ? ELSE ? END
                           OR EXISTS (SELECT 1 FROM users u WHERE u.id = r.user_id AND u.deleted_at IS NOT NULL))
                      AND NOT EXISTS (SELECT 1 FROM notification_jobs j WHERE j.user_id = r.user_id
                                      AND j.status = 'PENDING' AND r.id = ANY (j.to_devices))
                    LIMIT ?))""", OffsetDateTime.ofInstant(trimmedBefore, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(signedOutBefore, ZoneOffset.UTC), limit);
    }

    private static PushSubscription device(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PushSubscription(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class),
                rs.getString("endpoint"), rs.getString("p256dh"), rs.getString("auth"),
                PushSubscription.Kind.valueOf(rs.getString("kind")));
    }

    /**
     * The devices of everyone in a batch of messages, in one query (instead of one per message), by person. People
     * without a device are left out.
     */
    public Map<UUID, List<PushSubscription>> forUsers(Collection<UUID> userIds) {
        Map<UUID, List<PushSubscription>> out = new HashMap<>();
        if (userIds.isEmpty()) {
            return out;
        }
        Object[] ids = userIds.toArray();
        // Siddharth's last Lows: the most recently registered first (the phone in use), as the send caps at ten
        jdbc.query("SELECT id, user_id, endpoint, p256dh, auth, kind FROM push_subscriptions WHERE user_id = ANY (?) "
                        + "ORDER BY created_at DESC, id",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids)),
                (java.sql.ResultSet rs) -> {
                    PushSubscription device = new PushSubscription(rs.getObject("id", UUID.class),
                            rs.getObject("user_id", UUID.class), rs.getString("endpoint"), rs.getString("p256dh"),
                            rs.getString("auth"), PushSubscription.Kind.valueOf(rs.getString("kind")));
                    out.computeIfAbsent(device.userId(), u -> new ArrayList<>()).add(device);
                });
        return out;
    }

    /**
     * Forgets every device of this person, retired ones too (their account was deleted), except (Nikhil's F2b) the
     * devices a waiting account-moved message is for: deleting the account right after moving it never stops the
     * warning to the devices from before the move (MessageCleanupJob forgets them once it has gone).
     */
    public void deleteAll(UUID userId) {
        jdbc.update("DELETE FROM push_subscriptions WHERE user_id = ? AND id NOT IN (" + WAITING_MOVED + ")", userId,
                userId);
        jdbc.update("DELETE FROM push_devices_retired WHERE user_id = ? AND id NOT IN (" + WAITING_MOVED + ")", userId,
                userId);
    }

    private static final String WAITING_MOVED = "SELECT unnest(to_devices) FROM notification_jobs WHERE user_id = ? "
            + "AND status = 'PENDING' AND to_devices IS NOT NULL";

    /** Forgets these devices (their push service said they unsubscribed), in one statement. */
    public void delete(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return;
        }
        Object[] array = ids.toArray();
        jdbc.update("DELETE FROM push_subscriptions WHERE id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", array)));
        jdbc.update("DELETE FROM push_devices_retired WHERE id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", array)));
    }

    public void delete(UUID userId, String endpoint) {
        jdbc.update("DELETE FROM push_subscriptions WHERE user_id = ? AND endpoint = ?", userId, endpoint);
        jdbc.update("DELETE FROM push_devices_retired WHERE user_id = ? AND endpoint = ?", userId, endpoint);
    }
}
