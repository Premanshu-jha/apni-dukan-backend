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

    /**
     * Whether the salon is in its free trial now (Pro's features, but Grow's WhatsApp cap: Premanshu, 18 Dec 2026).
     * False for a salon this source knows nothing of.
     */
    default boolean inFreeTrial(UUID shopId) {
        return false;
    }

    /** inFreeTrial for several salons (those in their trial; the others left out or false), for a job's batch. */
    default Map<UUID, Boolean> inFreeTrial(Collection<UUID> shopIds) {
        Map<UUID, Boolean> out = new HashMap<>();
        for (UUID id : shopIds) {
            out.put(id, inFreeTrial(id));
        }
        return out;
    }

    /**
     * When the salon's plan in effect stopped being Pro, from its subscription, for loyalty's 30 days (Neha's 3a);
     * empty when this source can't say (the salon module then takes the moment it noticed).
     */
    default Optional<java.time.Instant> proEndedAt(UUID shopId) {
        return Optional.empty();
    }

    /** The plans of several salons (those with a subscription; the others left out), for a job's batch. */
    default Map<UUID, String> plansOf(Collection<UUID> shopIds) {
        Map<UUID, String> out = new HashMap<>();
        for (UUID id : shopIds) {
            planOf(id).ifPresent(p -> out.put(id, p));
        }
        return out;
    }
}
