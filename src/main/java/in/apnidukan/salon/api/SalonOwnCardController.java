package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonOwnCardViews.OwnerCards;
import in.apnidukan.salon.api.SalonOwnCardViews.SetCard;
import in.apnidukan.salon.api.SalonOwnCardViews.SetOn;
import in.apnidukan.salon.api.SalonOwnCardViews.SetPhone;
import in.apnidukan.salon.api.SalonOwnCardViews.TypedLink;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.service.BookingService;
import in.apnidukan.salon.service.SalonOwnCards;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * "My own card": the salon owner's cards for his come-back reminders and birthday wishes (403 OWNER_ONLY for anyone else in
 * the salon). Each call counts as a salon read (429 TOO_MANY_REQUESTS). See SalonOwnCards.
 */
@RestController
@RequestMapping("/api/v1/salon/cards")
public class SalonOwnCardController {

    private final SalonOwnCards cards;
    private final BookingService bookings;
    private final CurrentUserProvider currentUser;

    public SalonOwnCardController(SalonOwnCards cards, BookingService bookings, CurrentUserProvider currentUser) {
        this.cards = cards;
        this.bookings = bookings;
        this.currentUser = currentUser;
    }

    @GetMapping
    public OwnerCards get() {
        return cards.get(me());
    }

    /**
     * The whole card, from the next message on. 400 CARD_WORDS_PHONE, CARD_WORDS_LINK, CARD_WORDS_PRICE,
     * PHOTO_NOT_APPROVED, CARD_PICTURE_GONE, VALIDATION_FAILED; 409 PLAN_FEATURE, CARD_TAKEN_OFF, CARD_CHECK_OFF,
     * CARD_OWN_STOPPED, CARD_REFUSED (details part, reason); 429 CARD_CHECKS_LIMIT (details.per DAY or MONTH). With a new
     * picture or new words of his own it is the card's {@code next} until it is checked.
     */
    @PutMapping("/{kind}")
    public OwnerCards save(@PathVariable CardKind kind, @Valid @RequestBody SetCard body) {
        UUID me = me();
        cards.save(me, kind, body);
        return cards.get(me);
    }

    /** Stops it (any plan), or turns it on again. 404 NO_CARD; 409 PLAN_FEATURE, CARD_TAKEN_OFF. */
    @PutMapping("/{kind}/on")
    public OwnerCards on(@PathVariable CardKind kind, @Valid @RequestBody SetOn body) {
        UUID me = me();
        cards.setOn(me, kind, body.on());
        return cards.get(me);
    }

    /**
     * Only "Show my number": on the salon's page, by the card he has and on the one being checked, which goes on being checked. Off on any plan. 404
     * NO_CARD; 409 PLAN_FEATURE; 400 for the birthday card.
     */
    @PutMapping("/{kind}/phone")
    public OwnerCards phone(@PathVariable CardKind kind, @Valid @RequestBody SetPhone body) {
        UUID me = me();
        cards.showPhone(me, kind, body.showPhone());
        return cards.get(me);
    }

    @DeleteMapping("/{kind}")
    public OwnerCards remove(@PathVariable CardKind kind) {
        UUID me = me();
        cards.remove(me, kind);
        return cards.get(me);
    }

    /** "Don't use this photo", or a refusal put away: only the card he has now is left. */
    @DeleteMapping("/{kind}/next")
    public OwnerCards dropNext(@PathVariable CardKind kind) {
        UUID me = me();
        cards.dropNext(me, kind);
        return cards.get(me);
    }

    /** "Is this a mistake? Tell us": our team looks at the refusal, once. 409 NOTHING_REFUSED. */
    @PostMapping("/{kind}/next/ask")
    public OwnerCards ask(@PathVariable CardKind kind) {
        UUID me = me();
        cards.ask(me, kind);
        return cards.get(me);
    }

    /** Cards have no link (V308). Apps installed before still ask what a typed one is: none can be used. 400 CARD_LINK. */
    @PostMapping("/link")
    public void link(@Valid @RequestBody TypedLink body) {
        me();
        throw new ApiException(HttpStatus.BAD_REQUEST, "CARD_LINK", "Cards can't have a link any more.",
                Map.of("reason", "NOT_THIS_PAGE"));
    }

    private UUID me() {
        UUID me = currentUser.get().userId();
        bookings.requireReadsLeft(me);
        return me;
    }
}
