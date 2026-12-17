package in.apnidukan.salon.repo;

import in.apnidukan.common.context.SalonPlanSource;
import in.apnidukan.salon.domain.SalonPlan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Each salon's plan: the one in effect from its subscription (the trial's Grow, the plan paid for, Start when unpaid:
 * SalonPlanSource, the shops module's); for a salon without a subscription yet (not approved), salon_plans (V120),
 * and without a row there Start (SalonDashboard). The plan decides only which Dashboard sections are sent.
 */
@Repository
public class SalonPlanStore {

    private final JdbcTemplate jdbc;
    private final List<SalonPlanSource> sources;

    public SalonPlanStore(JdbcTemplate jdbc, List<SalonPlanSource> sources) {
        this.jdbc = jdbc;
        this.sources = List.copyOf(sources);
    }

    /** The salon's plan: its subscription's, else its own row (read from the main database). */
    public Optional<SalonPlan> planOf(UUID shopId) {
        for (SalonPlanSource source : sources) {
            Optional<SalonPlan> plan = source.planOf(shopId).map(SalonPlan::valueOf);
            if (plan.isPresent()) {
                return plan;
            }
        }
        return jdbc.query("SELECT plan FROM salon_plans WHERE shop_id = ?",
                rs -> rs.next() ? Optional.of(SalonPlan.valueOf(rs.getString("plan"))) : Optional.<SalonPlan>empty(),
                shopId);
    }
}
