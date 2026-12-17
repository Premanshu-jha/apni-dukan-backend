package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.OfferResults;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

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

    /** 403 NOT_ALLOWED (barbers), 404 OFFER_NOT_FOUND, 409 PLAN_FEATURE, 409 WRONG_STATUS (still running). */
    @GetMapping("/api/v1/salon/offers/{id}/result")
    public OfferResults.Result result(@PathVariable UUID id) {
        return results.result(currentUser.get().userId(), id);
    }
}
