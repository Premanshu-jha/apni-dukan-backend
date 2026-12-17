package in.apnidukan.common.context;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A salon's plan in effect now ("START", "GROW" or "PRO"), from its subscription (the shops module), for the salon
 * module's Dashboard (SalonPlanStore), so neither module depends on the other. Empty for a salon without a
 * subscription yet (not approved): the salon module then keeps its own (salon_plans, or Start).
 */
public interface SalonPlanSource {

    Optional<String> planOf(UUID shopId);

    /** The plans of several salons (those with a subscription; the others left out), for a job's batch. */
    default Map<UUID, String> plansOf(Collection<UUID> shopIds) {
        Map<UUID, String> out = new HashMap<>();
        for (UUID id : shopIds) {
            planOf(id).ifPresent(p -> out.put(id, p));
        }
        return out;
    }
}
