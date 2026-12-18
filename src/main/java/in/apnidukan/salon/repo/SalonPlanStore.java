package in.apnidukan.salon.repo;

import in.apnidukan.common.context.SalonPlanSource;
import in.apnidukan.salon.domain.SalonPlan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Each salon's plan: the one in effect from its subscription (the trial's Pro, the plan paid for, Start when unpaid:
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

    /** Whether the salon is in its free trial (its subscription's source says so): Grow's WhatsApp cap. */
    public boolean inFreeTrial(UUID shopId) {
        for (SalonPlanSource source : sources) {
            if (source.inFreeTrial(shopId)) {
                return true;
            }
        }
        return false;
    }

    /** inFreeTrial for several salons: those in their trial (one read per source). */
    public java.util.Set<UUID> inFreeTrial(Collection<UUID> shopIds) {
        java.util.Set<UUID> out = new java.util.HashSet<>();
        for (SalonPlanSource source : sources) {
            source.inFreeTrial(shopIds).forEach((id, yes) -> {
                if (Boolean.TRUE.equals(yes)) {
                    out.add(id);
                }
            });
        }
        return out;
    }

    /** When the salon's plan stopped being Pro, as its subscription's source says; empty when none can say. */
    public Optional<java.time.Instant> proEndedAt(UUID shopId) {
        for (SalonPlanSource source : sources) {
            Optional<java.time.Instant> ended = source.proEndedAt(shopId);
            if (ended.isPresent()) {
                return ended;
            }
        }
        return Optional.empty();
    }

    /** The plans of several salons as {@link #planOf} gives them, in one read per source and one of salon_plans. */
    public Map<UUID, SalonPlan> plansOf(Collection<UUID> shopIds) {
        Map<UUID, SalonPlan> out = new HashMap<>();
        for (SalonPlanSource source : sources) {
            List<UUID> left = shopIds.stream().filter(id -> !out.containsKey(id)).toList();
            if (left.isEmpty()) {
                return out;
            }
            source.plansOf(left).forEach((id, plan) -> out.put(id, SalonPlan.valueOf(plan)));
        }
        List<UUID> left = shopIds.stream().filter(id -> !out.containsKey(id)).toList();
        if (!left.isEmpty()) {
            jdbc.query("SELECT shop_id, plan FROM salon_plans WHERE shop_id = ANY(?)",
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", left.toArray())),
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getObject("shop_id", UUID.class),
                            SalonPlan.valueOf(rs.getString("plan"))));
        }
        return out;
    }
}
