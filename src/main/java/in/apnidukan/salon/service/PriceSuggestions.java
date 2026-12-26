package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.PriceGroupViews.PriceGroupView;
import in.apnidukan.salon.api.PriceGroupViews.TeamPriceGroup;
import in.apnidukan.salon.api.SalonRequests.UpdateService;
import in.apnidukan.salon.repo.PriceGroupStore;
import in.apnidukan.salon.repo.PriceGroupStore.Suggestion;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * "We think Haircut ₹2,000 is typed wrong. Change it to ₹200?" Our team only asks: the owner's yes changes the price, the same way as
 * if he had typed it (SalonSetupService.updateService: his name in the price history, and the price group follows as after any
 * change). Asked and answered under the service's row, so the price can't change in between.
 */
@Service
public class PriceSuggestions {

    private final PriceGroupStore store;
    private final PriceGroupDesk groups;
    private final SalonSetupService setup;
    private final SalonServiceItemRepository services;
    private final Clock clock;

    public PriceSuggestions(PriceGroupStore store, PriceGroupDesk groups, SalonSetupService setup,
                            SalonServiceItemRepository services, Clock clock) {
        this.store = store;
        this.groups = groups;
        this.setup = setup;
        this.services = services;
        this.clock = clock;
    }

    /** 404 SERVICE_NOT_FOUND; 400 VALIDATION_FAILED when that is its price. One about the same service still waiting is over. */
    @Transactional
    public TeamPriceGroup suggest(UUID adminId, UUID shopId, UUID serviceId, long paise) {
        groups.requireSuperAdmin(adminId);
        long now = store.lockPrice(shopId, serviceId).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "SERVICE_NOT_FOUND", "No such service."));
        if (now == paise) {
            throw SalonCalendar.invalid("pricePaise", "is its price already");
        }
        store.suggest(shopId, serviceId, now, paise, adminId, clock.instant());
        return groups.teamView(shopId);
    }

    /**
     * The owner's answer. 404 SUGGESTION_NOT_FOUND; 409 SUGGESTION_OVER: answered already, or the price was changed or the service
     * switched off meanwhile.
     */
    @Transactional
    public PriceGroupView answer(UUID userId, UUID suggestionId, boolean yes) {
        UUID shopId = groups.salonOf(userId).id();
        Suggestion s = store.suggestion(suggestionId).filter(x -> x.shopId().equals(shopId)).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "SUGGESTION_NOT_FOUND", "No such question."));
        long now = store.lockPrice(shopId, s.serviceId()).orElseThrow(PriceSuggestions::over);
        Instant at = clock.instant();
        if (now != s.oldPaise() || !store.answer(suggestionId, yes, userId, at)) {
            throw over();
        }
        if (yes) {
            long version = services.findByIdAndShopId(s.serviceId(), shopId).orElseThrow(PriceSuggestions::over).getVersion();
            setup.updateService(userId, s.serviceId(), new UpdateService(version, null, null, s.newPaise(), null, null, null, null,
                    null, true));
        }
        return groups.mine(userId);
    }

    private static ApiException over() {
        return new ApiException(HttpStatus.CONFLICT, "SUGGESTION_OVER", "This question is answered already.");
    }
}
