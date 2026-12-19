package in.apnidukan.notifications.repo;

import in.apnidukan.notifications.domain.PushSubscription;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The team's browsers that allowed notifications on the admin website (admin_push_devices), and what each person was
 * told about (team_told). A browser counts only while its sign-in still has a good refresh token and its person is on
 * the team: signed out (there, everywhere, or by a super admin) or off the team, nothing more goes to it.
 */
@Repository
public class TeamDeviceStore {

    private static final String LIVE = " JOIN users u ON u.id = d.user_id AND u.admin_role <> 'NONE' "
            + "AND u.deleted_at IS NULL WHERE EXISTS (SELECT 1 FROM refresh_tokens r WHERE r.user_id = d.user_id "
            + "AND r.session_id = d.session_id AND r.revoked_at IS NULL AND r.expires_at > ?)";

    private final JdbcTemplate jdbc;

    public TeamDeviceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Saves this browser for this person's sign-in; whoever used it before no longer gets anything on it. */
    public void save(UUID userId, UUID sessionId, String endpoint, String p256dh, String auth, Instant now) {
        jdbc.update("INSERT INTO admin_push_devices (id, user_id, session_id, endpoint, p256dh, auth, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (endpoint) DO UPDATE SET user_id = EXCLUDED.user_id, "
                        + "session_id = EXCLUDED.session_id, p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth, "
                        + "created_at = EXCLUDED.created_at", UUID.randomUUID(), userId, sessionId, endpoint, p256dh,
                auth, Timestamp.from(now));
    }

    /** Keeps this person's newest {@code most} browsers. */
    public void trim(UUID userId, int most) {
        jdbc.update("DELETE FROM admin_push_devices WHERE user_id = ? AND id NOT IN (SELECT id FROM admin_push_devices "
                + "WHERE user_id = ? ORDER BY created_at DESC, id LIMIT ?)", userId, userId, most);
    }

    public void delete(UUID userId, String endpoint) {
        jdbc.update("DELETE FROM admin_push_devices WHERE user_id = ? AND endpoint = ?", userId, endpoint);
    }

    /** Browsers whose push service says they unsubscribed. */
    public void delete(Collection<UUID> ids) {
        if (!ids.isEmpty()) {
            jdbc.update("DELETE FROM admin_push_devices WHERE id = ANY (CAST(? AS uuid[]))", array(ids));
        }
    }

    /** Their account was deleted: their browsers and what they were told. */
    public void deleteAll(UUID userId) {
        jdbc.update("DELETE FROM admin_push_devices WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM team_told WHERE user_id = ?", userId);
    }

    /** Everyone on the team with a live browser; true for the super admins. */
    public Map<UUID, Boolean> people(Instant now) {
        Map<UUID, Boolean> out = new HashMap<>();
        jdbc.query("SELECT DISTINCT d.user_id, u.admin_role = 'SUPER_ADMIN' AS super FROM admin_push_devices d" + LIVE,
                rs -> {
                    out.put(rs.getObject("user_id", UUID.class), rs.getBoolean("super"));
                }, Timestamp.from(now));
        return out;
    }

    /** The live browsers of these people, newest first. */
    public Map<UUID, List<PushSubscription>> forUsers(Collection<UUID> userIds, Instant now) {
        Map<UUID, List<PushSubscription>> out = new HashMap<>();
        if (userIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT d.id, d.user_id, d.endpoint, d.p256dh, d.auth FROM admin_push_devices d" + LIVE
                + " AND d.user_id = ANY (CAST(? AS uuid[])) ORDER BY d.created_at DESC, d.id", rs -> {
                    PushSubscription d = new PushSubscription(rs.getObject("id", UUID.class),
                            rs.getObject("user_id", UUID.class), rs.getString("endpoint"), rs.getString("p256dh"),
                            rs.getString("auth"));
                    out.computeIfAbsent(d.userId(), k -> new ArrayList<>()).add(d);
                }, Timestamp.from(now), array(userIds));
        return out;
    }

    /** Browsers of sign-ins that are over, up to {@code limit}; returns how many went. */
    public int forgetDead(Instant now, int limit) {
        return jdbc.update("DELETE FROM admin_push_devices WHERE id IN (SELECT x.id FROM admin_push_devices x WHERE "
                + "x.id NOT IN (SELECT d.id FROM admin_push_devices d" + LIVE + ") LIMIT ?)", Timestamp.from(now),
                limit);
    }

    /** Its own advisory lock (7201 TeamLock, 7301 TicketAssigner, 7303 WhatsAppStore; 7302 and 7304 are seeds there). */
    static final int ROUND_LOCK = 7305;

    /** One round of telling at a time, on all servers, until the transaction ends. */
    public void lockRound() {
        jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(?)) l", Long.class, ROUND_LOCK);
    }

    /** One thing a person was told about. */
    public record Told(UUID userId, String kind, String item) {
    }

    /** What these people were told about, with its mark then. */
    public Map<Told, Long> told(Collection<UUID> userIds) {
        Map<Told, Long> out = new HashMap<>();
        jdbc.query("SELECT user_id, kind, item, mark FROM team_told WHERE user_id = ANY (CAST(? AS uuid[]))", rs -> {
            out.put(new Told(rs.getObject("user_id", UUID.class), rs.getString("kind"), rs.getString("item")),
                    rs.getLong("mark"));
        }, array(userIds));
        return out;
    }

    public void remember(Map<Told, Long> marks, Instant now) {
        jdbc.batchUpdate("INSERT INTO team_told (user_id, kind, item, mark, told_at) VALUES (?, ?, ?, ?, ?) "
                        + "ON CONFLICT (user_id, kind, item) DO UPDATE SET mark = EXCLUDED.mark, told_at = EXCLUDED.told_at",
                marks.entrySet().stream().map(e -> new Object[] {e.getKey().userId(), e.getKey().kind(),
                        e.getKey().item(), e.getValue(), Timestamp.from(now)}).toList());
    }

    public void forget(Collection<Told> gone) {
        jdbc.batchUpdate("DELETE FROM team_told WHERE user_id = ? AND kind = ? AND item = ?",
                gone.stream().map(t -> new Object[] {t.userId(), t.kind(), t.item()}).toList());
    }

    private static String array(Collection<UUID> ids) {
        return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
    }
}
