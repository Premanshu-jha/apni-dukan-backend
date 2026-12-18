package in.apnidukan.shops.service;

import in.apnidukan.common.context.SalonPlanSource;
import in.apnidukan.shops.domain.Plan;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The plan in effect from the salon's subscription (PlanRules), for the Dashboard; empty before approval. */
@Component
public class SubscriptionPlanSource implements SalonPlanSource {

    private final SubscriptionService subscriptions;

    public SubscriptionPlanSource(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @Override
    public Optional<String> planOf(UUID shopId) {
        return subscriptions.planInEffect(shopId).map(Plan::name);
    }

    @Override
    public boolean inFreeTrial(UUID shopId) {
        return subscriptions.inFreeTrial(shopId);
    }

    @Override
    public Map<UUID, Boolean> inFreeTrial(Collection<UUID> shopIds) {
        return subscriptions.inFreeTrial(shopIds);
    }

    @Override
    public Optional<java.time.Instant> proEndedAt(UUID shopId) {
        return subscriptions.proEndedAt(shopId);
    }

    @Override
    public Map<UUID, String> plansOf(Collection<UUID> shopIds) {
        Map<UUID, String> out = new HashMap<>();
        subscriptions.plansInEffect(shopIds).forEach((id, plan) -> out.put(id, plan.name()));
        return out;
    }
}
