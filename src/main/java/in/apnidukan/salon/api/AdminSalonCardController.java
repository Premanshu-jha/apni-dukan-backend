package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonOwnCardViews.TakeOff;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCard;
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
    private final CurrentUserProvider currentUser;

    public AdminSalonCardController(SalonCardDesk desk, CurrentUserProvider currentUser) {
        this.desk = desk;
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

    /** A wrong take-off undone. */
    @PostMapping("/{cardId}/put-back")
    public TeamCard putBack(@PathVariable UUID cardId) {
        return desk.putBack(currentUser.get().userId(), cardId);
    }
}
