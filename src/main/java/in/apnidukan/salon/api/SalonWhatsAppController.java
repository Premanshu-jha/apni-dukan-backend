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
    /**
     * @param waWords the tick's words the app shows (today's, or "2026-12-21"): only an app that sends one of these is offered the
     *                tick (available); an older app, which shows the words of 17 Dec, isn't (Sneha's M5)
     */
    public record NumberRequest(@NotBlank @Size(max = 20) String phone, @Size(max = 20) String waWords) {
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
        return whatsApp.numberState(currentUser.get().userId(), body.phone(), body.waWords());
    }

    /** A customer's WhatsApp and birthday rows (owner and helpers). 404 CUSTOMER_NOT_FOUND. */
    @GetMapping("/api/v1/salon/customers/{id}/whatsapp")
    public SalonWhatsApp.CustomerRows customer(@PathVariable UUID id) {
        return whatsApp.customer(currentUser.get().userId(), id);
    }

    /** Walk-ins' birthdays aren't kept any more (21 Dec 2026): always 409 BIRTHDAY_NOT_KEPT (SalonWhatsApp.addBirthday). */
    @PutMapping("/api/v1/salon/customers/{id}/birthday")
    public SalonWhatsApp.CustomerRows addBirthday(@PathVariable UUID id, @RequestBody BirthdayRequest body) {
        return whatsApp.addBirthday(currentUser.get().userId(), id, body.month(), body.day());
    }

    /** Removes a walk-in customer's birthday at once. */
    @DeleteMapping("/api/v1/salon/customers/{id}/birthday")
    public SalonWhatsApp.CustomerRows removeBirthday(@PathVariable UUID id) {
        return whatsApp.removeBirthday(currentUser.get().userId(), id);
    }

    /** This month's WhatsApp thank-yous (Subscription); cap 0: no monthly count since 21 Dec 2026. */
    @GetMapping("/api/v1/salon/whatsapp/month")
    public WalkInWhatsApp.MonthView month() {
        return whatsApp.month(currentUser.get().userId());
    }

    /** The salon's own line in its in-app come-back reminders and birthday wishes (owner and helpers). */
    @GetMapping("/api/v1/salon/message-lines")
    public SalonWhatsApp.MessageLines messageLines() {
        return whatsApp.messageLines(currentUser.get().userId());
    }

    /**
     * Sets them (owner; Grow and Pro): {comeBack?, birthday?}, each at most 100 characters; left out stays, "" removes.
     * 400 VALIDATION_FAILED, 403, 409 PLAN_FEATURE.
     */
    @PutMapping("/api/v1/salon/message-lines")
    public SalonWhatsApp.MessageLines setMessageLines(@RequestBody MessageLinesRequest body) {
        return whatsApp.setMessageLines(currentUser.get().userId(), body.comeBack(), body.birthday());
    }

    public record MessageLinesRequest(@Size(max = 400) String comeBack, @Size(max = 400) String birthday) {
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
