package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonOwnCardViews.AdPage;
import in.apnidukan.salon.api.SalonOwnCardViews.Hidden;
import in.apnidukan.salon.api.SalonOwnCardViews.HomeAd;
import in.apnidukan.salon.api.SalonOwnCardViews.OpenedAd;
import in.apnidukan.salon.api.SalonOwnCardViews.Report;
import in.apnidukan.salon.api.SalonOwnCardViews.Reported;
import in.apnidukan.salon.api.SalonOwnCardViews.SeenCards;
import in.apnidukan.salon.service.SalonAds;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The customer app: ads of salons near the person ({@link SalonAds}). Sign-in needed; every answer is of ads, and the app
 * marks each "Ad".
 */
@RestController
@RequestMapping("/api/v1/featured")
public class SalonAdController {

    private final SalonAds ads;
    private final CurrentUserProvider currentUser;

    public SalonAdController(SalonAds ads, CurrentUserProvider currentUser) {
        this.ads = ads;
        this.currentUser = currentUser;
    }

    /** The one for Home, with the salon list's own filters; {"ad": null, "more": false} when there is none. */
    @GetMapping
    public HomeAd home(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng,
                       @RequestParam(required = false) Set<SalonCategory> category,
                       @RequestParam(required = false) Set<SalonLevel> level) {
        return ads.home(me(), lat, lng, category == null ? Set.of() : category, level == null ? Set.of() : level);
    }

    /** "See all", a page; the next one with the last ad's salon (after) and the answer's asOf. */
    @GetMapping("/all")
    public AdPage all(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng,
                      @RequestParam(required = false) Set<SalonCategory> category,
                      @RequestParam(required = false) Set<SalonLevel> level,
                      @RequestParam(required = false) UUID after, @RequestParam(required = false) Instant asOf) {
        return ads.all(me(), lat, lng, category == null ? Set.of() : category, level == null ? Set.of() : level, after, asOf);
    }

    /** Full screen. 404 CARD_NOT_FOUND. */
    @GetMapping("/{cardId}")
    public OpenedAd open(@PathVariable UUID cardId, @RequestParam(required = false) BigDecimal lat,
                         @RequestParam(required = false) BigDecimal lng) {
        if ((lat == null) != (lng == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("lng", "send lat and lng together"));
        }
        return ads.open(me(), cardId, lat, lng);
    }

    /** Shown for three seconds, opened, the link or Call tapped; safe to send again. 429 TOO_MANY_REQUESTS. */
    @PostMapping("/seen")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void seen(@Valid @RequestBody SeenCards body) {
        ads.seen(me(), body.cards());
    }

    /** "Don't show me this ad": none of this salon's. 404 SALON_NOT_FOUND. */
    @PutMapping("/hidden/{salonId}")
    public Hidden hide(@PathVariable UUID salonId) {
        return ads.hide(me(), salonId);
    }

    /** "Undo". */
    @DeleteMapping("/hidden/{salonId}")
    public Hidden showAgain(@PathVariable UUID salonId) {
        return ads.showAgain(me(), salonId);
    }

    /** "Tell us about this ad". 404 CARD_NOT_FOUND; 429 TOO_MANY_REPORTS, TOO_MANY_MESSAGES. */
    @PostMapping("/{cardId}/report")
    public Reported report(@PathVariable UUID cardId, @Valid @RequestBody Report body) {
        return ads.report(me(), cardId, body);
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
