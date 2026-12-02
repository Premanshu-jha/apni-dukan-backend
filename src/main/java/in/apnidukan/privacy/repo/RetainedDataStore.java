package in.apnidukan.privacy.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** retained_personal_data (V103): the locked copy, written once and erased after its year. Never read by the app. */
@Repository
public class RetainedDataStore {

    private final JdbcTemplate jdbc;

    public RetainedDataStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String subjectKind, String subjectId, String reason, String keyId, byte[] payload, Instant keptAt,
                       Instant eraseAfter) {
        jdbc.update("INSERT INTO retained_personal_data (subject_kind, subject_id, reason, key_id, payload, kept_at, "
                + "erase_after) VALUES (?, ?, ?, ?, ?, ?, ?)", subjectKind, subjectId, reason, keyId, payload,
                at(keptAt), at(eraseAfter));
    }

    /** Erases up to {@code max} copies whose year is over (ix_retained_erase); returns how many went. */
    public int eraseDue(Instant now, int max) {
        return jdbc.update("WITH slice AS MATERIALIZED (SELECT id FROM retained_personal_data WHERE erase_after <= ? "
                + "ORDER BY erase_after LIMIT ?) DELETE FROM retained_personal_data WHERE id IN (SELECT id FROM slice)",
                at(now), max);
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
