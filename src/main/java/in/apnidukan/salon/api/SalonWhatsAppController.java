package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.SalonWhatsApp;
import in.apnidukan.salon.service.WalkInWhatsApp;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The walk-in WhatsApp and birthdays (Grow and Pro): a typed number's state for the walk-in form, a customer's
 * WhatsApp and birthday rows, this month's messages; and the customer app's own birthday. See SalonWhatsApp.
 */
@RestController
public class SalonWhatsAppController {

    /** A typed number (in the body: a number never goes in a URL). */
    public record NumberRequest(@NotBlank @Size(max = 20) String phone) {
    }

    /** A birthday: day and month only. */
    public record BirthdayRequest(Integer month, Integer day) {
    }

    private final SalonWhatsApp whatsApp;
    private final CurrentUserProvider currentUser;

    public SalonWhatsAppController(SalonWhatsApp whatsApp, CurrentUserProvider currentUser) {
        this.whatsApp = whatsApp;
        this.currentUser = currentUser;
    }

    /**
     * The walk-in form's line for a typed number (anyone who may add walk-ins). 400 INVALID_PHONE; 429
     * TOO_MANY_REQUESTS (120 an hour per person, with the loyalty number); 503 SERVICE_BUSY.
     */
    @PostMapping("/api/v1/salon/walk-ins/number")
    public SalonWhatsApp.NumberState number(@Valid @RequestBody NumberRequest body) {
        return whatsApp.numberState(currentUser.get().userId(), body.phone());
    }

    /** A customer's WhatsApp and birthday rows (owner and helpers). 404 CUSTOMER_NOT_FOUND. */
    @GetMapping("/api/v1/salon/customers/{id}/whatsapp")
    public SalonWhatsApp.CustomerRows customer(@PathVariable UUID id) {
        return whatsApp.customer(currentUser.get().userId(), id);
    }

    /** Adds or changes a walk-in customer's birthday. 409 BIRTHDAY_NEEDS_YES, PLAN_FEATURE. */
    @PutMapping("/api/v1/salon/customers/{id}/birthday")
    public SalonWhatsApp.CustomerRows addBirthday(@PathVariable UUID id, @RequestBody BirthdayRequest body) {
        return whatsApp.addBirthday(currentUser.get().userId(), id, body.month(), body.day());
    }

    /** Removes a walk-in customer's birthday at once. */
    @DeleteMapping("/api/v1/salon/customers/{id}/birthday")
    public SalonWhatsApp.CustomerRows removeBirthday(@PathVariable UUID id) {
        return whatsApp.removeBirthday(currentUser.get().userId(), id);
    }

    /** This month's WhatsApp messages and the cap (Subscription); cap 0 on Start. */
    @GetMapping("/api/v1/salon/whatsapp/month")
    public WalkInWhatsApp.MonthView month() {
        return whatsApp.month(currentUser.get().userId());
    }

    /** The customer app: their own birthday (null when none). */
    @GetMapping("/api/v1/me/birthday")
    public SalonWhatsApp.Birthday myBirthday() {
        return whatsApp.myBirthday(currentUser.get().userId());
    }

    @PutMapping("/api/v1/me/birthday")
    public SalonWhatsApp.Birthday setMyBirthday(@RequestBody BirthdayRequest body) {
        return whatsApp.setMyBirthday(currentUser.get().userId(), body.month(), body.day());
    }

    @DeleteMapping("/api/v1/me/birthday")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMyBirthday() {
        whatsApp.removeMyBirthday(currentUser.get().userId());
    }
}
