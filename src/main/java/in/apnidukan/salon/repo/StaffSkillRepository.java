package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.StaffSkill;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface StaffSkillRepository extends JpaRepository<StaffSkill, UUID> {

    List<StaffSkill> findByStaffId(UUID staffId);

    /** For the barbers list: everyone's services in one query. */
    List<StaffSkill> findByStaffIdIn(Collection<UUID> staffIds);

    /**
     * Takes a service off these barbers' "Best at" (it was switched off), by the (staff_id, service_id) key. One
     * statement, so a row being deleted at this moment (he no longer does it) is simply not there.
     */
    @Modifying
    @Query("UPDATE StaffSkill s SET s.bestAt = false WHERE s.staffId IN :staffIds AND s.serviceId = :serviceId "
            + "AND s.bestAt = true")
    int notBestAt(Collection<UUID> staffIds, UUID serviceId);
}
