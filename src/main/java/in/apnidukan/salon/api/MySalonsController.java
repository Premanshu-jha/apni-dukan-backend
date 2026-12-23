package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.MySalonsResponses.MessagesView;
import in.apnidukan.salon.api.MySalonsResponses.SaveView;
import in.apnidukan.salon.api.MySalonsResponses.SavedSalons;
import in.apnidukan.salon.api.MySalonsResponses.StoppedSalons;
import in.apnidukan.salon.domain.ListedSalon;
import in.apnidukan.salon.service.MySalons;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The customer app: the salons I saved, and those whose messages I stopped. Sign-in needed. Changes are safe to repeat,
 * and every call counts as a salon read (429 TOO_MANY_REQUESTS past 60 a minute).
 */
@RestController
public class MySalonsController {

    private final MySalons salons;
    private final CurrentUserProvider currentUser;

    public MySalonsController(MySalons salons, CurrentUserProvider currentUser) {
        this.salons = salons;
        this.currentUser = currentUser;
    }

    /**
     * Save a salon: {"saved": true, "total": 3}. Also one that has left Clozest since ("Undo" in the list). 404
     * SALON_NOT_FOUND; 409 TOO_MANY_SAVED past 100 (details.max).
     */
    @PutMapping("/api/v1/me/saved-salons/{id}")
    public SaveView save(@PathVariable UUID id) {
        return salons.save(me(), id);
    }

    /** Take a salon off my list; also one that isn't on it. {"saved": false, "total": 2} */
    @DeleteMapping("/api/v1/me/saved-salons/{id}")
    public SaveView remove(@PathVariable UUID id) {
        return salons.remove(me(), id);
    }

    /**
     * My saved salons, the last saved first, 30 at a time (while {@code more}, the next page with the last one's savedAt
     * and id as afterAt and afterId). With lat and lng (both or neither), how far each is.
     */
    @GetMapping("/api/v1/me/saved-salons")
    public SavedSalons saved(@RequestParam(required = false) BigDecimal lat,
                             @RequestParam(required = false) BigDecimal lng,
                             @RequestParam(required = false) Instant afterAt,
                             @RequestParam(required = false) UUID afterId) {
        if ((lat == null) != (lng == null)) {
            throw invalid("lat", "send lat and lng together");
        }
        return salons.saved(me(), lat, lng, after(afterAt, afterId));
    }

    /**
     * Stop ({"on": false}) or start again ({"on": true}) this salon's reminders, birthday wishes and offers for me;
     * messages about my bookings always come. 404 SALON_NOT_FOUND when stopping one that was never on Clozest.
     */
    @PutMapping("/api/v1/salons/{id}/messages")
    public MessagesView messages(@PathVariable UUID id, @Valid @RequestBody SalonMessages body) {
        return salons.setMessages(me(), id, body.on());
    }

    /** See {@link #messages}. */
    public record SalonMessages(@NotNull Boolean on) {
    }

    /** The salons whose messages I stopped, the last stopped first; pages as saved-salons, with stoppedAt. */
    @GetMapping("/api/v1/me/stopped-salons")
    public StoppedSalons stopped(@RequestParam(required = false) Instant afterAt,
                                 @RequestParam(required = false) UUID afterId) {
        return salons.stopped(me(), after(afterAt, afterId));
    }

    private static ListedSalon after(Instant at, UUID id) {
        if ((at == null) != (id == null)) {
            throw invalid("afterId", "send afterAt and afterId together");
        }
        return id == null ? null : new ListedSalon(id, at);
    }

    private static ApiException invalid(String field, String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, problem));
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
