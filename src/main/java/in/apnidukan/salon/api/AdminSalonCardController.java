package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonOwnCardViews.Fine;
import in.apnidukan.salon.api.SalonOwnCardViews.TakeOff;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCard;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCards;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCheck;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamChecks;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamNo;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamPicture;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamYes;
import in.apnidukan.salon.api.SalonOwnCardViews.Unlock;
import in.apnidukan.salon.service.CardCheckDesk;
import in.apnidukan.salon.service.SalonCardDesk;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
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

    /** What our team must look at: page 1 is the most urgent, 50 a page, with how many there are. 400 VALIDATION_FAILED. */
    @GetMapping("/waiting")
    public TeamCards waiting(@RequestParam(defaultValue = "1") int page) {
        return desk.waiting(currentUser.get().userId(), page);
    }

    /** Its first page alone, for an admin website from before the pages. */
    @GetMapping("/reported")
    public List<TeamCard> reported() {
        return desk.waiting(currentUser.get().userId(), 1).cards();
    }

    /** What our team took off in the last 30 days, the latest first, at most 50: for undoing a mistake. */
    @GetMapping("/taken-off")
    public List<TeamCard> takenOff() {
        return desk.takenOff(currentUser.get().userId());
    }

    /** Nothing wrong with it: off the reported list until somebody tells us again. 404 CARD_NOT_FOUND. */
    @PostMapping("/{cardId}/fine")
    public TeamCard fine(@PathVariable UUID cardId, @Valid @RequestBody Fine body) {
        return desk.fine(currentUser.get().userId(), cardId, body.lastReportAt());
    }

    /** One salon's, at most 50: by its id, or by its code (1042) as a caller says it. 404 SALON_NOT_FOUND for no such code. */
    @GetMapping
    public List<TeamCard> ofSalon(@RequestParam(required = false) UUID shopId, @RequestParam(required = false) Long shopCode) {
        if ((shopId == null) == (shopCode == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("shopCode", "send shopId or shopCode"));
        }
        UUID me = currentUser.get().userId();
        return shopId == null ? desk.ofSalon(me, shopCode) : desk.ofSalon(me, shopId);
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

    /** Its picture, where the list had none: after a warning, on a tap of its own. In the security log. */
    @PostMapping("/checks/{id}/show")
    public TeamPicture show(@PathVariable UUID id) {
        return checks.show(currentUser.get().userId(), id);
    }

    /** Nobody may see this picture: refused, locked away, and the super admins are told. 409 CHECK_OVER. */
    @PostMapping("/checks/{id}/lock")
    public TeamChecks lockCheck(@PathVariable UUID id) {
        return checks.lock(currentUser.get().userId(), id);
    }

    /** The same for a card's own picture: off everywhere, and locked away. 400 for one of the salon's own photos. */
    @PostMapping("/{cardId}/lock")
    public TeamCard lock(@PathVariable UUID cardId) {
        return checks.lockCard(currentUser.get().userId(), cardId);
    }

    /** Super admins only (403 SUPER_ADMIN_ONLY), by the written procedure. 409 NOT_LOCKED. */
    @PostMapping("/locked/{pictureId}/unlock")
    public TeamChecks unlock(@PathVariable UUID pictureId, @Valid @RequestBody Unlock body) {
        return checks.unlock(currentUser.get().userId(), pictureId, body.why());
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

    /** A stopped salon may add own pictures and words again. 409 SALON_LOCKED while a picture is locked. */
    @PostMapping("/checks/allow/{shopId}")
    public TeamChecks allow(@PathVariable UUID shopId) {
        return checks.allow(currentUser.get().userId(), shopId);
    }

    /** A wrong take-off undone. 409 PICTURE_LOCKED: only a super admin can end that. */
    @PostMapping("/{cardId}/put-back")
    public TeamCard putBack(@PathVariable UUID cardId) {
        return desk.putBack(currentUser.get().userId(), cardId);
    }
}
