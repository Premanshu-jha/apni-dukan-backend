package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.UUID;

/** salon_staff_aud: the barbers' history (Envers), written by Hibernate; wiped here when a closed salon is retired. */
@Repository
public class StaffHistoryStore {

    private final JdbcTemplate jdbc;

    public StaffHistoryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Every copy of these barbers in the history loses its name and photo. By the barbers' ids (the table's key comes
     * first with id), so it reads only their rows, not every salon's history.
     */
    public void wipe(java.util.Collection<UUID> staffIds, String nameInstead) {
        if (staffIds.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE salon_staff_aud SET name = ?, photo_file_id = NULL WHERE id = ANY (?)",
                ps -> {
                    ps.setString(1, nameInstead);
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", staffIds.toArray()));
                });
    }
}
