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
    /** At most this many of the devices registered since the acting sign-in began (F1b). */
    static final int MAX_TARGETS = 20;
    /** At most this many of those registered before it (L3), the first registered first. */
    static final int MAX_BEFORE = 50;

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
        notifications.queueTo(new Notifications.Notice(userId, TYPE, null, now, TITLE, body(last4), null, Map.of())
                .in(TYPE, Map.of("last4", last4)), targets(userId, signedInAt, now));
    }

    static final String EMAIL_TITLE = "Email added to your account";

    static String emailBody(String masked) {
        return masked + " was added to your Clozest account. If this wasn't you, contact us at once: " + SUPPORT_PHONE
                + ".";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void emailAdded(UUID userId, String masked, Instant signedInAt) {
        Instant now = clock.instant();
        notifications.queueTo(new Notifications.Notice(userId, EMAIL_ADDED, null, now, EMAIL_TITLE, emailBody(masked),
                null, Map.of()).in(EMAIL_ADDED, Map.of("email", masked)), targets(userId, signedInAt, now));
    }

    /**
     * The devices a security message goes to (F1, F1b, L3): of the account's devices (those pushed off or signed out
     * and still kept too), the first {@link #MAX_BEFORE} by first registration among those registered before the
     * acting sign-in began (the owner's), and the first {@link #MAX_TARGETS} registered after it.
     */
    private List<UUID> targets(UUID userId, Instant signedInAt, Instant now) {
        return devices.beforeMove(userId, now.minus(MessageCleanupJob.RETIRED_KEEP),
                now.minus(MessageCleanupJob.TRIMMED_KEEP), signedInAt == null ? now : signedInAt, MAX_BEFORE,
                MAX_TARGETS).stream().map(c -> c.device().id()).toList();
    }
}
