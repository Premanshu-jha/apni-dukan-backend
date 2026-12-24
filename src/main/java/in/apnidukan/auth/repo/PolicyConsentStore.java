package in.apnidukan.auth.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** policy_consents (V103): who agreed to which side's privacy policy, which version, when. Kept as proof. */
@Repository
public class PolicyConsentStore {

    private final JdbcTemplate jdbc;

    public PolicyConsentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether this person agreed to this version of that side's policy (one primary key lookup). */
    public boolean has(UUID userId, String side, String version) {
        return !jdbc.queryForList("SELECT 1 FROM policy_consents WHERE user_id = ? AND side = ? AND version = ?",
                Integer.class, userId, side, version).isEmpty();
    }

    /** Whether this person agreed to this version of that side's policy, or to a later one (versions are dates). */
    public boolean hasSince(UUID userId, String side, String version) {
        return !jdbc.queryForList("SELECT 1 FROM policy_consents WHERE user_id = ? AND side = ? AND version >= ? LIMIT 1",
                Integer.class, userId, side, version).isEmpty();
    }

    /** The same for the present owner of a shop. */
    public boolean ownerHasSince(UUID shopId, String side, String version) {
        return !jdbc.queryForList("SELECT 1 FROM shop_members m JOIN policy_consents p ON p.user_id = m.user_id "
                + "WHERE m.shop_id = ? AND m.role = 'OWNER' AND p.side = ? AND p.version >= ? LIMIT 1", Integer.class, shopId,
                side, version).isEmpty();
    }

    /** Records the consent; agreeing to the same version again changes nothing (the first time stays). */
    public boolean insert(UUID userId, String side, String version, Instant at, String ip) {
        return jdbc.update("INSERT INTO policy_consents (user_id, side, version, adult, accepted_at, ip) "
                + "VALUES (?, ?, ?, true, ?, ?) ON CONFLICT DO NOTHING", userId, side, version,
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC), ip) == 1;
    }
}
