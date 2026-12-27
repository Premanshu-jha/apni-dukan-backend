package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.PriceGroupViews.AskPrice;
import in.apnidukan.salon.api.PriceGroupViews.CorrectGroup;
import in.apnidukan.salon.api.PriceGroupViews.GroupIsRight;
import in.apnidukan.salon.api.PriceGroupViews.SuggestPrice;
import in.apnidukan.salon.api.PriceGroupViews.TeamPriceGroup;
import in.apnidukan.salon.api.PriceGroupViews.TeamPrices;
import in.apnidukan.salon.api.PriceGroupViews.WaitingNotes;
import in.apnidukan.salon.service.PriceSuggestions;
import in.apnidukan.salon.service.PriceGroupDesk;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The admin website: salons' price groups. Super admins only (403 SUPER_ADMIN_ONLY), but for the prices, about which the field agent a
 * salon is assigned to may ask too. Our team corrects a group, never a price: for that it asks the owner.
 */
@RestController
@RequestMapping("/api/v1/admin/price-groups")
public class AdminPriceGroupController {

    private final PriceGroupDesk groups;
    private final PriceSuggestions suggestions;
    private final CurrentUserProvider currentUser;

    public AdminPriceGroupController(PriceGroupDesk groups, PriceSuggestions suggestions, CurrentUserProvider currentUser) {
        this.groups = groups;
        this.suggestions = suggestions;
        this.currentUser = currentUser;
    }

    /** What owners told us, the longest waiting first, 20 a page, with how many wait. */
    @GetMapping("/notes")
    public WaitingNotes notes(@RequestParam(defaultValue = "1") int page) {
        return groups.waitingNotes(me(), page);
    }

    /** "The group is right": the owner reads the reason. 404 NOTE_NOT_FOUND, 409 NOTE_OVER. */
    @PostMapping("/notes/{id}/right")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void right(@PathVariable UUID id, @Valid @RequestBody GroupIsRight body) {
        groups.groupIsRight(me(), id, body.reason());
    }

    /** A salon's group, how it came to it, and the prices we asked about. 404 SALON_NOT_FOUND. */
    @GetMapping("/{shopId}")
    public TeamPriceGroup of(@PathVariable UUID shopId) {
        return groups.forTeam(me(), shopId);
    }

    /** Sets the group itself (null: none), with a reason; answers a waiting note. 404 SALON_NOT_FOUND. */
    @PutMapping("/{shopId}")
    public TeamPriceGroup correct(@PathVariable UUID shopId, @Valid @RequestBody CorrectGroup body) {
        return groups.correct(me(), shopId, body.group(), body.reason());
    }

    /** Asks the owner whether a price is typed wrong. 404 SERVICE_NOT_FOUND; 400 VALIDATION_FAILED on pricePaise. */
    @PostMapping("/{shopId}/price-suggestions")
    public TeamPriceGroup suggest(@PathVariable UUID shopId, @Valid @RequestBody SuggestPrice body) {
        return suggestions.suggest(me(), shopId, body.serviceId(), body.pricePaise());
    }

    /** Every price of a salon: for super admins, and the field agent it is assigned to (else 404). */
    @GetMapping("/{shopId}/prices")
    public TeamPrices prices(@PathVariable UUID shopId) {
        return suggestions.prices(me(), shopId);
    }

    /** Asks the owner about one of them; the same question again asks nothing new. 404 SERVICE_NOT_FOUND; 400 on pricePaise; 403 OWN_SHOP. */
    @PostMapping("/{shopId}/prices/{serviceId}/ask")
    public TeamPrices ask(@PathVariable UUID shopId, @PathVariable UUID serviceId, @Valid @RequestBody AskPrice body) {
        return suggestions.ask(me(), shopId, serviceId, body.pricePaise());
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
