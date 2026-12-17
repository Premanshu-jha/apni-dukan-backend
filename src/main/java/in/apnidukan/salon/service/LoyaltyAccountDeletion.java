package in.apnidukan.salon.service;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.salon.repo.LoyaltyStore;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * A deleted account's loyalty: the visits counted for it and its rewards not used yet go at every salon; the rewards
 * it was given stay in the salons' "Rewards given", with the now nameless account.
 */
@Component
@Order(11)
class LoyaltyAccountDeletion implements AccountDeletionListener {

    private final LoyaltyStore store;

    LoyaltyAccountDeletion(LoyaltyStore store) {
        this.store = store;
    }

    @Override
    public void accountDeleted(UUID userId, Instant now) {
        store.forget(Loyalty.online(userId));
    }
}
