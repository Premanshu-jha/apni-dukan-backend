package in.apnidukan.shops.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.shops.service.GoogleListingService;
import in.apnidukan.shops.service.GoogleListingService.Card;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The owner's "Get found on Google Maps too" card on Today: whether to show it, and his answer to it. */
@RestController
@RequestMapping("/api/v1/shops/me/google-listing")
public class GoogleListingController {

    /** ADDED ("I've added it") or NOT_NOW. */
    public record Answer(@NotBlank String answer) {
    }

    private final GoogleListingService listing;
    private final CurrentUserProvider currentUser;

    public GoogleListingController(GoogleListingService listing, CurrentUserProvider currentUser) {
        this.listing = listing;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Card card() {
        return listing.card(currentUser.get().userId());
    }

    @PostMapping("/answer")
    public Card answer(@Valid @RequestBody Answer in) {
        return listing.answer(currentUser.get().userId(), in.answer());
    }
}
