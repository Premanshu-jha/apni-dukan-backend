package in.apnidukan.shops.service;

import in.apnidukan.common.context.SalonPlanSource;
import in.apnidukan.shops.domain.Plan;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** The plan in effect from the salon's subscription (PlanRules), for the Dashboard; empty with the plans off. */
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
}
