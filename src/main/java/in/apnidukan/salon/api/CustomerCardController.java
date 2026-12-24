package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonOwnCardViews.OpenedCard;
import in.apnidukan.salon.api.SalonOwnCardViews.Report;
import in.apnidukan.salon.api.SalonOwnCardViews.Reported;
import in.apnidukan.salon.api.SalonOwnCardViews.SeenCards;
import in.apnidukan.salon.service.CustomerCards;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The customer app: a salon's own card that came with one of the person's messages. */
@RestController
@RequestMapping("/api/v1/me/cards")
public class CustomerCardController {

    private final CustomerCards cards;
    private final CurrentUserProvider currentUser;

    public CustomerCardController(CustomerCards cards, CurrentUserProvider currentUser) {
        this.cards = cards;
        this.currentUser = currentUser;
    }

    /** Full screen. 404 CARD_NOT_FOUND. */
    @GetMapping("/{id}")
    public OpenedCard open(@PathVariable UUID id) {
        return cards.open(currentUser.get().userId(), id);
    }

    /** Shown, opened, the link or Call tapped; safe to send again. 429 TOO_MANY_REQUESTS. */
    @PostMapping("/seen")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void seen(@Valid @RequestBody SeenCards body) {
        cards.seen(currentUser.get().userId(), body.cards());
    }

    /** "Tell us". 404 CARD_NOT_FOUND; 429 TOO_MANY_REPORTS, TOO_MANY_MESSAGES. */
    @PostMapping("/{id}/report")
    public Reported report(@PathVariable UUID id, @Valid @RequestBody Report body) {
        return cards.report(currentUser.get().userId(), id, body);
    }
}
