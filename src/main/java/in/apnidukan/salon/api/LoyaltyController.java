package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.Loyalty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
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

    /** A typed number (in the body: a number never goes in a URL). */
    public record NumberRequest(@NotBlank @Size(max = 20) String phone) {
    }

    private final Loyalty loyalty;
    private final CurrentUserProvider currentUser;

    public LoyaltyController(Loyalty loyalty, CurrentUserProvider currentUser) {
        this.loyalty = loyalty;
        this.currentUser = currentUser;
    }

    @GetMapping("/api/v1/salon/loyalty")
    public Loyalty.Overview get() {
        return loyalty.overview(currentUser.get().userId());
    }

    /** 400 VALIDATION_FAILED (details.every, details.percent), 403 OWNER_ONLY, 409 PLAN_FEATURE. */
    @PutMapping("/api/v1/salon/loyalty")
    public Loyalty.Overview change(@RequestBody Rule in) {
        return loyalty.change(currentUser.get().userId(), in.every(), in.percent());
    }

    @GetMapping("/api/v1/salon/loyalty/rewards")
    public Loyalty.RewardsPage rewards(@RequestParam(required = false) Instant afterAt,
                                       @RequestParam(required = false) UUID afterId) {
        return loyalty.rewardsPage(currentUser.get().userId(), afterAt, afterId);
    }

    /** 400 INVALID_PHONE, 403 WALK_INS_NOT_ALLOWED. */
    @PostMapping("/api/v1/salon/loyalty/number")
    public Loyalty.NumberState number(@Valid @RequestBody NumberRequest in) {
        return loyalty.number(currentUser.get().userId(), in.phone());
    }
}
