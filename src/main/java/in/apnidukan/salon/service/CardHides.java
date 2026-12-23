package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.salon.repo.CardHideStore;
import in.apnidukan.salon.repo.CardHideStore.Due;
import in.apnidukan.salon.repo.CardSendStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A card with something of the owner's own on it (picture, words or link) that customers say isn't right to show hides by
 * itself until our team has looked: after three different customers in 30 days, or when one said so of his own picture and
 * nobody looked for an hour. Asked every minute, by one server (CardReports), so reports that come together can't miss each
 * other. The salon's and the owner's rows are held, as in a save and in our team's calls.
 */
@Service
class CardHides {

    private final CardHideStore store;
    private final CardSendStore sends;
    private final ShopMemberships memberships;
    private final Notifications notifications;

    CardHides(CardHideStore store, CardSendStore sends, ShopMemberships memberships, Notifications notifications) {
        this.store = store;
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
            changed(store.hide(card.cardId(), now));
        }
    }

    /** Our team found nothing wrong with it. The caller holds the rows. */
    @Transactional
    public void fine(UUID cardId, Instant upTo, UUID by, Instant now) {
        changed(store.fine(cardId, upTo, by, now));
    }

    /** The lists of the people who have it must be read again. */
    private void changed(List<UUID> cards) {
        if (!cards.isEmpty()) {
            notifications.listsChanged(sends.peopleWith(cards));
        }
    }
}
