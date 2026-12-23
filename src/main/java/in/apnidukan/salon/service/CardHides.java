package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.repo.CardHideStore;
import in.apnidukan.salon.repo.CardHideStore.Due;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A card with something of the owner's own on it (picture, words or link) that customers say isn't right to show hides by
 * itself until our team has looked: after three different customers in 30 days, or when one said so of his own picture and
 * nobody looked for an hour. Whose word counts for that is in CardHideStore; our team is told of every one at once. Asked
 * every minute, by one server (CardReports), so reports that come together can't miss each other. The salon's and the owner's rows are held, as in a save and in our team's calls.
 */
@Service
class CardHides {

    static final String TYPE = "SALON_CARD_HIDDEN";
    /** Below this many people who got or saw it, the owner could work out who told us. */
    static final int ENOUGH_VIEWERS = 5;

    private final CardHideStore store;
    private final SalonOwnCardStore cards;
    private final CardSendStore sends;
    private final ShopMemberships memberships;
    private final Notifications notifications;

    CardHides(CardHideStore store, SalonOwnCardStore cards, CardSendStore sends, ShopMemberships memberships,
              Notifications notifications) {
        this.store = store;
        this.cards = cards;
        this.sends = sends;
        this.memberships = memberships;
        this.notifications = notifications;
    }

    List<Due> due(Instant now) {
        return store.due(now);
    }

    @Transactional
    public void hide(Due card, Instant now) {
        if (memberships.lockOwner(card.shopId(), card.ownerId())) {
            List<UUID> hidden = store.hide(card.cardId(), now);
            changed(hidden);
            tell(card, hidden, now);
        }
    }

    /** One notice to the owner, if it is a card he has now: never who told us, nor how many. */
    private void tell(Due card, List<UUID> hidden, Instant now) {
        UUID his = cards.current(card.shopId()).stream().filter(c -> c.on() && hidden.contains(c.id())).map(SalonCard::id)
                .findFirst().orElse(null);
        if (his != null && sends.viewers(card.shopId(), hidden) >= ENOUGH_VIEWERS) {
            notifications.queue(new Notice(card.ownerId(), TYPE, his, now, "We are checking your card",
                    "We don't show it for now. Our team will look at it, usually by tomorrow. You don't need to do anything. "
                            + "Questions? Write to us.", SalonCardDesk.PAGE, Map.of()).in(TYPE, Map.of()));
        }
    }

    /** Our team found nothing wrong with it. The caller holds the rows. */
    @Transactional
    public void fine(UUID cardId, Instant upTo, UUID by, Instant now) {
        changed(store.fine(cardId, upTo, by, now));
    }

    /** Our team put these back after a wrong take-off. The caller holds the rows. */
    @Transactional
    public void putBack(List<UUID> cardIds, UUID by, Instant now) {
        store.putBack(cardIds, by, now);
        changed(cardIds);
    }

    /** The lists of the people who have it must be read again. */
    private void changed(List<UUID> cards) {
        if (!cards.isEmpty()) {
            notifications.listsChanged(sends.peopleWith(cards));
        }
    }
}
