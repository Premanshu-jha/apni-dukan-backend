package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.OfferResults;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** "Did my offer work?" (Pro): an ended offer's visits in its hours, and usually (OfferResults; api.md §5). */
@RestController
public class OfferResultController {

    private final OfferResults results;
    private final CurrentUserProvider currentUser;

    public OfferResultController(OfferResults results, CurrentUserProvider currentUser) {
        this.results = results;
        this.currentUser = currentUser;
    }

    /**
     * The results of up to 30 offers in one call (the offers list's ended ones): {results: [{offerId, visits,
     * usual}]}, running or unknown offers left out. 400 VALIDATION_FAILED (ids), 409 PLAN_FEATURE.
     */
    @GetMapping("/api/v1/salon/offers/results")
    public OfferResults.Batch results(@RequestParam List<UUID> ids) {
        return results.results(currentUser.get().userId(), ids);
    }

    /** 403 NOT_ALLOWED (barbers), 404 OFFER_NOT_FOUND, 409 PLAN_FEATURE, 409 WRONG_STATUS (still running). */
    @GetMapping("/api/v1/salon/offers/{id}/result")
    public OfferResults.Result result(@PathVariable UUID id) {
        return results.result(currentUser.get().userId(), id);
    }
}
