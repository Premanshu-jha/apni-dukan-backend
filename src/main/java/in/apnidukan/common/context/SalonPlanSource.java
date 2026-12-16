package in.apnidukan.common.context;

import java.util.Optional;
import java.util.UUID;

/**
 * A salon's plan in effect now ("START", "GROW" or "PRO"), from its subscription (the shops module, once the plans
 * are on: PLANS_ENABLED), for the salon module's Dashboard (SalonPlanStore), so neither module depends on the other.
 * Empty while the plans are off, or for a salon without a subscription yet: the salon module then keeps its own
 * (salon_plans, or its default).
 */
public interface SalonPlanSource {

    Optional<String> planOf(UUID shopId);
}
