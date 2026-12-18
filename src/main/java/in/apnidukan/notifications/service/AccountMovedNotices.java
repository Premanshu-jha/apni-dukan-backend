package in.apnidukan.notifications.service;

import in.apnidukan.common.notify.AccountMovedAlerts;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.notifications.repo.PushSubscriptionStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link AccountMovedAlerts}: the account-moved message in the app. One notification_jobs row, written in the move's
 * transaction (Nikhil's F2), for exactly the devices from before the move (F1: those pushed off or signed out since
 * too; every one registered before the moving sign-in, at most {@link #MAX_TARGETS} registered after it); the
 * send job sends it with its usual retries, and the push services keep it 28 days for a device that is off. The same
 * row is the account's bell message.
 */
@Service
class AccountMovedNotices implements AccountMovedAlerts {

    static final String TITLE = "Your account moved to a new number";
    static final String SUPPORT_PHONE = "+91 63016 47629";
    /** At most this many of the devices registered since the moving sign-in began (F1b); all of those before. */
    static final int MAX_TARGETS = 20;

    private final NotificationService notifications;
    private final PushSubscriptionStore devices;
    private final Clock clock;

    AccountMovedNotices(NotificationService notifications, PushSubscriptionStore devices, Clock clock) {
        this.notifications = notifications;
        this.devices = devices;
        this.clock = clock;
    }

    static String body(String last4) {
        return "Your Clozest account was moved to a new phone number ending " + last4 + ". If this wasn't you, "
                + "contact us at once: " + SUPPORT_PHONE + ".";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void moved(UUID userId, String last4, Instant signedInAt) {
        Instant now = clock.instant();
        Instant from = signedInAt == null ? now : signedInAt;
        List<UUID> before = new java.util.ArrayList<>();
        int since = 0;
        for (PushSubscriptionStore.Candidate c : devices.beforeMove(userId, now.minus(MessageCleanupJob.RETIRED_KEEP),
                now.minus(MessageCleanupJob.TRIMMED_KEEP))) {
            // Nikhil's F1b: every device registered before the moving sign-in (the owner's), however many came after
            if (c.firstRegistered().isBefore(from)) {
                before.add(c.device().id());
            } else if (since++ < MAX_TARGETS) {
                before.add(c.device().id());
            }
        }
        notifications.queueTo(new Notifications.Notice(userId, TYPE, null, now, TITLE, body(last4), null, Map.of())
                .in(TYPE, Map.of("last4", last4)), before);
    }
}
