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
        jdbc.update("""
                        INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, created_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (endpoint) DO UPDATE
                        SET user_id = EXCLUDED.user_id, p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth,
                            kind = 'WEB', created_at = EXCLUDED.created_at""",
                UUID.randomUUID(), userId, endpoint, p256dh, auth, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        forgetRetired(endpoint);
    }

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
        jdbc.update("""
                        INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at)
                        VALUES (?, ?, ?, NULL, NULL, 'APP', ?)
                        ON CONFLICT (endpoint) DO UPDATE
                        SET user_id = EXCLUDED.user_id, p256dh = NULL, auth = NULL, kind = 'APP',
                            created_at = EXCLUDED.created_at""",
                UUID.randomUUID(), userId, token, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        forgetRetired(token);
    }

    /** Keeps only the person's newest {@code keep} devices (browsers and apps together). */
    public void trim(UUID userId, int keep, Instant now) {
        // F1: the ones pushed out are kept 30 days for the account-moved message (an owner's phone pushed out by a
        // newcomer's devices still hears of a move)
        jdbc.update("""
                WITH gone AS (
                    DELETE FROM push_subscriptions WHERE user_id = ? AND id NOT IN (
                        SELECT id FROM push_subscriptions WHERE user_id = ? ORDER BY created_at DESC, id LIMIT ?)
                    RETURNING id, user_id, endpoint, p256dh, auth, kind, created_at)
                """ + RETIRE, userId, userId, keep, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
    }

    private static final String RETIRE = """
            INSERT INTO push_devices_retired (id, user_id, endpoint, p256dh, auth, kind, created_at, retired_at)
            SELECT id, user_id, endpoint, p256dh, auth, kind, created_at, ? FROM gone
            ON CONFLICT (id) DO UPDATE SET retired_at = EXCLUDED.retired_at""";

    /**
     * Signed out everywhere: none of this person's devices gets their messages any more (each registers again at its
     * next sign-in); kept 30 days for the account-moved message only (F1).
     */
    public void retireAll(UUID userId, Instant now) {
        jdbc.update("""
                WITH gone AS (
                    DELETE FROM push_subscriptions WHERE user_id = ?
                    RETURNING id, user_id, endpoint, p256dh, auth, kind, created_at)
                """ + RETIRE, userId, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
    }

    /**
     * F1: the devices the account-moved message goes to: this person's devices now, and those trimmed or signed out
     * since {@code retiredSince}; the longest-registered first (an owner's phone before devices registered minutes ago
     * by someone who took the number over), at most {@code limit}.
     */
    public List<PushSubscription> beforeMove(UUID userId, Instant retiredSince, int limit) {
        return jdbc.query("""
                SELECT id, user_id, endpoint, p256dh, auth, kind FROM (
                    SELECT id, user_id, endpoint, p256dh, auth, kind, created_at FROM push_subscriptions
                    WHERE user_id = ?
                    UNION ALL
                    SELECT id, user_id, endpoint, p256dh, auth, kind, created_at FROM push_devices_retired r
                    WHERE r.user_id = ? AND r.retired_at >= ?
                      AND NOT EXISTS (SELECT 1 FROM push_subscriptions p WHERE p.endpoint = r.endpoint)
                ) d ORDER BY created_at, id LIMIT ?""",
                (rs, i) -> device(rs), userId, userId, OffsetDateTime.ofInstant(retiredSince, ZoneOffset.UTC), limit);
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

    /** Retired devices kept past {@code before}, up to {@code limit} (MessageCleanupJob); returns how many went. */
    public int forgetRetiredBefore(Instant before, int limit) {
        return jdbc.update("DELETE FROM push_devices_retired WHERE id = ANY(ARRAY(SELECT id FROM push_devices_retired "
                + "WHERE retired_at < ? LIMIT ?))", OffsetDateTime.ofInstant(before, ZoneOffset.UTC), limit);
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
        jdbc.query("SELECT id, user_id, endpoint, p256dh, auth, kind FROM push_subscriptions WHERE user_id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids)),
                (java.sql.ResultSet rs) -> {
                    PushSubscription device = new PushSubscription(rs.getObject("id", UUID.class),
                            rs.getObject("user_id", UUID.class), rs.getString("endpoint"), rs.getString("p256dh"),
                            rs.getString("auth"), PushSubscription.Kind.valueOf(rs.getString("kind")));
                    out.computeIfAbsent(device.userId(), u -> new ArrayList<>()).add(device);
                });
        return out;
    }

    /** Forgets every device of this person, retired ones too (their account was deleted). */
    public void deleteAll(UUID userId) {
        jdbc.update("DELETE FROM push_subscriptions WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM push_devices_retired WHERE user_id = ?", userId);
    }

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
