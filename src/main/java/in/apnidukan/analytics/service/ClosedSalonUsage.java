package in.apnidukan.analytics.service;

import in.apnidukan.analytics.repo.DailyTotals;
import in.apnidukan.common.context.ShopChangeListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** How much a salon used Clozest (salon_usage) goes when it closes for good, in the same transaction. */
@Component
class ClosedSalonUsage implements ShopChangeListener {

    private final DailyTotals totals;

    ClosedSalonUsage(DailyTotals totals) {
        this.totals = totals;
    }

    @Override
    public void closed(UUID shopId) {
        totals.forgetSalon(shopId);
    }

    @Override
    public void locationChanged(UUID shopId) {
        // counts say nothing of the place
    }

    @Override
    public void suspended(UUID shopId) {
        // it may come back
    }

    @Override
    public void memberRemoved(UUID shopId, UUID userId) {
        // counts say nothing of people
    }

    @Override
    public void becameOwner(UUID shopId, UUID userId) {
        // the salon's, not the owner's
    }
}
