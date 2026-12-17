package in.apnidukan.common.jobs;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * How far a background job has got (table job_marks, V170), so its next round reads only what is new since then
 * (Siddharth's F1). A mark only moves forward: two servers that both finish a round (a lease that ran out) keep the
 * later one. Each call is its own short statement.
 */
@Component
public class JobMarks {

    private final JdbcTemplate jdbc;

    public JobMarks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The job's mark: everything before it is done. Empty before its first finished round. */
    public Optional<Instant> get(String job) {
        return jdbc.query("SELECT mark FROM job_marks WHERE name = ?",
                (rs, i) -> rs.getObject(1, OffsetDateTime.class).toInstant(), job).stream().findFirst();
    }

    /** Moves the job's mark to {@code to}, never back. */
    public void advance(String job, Instant to, Instant now) {
        jdbc.update("INSERT INTO job_marks (name, mark, updated_at) VALUES (?, ?, ?) ON CONFLICT (name) DO UPDATE "
                        + "SET mark = greatest(job_marks.mark, EXCLUDED.mark), updated_at = EXCLUDED.updated_at",
                job, to.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC));
    }
}
