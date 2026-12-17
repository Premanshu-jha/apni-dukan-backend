package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.SalonPlan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/**
 * Each salon's plan (salon_plans, V120). A salon without a row has the default plan (app.dashboard.default-plan).
 * Nothing writes a row yet: the plans and their prices launch later, together with the Plan screen. The plan decides
 * only which Dashboard sections are sent; prices, Razorpay and Google Play don't read it.
 */
@Repository
public class SalonPlanStore {

    private final JdbcTemplate jdbc;

    public SalonPlanStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The salon's own plan, if it has a row (read from the main database: a change shows at once). */
    public Optional<SalonPlan> planOf(UUID shopId) {
        return jdbc.query("SELECT plan FROM salon_plans WHERE shop_id = ?",
                rs -> rs.next() ? Optional.of(SalonPlan.valueOf(rs.getString("plan"))) : Optional.<SalonPlan>empty(),
                shopId);
    }
}
