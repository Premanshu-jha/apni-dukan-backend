package in.apnidukan.shops.service;

import in.apnidukan.common.context.ShopPlanSummaries;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** The salon's plan and payments for support on a ticket (SubscriptionService.supportSummary). */
@Component
public class SubscriptionPlanSummaries implements ShopPlanSummaries {

    private final SubscriptionService subscriptions;

    public SubscriptionPlanSummaries(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @Override
    public Optional<PlanSummary> summary(UUID shopId) {
        return subscriptions.supportSummary(shopId);
    }
}
