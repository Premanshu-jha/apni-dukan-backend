package in.apnidukan.privacy.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** security_events (V103): the security log. Append only; lines older than a year are erased in slices. */
@Repository
public class SecurityEventStore {

    private final JdbcTemplate jdbc;

    public SecurityEventStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @param detailJson a JSON object, or null */
    public void insert(Instant at, UUID userId, String kind, String ip, String client, String detailJson) {
        jdbc.update("INSERT INTO security_events (at, user_id, kind, ip, client, detail) VALUES (?, ?, ?, ?, ?, "
                + "CAST(? AS jsonb))", at(at), userId, kind, ip, client, detailJson);
    }

    /** Erases up to {@code max} lines written before {@code before} (ix_security_events_at); returns how many. */
    public int eraseBefore(Instant before, int max) {
        return jdbc.update("WITH slice AS MATERIALIZED (SELECT id FROM security_events WHERE at < ? ORDER BY at LIMIT ?) "
                + "DELETE FROM security_events WHERE id IN (SELECT id FROM slice)", at(before), max);
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
