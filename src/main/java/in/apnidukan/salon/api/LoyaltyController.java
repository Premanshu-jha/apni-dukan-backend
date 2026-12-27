package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.Loyalty;
import in.apnidukan.salon.service.NumberReads;
import in.apnidukan.salon.service.SalonDayService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * Pro loyalty (Loyalty): the Loyalty screen (owner and helpers; the owner changes the rule), its rewards given page
 * by page, and a walk-in's number at the counter (anyone who may add walk-ins). docs/grow-pro/api.md §4.
 */
@RestController
public class LoyaltyController {

    /** The owner's rule: both numbers (4-10 visits, 10-100%). */
    public record Rule(Integer every, Integer percent) {
    }

    /** Off, or on again with both numbers or as they are. */
    public record Switch(Boolean on, Integer every, Integer percent) {
    }

    /** A typed number (in the body: a number never goes in a URL). */
    public record NumberRequest(@NotBlank @Size(max = 20) String phone) {
    }

    /**
     * The walk-in form's prices for a typed number (null: none typed yet); {@code at}: a walk-in kept for later today (as
     * GET's ?at=).
     */
    public record PricesRequest(@Size(max = 20) String phone, Instant at) {
    }

    private final Loyalty loyalty;
    private final SalonDayService day;
    private final CurrentUserProvider currentUser;
    private final NumberReads numberReads;

    public LoyaltyController(Loyalty loyalty, SalonDayService day, CurrentUserProvider currentUser,
                             NumberReads numberReads) {
        this.numberReads = numberReads;
        this.loyalty = loyalty;
        this.day = day;
        this.currentUser = currentUser;
    }

    @GetMapping("/api/v1/salon/loyalty")
    public Loyalty.Overview get() {
        return loyalty.overview(currentUser.get().userId());
    }

    /** 400 VALIDATION_FAILED (details.every, details.percent), 403 OWNER_ONLY, 409 PLAN_FEATURE, LOYALTY_OFF. */
    @PutMapping("/api/v1/salon/loyalty")
    public Loyalty.Overview change(@RequestBody Rule in) {
        return loyalty.change(currentUser.get().userId(), in.every(), in.percent());
    }

    /** Off and on (README "Loyalty off and on"): 400 VALIDATION_FAILED, 403 OWNER_ONLY, 409 PLAN_FEATURE. */
    @PutMapping("/api/v1/salon/loyalty/switch")
    public Loyalty.Overview switchTo(@RequestBody Switch in) {
        return loyalty.switchTo(currentUser.get().userId(), in.on(), in.every(), in.percent());
    }

    @GetMapping("/api/v1/salon/loyalty/rewards")
    public Loyalty.RewardsPage rewards(@RequestParam(required = false) Instant afterAt,
                                       @RequestParam(required = false) UUID afterId) {
        return loyalty.rewardsPage(currentUser.get().userId(), afterAt, afterId);
    }

    /** 400 INVALID_PHONE, 403 WALK_INS_NOT_ALLOWED, 429 TOO_MANY_REQUESTS, 503 SERVICE_BUSY. */
    @PostMapping("/api/v1/salon/loyalty/number")
    public Loyalty.NumberState number(@Valid @RequestBody NumberRequest body) {
        UUID me = currentUser.get().userId();
        // 120 distinct numbers an hour per person, with the WhatsApp number state and the prices (NumberReads: 429
        // TOO_MANY_REQUESTS; 503 SERVICE_BUSY while Redis doesn't answer); the same number again is free
        numberReads.require(me, body.phone());
        return loyalty.number(me, body.phone());
    }

    /**
     * The walk-in form's prices once a number is typed: every service with the number's loyalty reward where it is
     * lower than the offer ({@code reward} set when there is one), worked out here. 400 INVALID_PHONE. It tells
     * whether the number has a reward here, so it counts on the same 120 distinct numbers an hour as the number's other
     * lookups (Nikhil's R2, NumberReads: the minute's refresh of the same number is free): 429 TOO_MANY_REQUESTS, 503
     * SERVICE_BUSY. Without a number (null) it is what GET /salon/walk-ins/prices answers, and doesn't count; both ways it
     * says whether a visit with a number counts for loyalty now ({@code loyaltyCounts}), which GET's plain list can't.
     */
    @PostMapping("/api/v1/salon/walk-ins/prices")
    public BookingResponses.WalkInPrices walkInPrices(@Valid @RequestBody PricesRequest body) {
        UUID me = currentUser.get().userId();
        if (body.phone() == null) {
            return day.walkInPricesWithoutNumber(me, body.at());
        }
        numberReads.require(me, body.phone());
        return day.walkInPrices(me, body.at(), body.phone());
    }

    /** A customer's loyalty on their page: 403 NOT_ALLOWED, 404 CUSTOMER_NOT_FOUND, 409 PLAN_FEATURE. */
    @GetMapping("/api/v1/salon/customers/{id}/loyalty")
    public Loyalty.CustomerLoyalty customer(@PathVariable UUID id) {
        return loyalty.customer(currentUser.get().userId(), id);
    }
}
