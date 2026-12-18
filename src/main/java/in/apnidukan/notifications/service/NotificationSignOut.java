package in.apnidukan.notifications.service;

import in.apnidukan.common.context.SignOutEverywhereListener;
import in.apnidukan.notifications.repo.PushSubscriptionStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Signed out everywhere: no browser or app gets this person's notifications any more. Each device registers again
 * when the person signs in on it (the app sends its subscription after every sign-in). Nikhil's F1: they are kept 30
 * days for the account-moved message only (PushSubscriptionStore.retireAll).
 */
@Component
class NotificationSignOut implements SignOutEverywhereListener {

    private final PushSubscriptionStore devices;
    private final java.time.Clock clock;

    NotificationSignOut(PushSubscriptionStore devices, java.time.Clock clock) {
        this.devices = devices;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void signedOutEverywhere(UUID userId) {
        devices.retireAll(userId, clock.instant());
    }
}
