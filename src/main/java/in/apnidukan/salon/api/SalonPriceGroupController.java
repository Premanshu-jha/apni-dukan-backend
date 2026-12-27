package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.PriceGroupViews.AnswerSuggestion;
import in.apnidukan.salon.api.PriceGroupViews.PriceGroupView;
import in.apnidukan.salon.api.PriceGroupViews.TellUs;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The partner app: the salon's price group. The owner's only (403 OWNER_ONLY), from the first service on, live or not. */
@RestController
@RequestMapping("/api/v1/salon")
public class SalonPriceGroupController {

    private final PriceGroupDesk groups;
    private final PriceSuggestions suggestions;
    private final CurrentUserProvider currentUser;

    public SalonPriceGroupController(PriceGroupDesk groups, PriceSuggestions suggestions, CurrentUserProvider currentUser) {
        this.groups = groups;
        this.suggestions = suggestions;
        this.currentUser = currentUser;
    }

    /** Which group, why, when it moves and what to add. Read it again after a service was saved. */
    @GetMapping("/price-group")
    public PriceGroupView mine() {
        return groups.mine(me());
    }

    /** "Is this wrong? Tell us": 2 to 500 characters; told again before we answered, the new words count. */
    @PutMapping("/price-group/note")
    public PriceGroupView tellUs(@Valid @RequestBody TellUs body) {
        return groups.tellUs(me(), body.words());
    }

    /** The "Levels are gone" card was shown: levelsGone is false from now on. */
    @PostMapping("/price-group/levels-gone-seen")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void levelsGoneSeen() {
        groups.levelsGoneSeen(me());
    }

    /** Yes changes the price, no leaves it. 404 SUGGESTION_NOT_FOUND; 409 SUGGESTION_OVER: there is nothing to answer any more. */
    @PostMapping("/price-suggestions/{id}/answer")
    public PriceGroupView answer(@PathVariable UUID id, @Valid @RequestBody AnswerSuggestion body) {
        return suggestions.answer(me(), id, body.yes());
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
