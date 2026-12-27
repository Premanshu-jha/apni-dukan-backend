package in.apnidukan.salon.service;

import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.PublicNumberConsent;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.PublicNumberStore.Answer;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Which number customers are shown for a salon, on its page before they book and on their booking (E-Commerce Rules 5(3)(a)): one
 * rule, in one place ({@link #of}); nothing else decides it.
 */
@Component
class PublicNumberRule {

    private final PublicNumberStore store;
    private final PublicNumberConsent consent;
    private final SalonOwnCards cards;
    private final UserDirectory users;
    private final NumberNeeded needed;

    PublicNumberRule(PublicNumberStore store, PublicNumberConsent consent, SalonOwnCards cards, UserDirectory users,
                     NumberNeeded needed) {
        this.store = store;
        this.consent = consent;
        this.cards = cards;
        this.users = users;
        this.needed = needed;
    }

    /**
     * @param number null: none
     * @param chosen the owner chose it for everybody: whoever books sees it, always
     */
    record Shown(String number, boolean chosen) {
    }

    /**
     * THE RULE. The owner agreed to a policy that says everybody sees it, and answered which number: that one. Else none, and the salon
     * takes no new online bookings ({@link NumberNeeded}, with which this must agree). Only a salon that was live before the rule goes
     * on as before until its day: the number shows if he had asked for it with "Show my number", and it takes bookings. One he took back
     * shows nowhere.
     */
    Shown of(UUID shopId) {
        Answer a = store.settled(shopId).orElse(null);
        if (a != null && consent.numberShown(shopId)) {
            return new Shown(number(a), true);
        }
        if (store.of(shopId).filter(Answer::takenBack).isPresent()) {
            return new Shown(null, false);
        }
        return new Shown(missing(shopId) ? null : cards.phoneShown(shopId), false);
    }

    String shown(UUID shopId) {
        return of(shopId).number();
    }

    /**
     * Customers see the number the owner signs in with, and will see the next one when he changes it. Of before the rule ("Show my
     * number") it is always that one.
     */
    boolean isSignInNumber(UUID shopId) {
        Shown shown = of(shopId);
        return shown.number() != null && (!shown.chosen() || store.settled(shopId).filter(Answer::same).isPresent());
    }

    /** What it means for a salon that no number shows. */
    boolean missing(UUID shopId) {
        return switch (needed.who()) {
            case NOBODY -> false;
            case NEW_SALONS -> !store.liveBefore(shopId);
            case EVERYBODY -> true;
        };
    }

    /** The day it stops taking bookings without one; null: not decided, or it is over. */
    LocalDate stopsOn() {
        return needed.who() == NumberNeeded.Who.EVERYBODY ? null : needed.everybodyFrom().orElse(null);
    }

    /** The number of a settled answer; his own is read as it is now, so it follows a change of the number he signs in with. */
    String number(Answer a) {
        return a.same() ? phoneOf(a.ownerId()) : a.number();
    }

    String phoneOf(UUID userId) {
        Person p = users.find(List.of(userId)).get(userId);
        return p == null ? null : p.phone();
    }
}
