package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.SignInNumberSeen;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

/**
 * {@link SignInNumberSeen}, by {@link PublicNumberRule}. A message of its own: "account moved" goes to the phones of before the change
 * only, and no app lists it.
 */
@Component
class SignInNumberOnPage implements SignInNumberSeen {

    static final String TYPE = "SALON_NUMBER_CHANGED";

    private final ShopMemberships memberships;
    private final PublicNumberRule rule;
    private final Notifications notifications;
    private final Clock clock;

    SignInNumberOnPage(ShopMemberships memberships, PublicNumberRule rule, Notifications notifications, Clock clock) {
        this.memberships = memberships;
        this.rule = rule;
        this.notifications = notifications;
        this.clock = clock;
    }

    @Override
    public boolean byCustomers(UUID userId) {
        return memberships.find(userId).filter(m -> "OWNER".equals(m.role()) && "SALON".equals(m.shopType()))
                .filter(m -> rule.isSignInNumber(m.shopId())).isPresent();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean changed(UUID userId) {
        if (!byCustomers(userId)) {
            return false;
        }
        notifications.queue(new Notice(userId, TYPE, null, clock.instant(), "Customers see your new number", "The number on your salon's page "
                + "is the one you sign in with, so it changed too. To show another one: Salon → Number to call.", "/setup/number", Map.of())
                .in(TYPE, Map.of()));
        return true;
    }
}
