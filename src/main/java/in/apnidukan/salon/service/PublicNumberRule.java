package in.apnidukan.salon.service;

import in.apnidukan.common.context.PublicNumberConsent;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.PublicNumberStore.Answer;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Which number customers are shown for a salon, on its page before they book and on their booking (E-Commerce Rules 5(3)(a)): one
 * rule, in one place ({@link #shown}); nothing else decides it.
 */
@Component
class PublicNumberRule {

    private final PublicNumberStore store;
    private final PublicNumberConsent consent;
    private final SalonOwnCards cards;
    private final UserDirectory users;

    PublicNumberRule(PublicNumberStore store, PublicNumberConsent consent, SalonOwnCards cards, UserDirectory users) {
        this.store = store;
        this.consent = consent;
        this.cards = cards;
        this.users = users;
    }

    /**
     * THE RULE. The owner agreed to a policy that says everybody sees it, and answered which number: that one. Else as before this
     * version, until our legal expert has confirmed what a salon without an answer may do: the number shows only for an owner who
     * asked for it with "Show my number", and the salon goes on taking bookings.
     *
     * @return null: none
     */
    String shown(UUID shopId) {
        Answer a = store.settled(shopId).orElse(null);
        if (a == null || !consent.numberShown(shopId)) {
            return cards.phoneShown(shopId);
        }
        return number(a);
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
