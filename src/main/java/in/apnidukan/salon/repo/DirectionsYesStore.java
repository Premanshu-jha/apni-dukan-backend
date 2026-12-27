package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Who said yes to their location going to Google for directions (directions_yes, V310). */
@Repository
public class DirectionsYesStore {

    private final JdbcTemplate jdbc;

    public DirectionsYesStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Instant> since(UUID userId) {
        return jdbc.query("SELECT since FROM directions_yes WHERE user_id = ?",
                (rs, i) -> rs.getObject(1, OffsetDateTime.class).toInstant(), userId).stream().findFirst();
    }

    /** Said again, the first yes stands. */
    public void yes(UUID userId, Instant now) {
        jdbc.update("INSERT INTO directions_yes (user_id, since) VALUES (?, ?) ON CONFLICT (user_id) DO NOTHING", userId,
                AppointmentStore.at(now));
    }

    public void forget(UUID userId) {
        jdbc.update("DELETE FROM directions_yes WHERE user_id = ?", userId);
    }
}
