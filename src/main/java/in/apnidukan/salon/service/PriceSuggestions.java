package in.apnidukan.salon.service;

import in.apnidukan.common.context.FieldAssignments;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.PriceGroupViews.PriceGroupView;
import in.apnidukan.salon.api.PriceGroupViews.TeamPrice;
import in.apnidukan.salon.api.PriceGroupViews.TeamPriceGroup;
import in.apnidukan.salon.api.PriceGroupViews.TeamPrices;
import in.apnidukan.salon.api.PriceGroupViews.WaitingQuestion;
import in.apnidukan.salon.api.SalonRequests.UpdateService;
import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.repo.PriceGroupStore;
import in.apnidukan.salon.repo.PriceGroupStore.Suggestion;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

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
    private final FieldAssignments assignments;
    private final ShopMemberships memberships;
    private final UserDirectory users;
    private final PriceNotices notices;
    private final Clock clock;

    public PriceSuggestions(PriceGroupStore store, PriceGroupDesk groups, SalonSetupService setup,
                            SalonServiceItemRepository services, FieldAssignments assignments, ShopMemberships memberships,
                            UserDirectory users, PriceNotices notices, Clock clock) {
        this.store = store;
        this.groups = groups;
        this.setup = setup;
        this.services = services;
        this.assignments = assignments;
        this.memberships = memberships;
        this.users = users;
        this.notices = notices;
        this.clock = clock;
    }

    /** 404 SERVICE_NOT_FOUND; 400 VALIDATION_FAILED when that is its price. One about the same service still waiting is over. */
    @Transactional
    public TeamPriceGroup suggest(UUID adminId, UUID shopId, UUID serviceId, long paise) {
        groups.requireSuperAdmin(adminId);
        question(adminId, shopId, serviceId, paise);
        return groups.teamView(shopId);
    }

    /** Every price of the salon, for a super admin or the field agent it is assigned to (404 for another). */
    @Transactional(readOnly = true)
    public TeamPrices prices(UUID adminId, UUID shopId) {
        assignments.requireCanSee(adminId, shopId);
        return view(shopId);
    }

    /** As suggest, for the field agent who is checking this salon too. 403 OWN_SHOP: nobody asks about the salon they work in. */
    @Transactional
    public TeamPrices ask(UUID adminId, UUID shopId, UUID serviceId, long paise) {
        assignments.requireCanSee(adminId, shopId);
        if (memberships.find(adminId).filter(m -> m.shopId().equals(shopId)).isPresent()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWN_SHOP", "You can't decide on a shop you belong to. Ask another admin.");
        }
        question(adminId, shopId, serviceId, paise);
        return view(shopId);
    }

    /** Under the service's row: of two asked at once the second takes the first's place, or is the same one and tells the owner nothing. */
    private void question(UUID adminId, UUID shopId, UUID serviceId, long paise) {
        long price = store.lockPrice(shopId, serviceId).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "SERVICE_NOT_FOUND", "No such service."));
        if (price == paise) {
            throw SalonCalendar.invalid("pricePaise", "is its price already");
        }
        Suggestion waits = store.openSuggestion(serviceId).orElse(null);
        if (waits != null && waits.open() && waits.newPaise() == paise) {
            return;
        }
        Instant now = clock.instant();
        store.suggest(shopId, serviceId, price, paise, adminId, now);
        notices.asked(shopId, services.findByIdAndShopId(serviceId, shopId).orElseThrow().details().name(), price, paise, now);
    }

    private TeamPrices view(UUID shopId) {
        String name = store.salon(shopId).orElseThrow(PriceGroupDesk::noSalon).name();
        List<SalonServiceItem> active = services.findByShopIdInAndActiveTrueOrderBySortOrderAscNameAsc(List.of(shopId));
        Map<UUID, List<Suggestion>> asked = store.latestSuggestions(shopId).stream().collect(Collectors.groupingBy(Suggestion::serviceId));
        Map<UUID, Person> people = asked.isEmpty() ? Map.of() : users.find(asked.values().stream().flatMap(List::stream).map(Suggestion::by)
                .distinct().toList());
        return new TeamPrices(shopId, name, active.stream().map(s -> {
            List<Suggestion> his = asked.getOrDefault(s.getId(), List.of());
            WaitingQuestion waits = his.stream().filter(Suggestion::open).findFirst().map(q -> new WaitingQuestion(q.id(), q.newPaise(), q.at(),
                    people.containsKey(q.by()) ? people.get(q.by()).name() : null)).orElse(null);
            return new TeamPrice(s.getId(), s.details().name(), s.details().pricePaise(), s.details().priceIsFrom(), s.details().durationMin(),
                    waits, his.stream().map(Suggestion::answer).filter(a -> "YES".equals(a) || "NO".equals(a)).findFirst().orElse(null));
        }).toList());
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
