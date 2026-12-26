package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Pictures we took off after they were up, and keep out of use until files.kept_until (V321). */
@Repository
public class KeptPictureStore {

    /** @param purpose what the file is (FilePurpose); shopId: null for a file of a ticket */
    public record Kept(UUID fileId, String purpose, UUID shopId) {
    }

    /**
     * Its time is over, and nothing about it is open: neither its owner nor a customer waits for our answer. A card we took off keeps its
     * picture for the year in which it can't be chosen again (SalonCardCleanupJob).
     */
    private static final String OVER = " FROM files f WHERE f.locked AND f.kept_until <= ? AND NOT EXISTS (SELECT 1 FROM salon_work_photos p WHERE "
            + "p.file_id = f.id AND p.removed_at IS NULL AND (p.state IN ('CHECKING', 'HIDDEN') OR EXISTS (SELECT 1 FROM salon_work_photo_reports r "
            + "WHERE r.photo_id = p.id AND r.verdict IS NULL))) AND NOT EXISTS (SELECT 1 FROM salon_cards c WHERE c.design = 0 AND "
            + "c.photo_file_id = f.id)";

    private final JdbcTemplate jdbc;

    public KeptPictureStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Kept> over(Instant now, int most) {
        return jdbc.query("SELECT f.id, f.purpose, f.shop_id" + OVER + " ORDER BY f.kept_until, f.id LIMIT ?", (rs, i) -> new Kept(rs.getObject(1,
                UUID.class), rs.getString(2), rs.getObject(3, UUID.class)), AppointmentStore.at(now), most);
    }

    /** Still so; the caller holds what it belongs to. */
    public boolean over(UUID fileId, Instant now) {
        return !jdbc.queryForList("SELECT 1" + OVER + " AND f.id = ?", Integer.class, AppointmentStore.at(now), fileId).isEmpty();
    }
}
