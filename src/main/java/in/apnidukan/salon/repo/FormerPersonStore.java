package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Who had a staff profile before somebody else got it (salon_staff_former, V324). Written under the profile's row lock. */
@Repository
public class FormerPersonStore {

    /** @param until from then on the profile was the next one's */
    public record Former(UUID staffId, int person, String name, Instant until) {
    }

    private final JdbcTemplate jdbc;

    public FormerPersonStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void add(Former f) {
        jdbc.update("INSERT INTO salon_staff_former (staff_id, person_no, name, until) VALUES (?, ?, ?, ?)", f.staffId(), f.person(), f.name(),
                AppointmentStore.at(f.until()));
    }

    /** By profile, the first person first. */
    public Map<UUID, List<Former>> of(Collection<UUID> staffIds) {
        return jdbc.query("SELECT staff_id, person_no, name, until FROM salon_staff_former WHERE staff_id = ANY (?) ORDER BY staff_id, person_no",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", staffIds.toArray())), (rs, i) -> new Former(
                        rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), SalonOwnCardStore.instant(rs, "until"))).stream()
                .collect(Collectors.groupingBy(Former::staffId));
    }

    /** The salon closed: no names stay. */
    public void wipe(UUID shopId, String nameInstead) {
        jdbc.update("UPDATE salon_staff_former f SET name = ? FROM salon_staff s WHERE s.id = f.staff_id AND s.shop_id = ?", nameInstead, shopId);
        jdbc.update("UPDATE appointments SET asked_name = ? WHERE shop_id = ? AND asked_name IS NOT NULL", nameInstead, shopId);
    }
}
