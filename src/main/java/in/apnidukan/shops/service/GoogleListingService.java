package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.shops.domain.ShopMember;
import in.apnidukan.shops.domain.ShopRole;
import in.apnidukan.shops.repo.GoogleListingStore;
import in.apnidukan.shops.repo.ShopMemberRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * The owner's "Get found on Google Maps too" card: shown while his salon is known not to be on Google Maps and he
 * hasn't answered it; "I've added it" or "Not now" puts it away for good.
 */
@Service
public class GoogleListingService {

    /** Google's own page for adding a business (free); opened in the phone's browser or Google Maps. */
    public static final String ADD_URL = "https://business.google.com/create";

    /** The card: whether to show it, and where its button goes. */
    public record Card(boolean show, String addUrl) {
    }

    private final GoogleListingStore store;
    private final ShopMemberRepository members;
    private final Clock clock;

    public GoogleListingService(GoogleListingStore store, ShopMemberRepository members, Clock clock) {
        this.store = store;
        this.members = members;
        this.clock = clock;
    }

    /** The owner's card while the salon is live (a helper or barber never gets one: show false). */
    @Transactional(readOnly = true)
    public Card card(UUID userId) {
        ShopMember m = members.findByUserId(userId).orElse(null);
        if (m == null || m.getRole() != ShopRole.OWNER) {
            return new Card(false, ADD_URL);
        }
        boolean show = store.approved(m.getShopId()) && store.state(m.getShopId())
                .map(s -> "MISSING".equals(s.status()) && !s.answered()).orElse(false);
        return new Card(show, ADD_URL);
    }

    /** "ADDED" or "NOT_NOW": the card goes. Owner only (403 OWNER_ONLY); answering twice changes nothing. */
    @Transactional
    public Card answer(UUID userId, String answer) {
        if (!"ADDED".equals(answer) && !"NOT_NOW".equals(answer)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "answer must be ADDED or NOT_NOW");
        }
        ShopMember m = members.findByUserId(userId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_SHOP",
                "You haven't registered or joined a shop yet."));
        if (m.getRole() != ShopRole.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the owner can do this.");
        }
        Instant now = clock.instant();
        store.answer(m.getShopId(), answer, now,
                "ADDED".equals(answer) ? now.plus(SalonGoogleListingJob.AFTER_ADDED) : null);
        return new Card(false, ADD_URL);
    }
}
