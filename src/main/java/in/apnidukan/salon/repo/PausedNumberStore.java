package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;

/** Numbers whose online booking is paused (booking_paused_numbers, V332), by their mark only. */
@Repository
public class PausedNumberStore {

    private final JdbcTemplate jdbc;

    public PausedNumberStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The later end counts when it is paused already. */
    public void pause(String mark, Instant until) {
        jdbc.update("INSERT INTO booking_paused_numbers AS p (number_mark, until) VALUES (?, ?) ON CONFLICT (number_mark) DO UPDATE SET until = "
                + "GREATEST(p.until, EXCLUDED.until)", mark, AppointmentStore.at(until));
    }

    public Optional<Instant> until(String mark, Instant now) {
        return jdbc.query("SELECT until FROM booking_paused_numbers WHERE number_mark = ? AND until > ?",
                (rs, i) -> rs.getObject(1, OffsetDateTime.class).toInstant(), mark, AppointmentStore.at(now)).stream().findFirst();
    }

    public int forgetOver(Instant now, int most) {
        return jdbc.update("DELETE FROM booking_paused_numbers WHERE number_mark IN (SELECT number_mark FROM booking_paused_numbers WHERE until <= ? "
                + "LIMIT ?)", AppointmentStore.at(now), most);
    }
}
