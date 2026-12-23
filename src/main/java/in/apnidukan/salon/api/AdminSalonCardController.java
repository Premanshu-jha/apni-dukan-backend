package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonOwnCardViews.TakeOff;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCard;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCheck;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamChecks;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamNo;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamYes;
import in.apnidukan.salon.service.CardCheckDesk;
import in.apnidukan.salon.service.SalonCardDesk;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** The admin website: the salons' own cards, for support people and super admins (403 SUPPORT_ONLY). */
@RestController
@RequestMapping("/api/v1/admin/salon-cards")
public class AdminSalonCardController {

    private final SalonCardDesk desk;
    private final CardCheckDesk checks;
    private final CurrentUserProvider currentUser;

    public AdminSalonCardController(SalonCardDesk desk, CardCheckDesk checks, CurrentUserProvider currentUser) {
        this.desk = desk;
        this.checks = checks;
        this.currentUser = currentUser;
    }

    /** What customers told us about, at most 50. */
    @GetMapping("/reported")
    public List<TeamCard> reported() {
        return desk.reported(currentUser.get().userId());
    }

    /** One salon's, at most 50. */
    @GetMapping
    public List<TeamCard> ofSalon(@RequestParam UUID shopId) {
        return desk.ofSalon(currentUser.get().userId(), shopId);
    }

    /** Off everywhere at once; the owner is told why. 404 CARD_NOT_FOUND, 400 VALIDATION_FAILED. */
    @PostMapping("/{cardId}/take-off")
    public TeamCard takeOff(@PathVariable UUID cardId, @Valid @RequestBody TakeOff body) {
        return desk.takeOff(currentUser.get().userId(), cardId, body.reason());
    }

    /** Somebody told us its photo was made with AI: from now on every card with it says so. 400 without a photo. */
    @PostMapping("/{cardId}/made-with-ai")
    public TeamCard madeWithAi(@PathVariable UUID cardId) {
        return desk.madeWithAi(currentUser.get().userId(), cardId);
    }

    /** Own pictures and words a person must decide on, the longest waiting first, at most 50; and the stopped salons. */
    @GetMapping("/checks")
    public TeamChecks checks() {
        return checks.list(currentUser.get().userId());
    }

    /** 404 CHECK_NOT_FOUND; 409 CHECK_OVER: decided, or he chose something else. */
    @GetMapping("/checks/{id}")
    public TeamCheck check(@PathVariable UUID id) {
        return checks.one(currentUser.get().userId(), id);
    }

    /** It goes on; the owner is told. 409 CHECK_OVER. */
    @PostMapping("/checks/{id}/yes")
    public TeamChecks yes(@PathVariable UUID id, @Valid @RequestBody TeamYes body) {
        return checks.yes(currentUser.get().userId(), id, Boolean.TRUE.equals(body.madeWithAi()));
    }

    /** It doesn't; the owner is told why. 409 CHECK_OVER, 400 for a reason that isn't one of that part. */
    @PostMapping("/checks/{id}/no")
    public TeamChecks no(@PathVariable UUID id, @Valid @RequestBody TeamNo body) {
        return checks.no(currentUser.get().userId(), id, body.part(), body.reason());
    }

    /** A stopped salon may add own pictures and words again. */
    @PostMapping("/checks/allow/{shopId}")
    public TeamChecks allow(@PathVariable UUID shopId) {
        return checks.allow(currentUser.get().userId(), shopId);
    }

    /** A wrong take-off undone. */
    @PostMapping("/{cardId}/put-back")
    public TeamCard putBack(@PathVariable UUID cardId) {
        return desk.putBack(currentUser.get().userId(), cardId);
    }
}
