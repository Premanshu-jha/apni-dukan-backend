package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * M11: support's walk-in number lookups and deletes in the team's change log (admin_events, V151): who, when, which
 * action and how many rows it found or took. Never the number, nor which salons (the log must not become the very
 * record of where a person goes).
 */
@Repository
public class SupportLog {

    private final JdbcTemplate jdbc;

    public SupportLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** In the caller's transaction when there is one (a delete is logged with what it deleted). */
    public void record(UUID by, String event, String detail, Instant at) {
        jdbc.update("INSERT INTO admin_events (id, at, by_user, event, phone, detail) VALUES (?, ?, ?, ?, NULL, ?)",
                UUID.randomUUID(), Timestamp.from(at), by, event, detail);
    }
}
