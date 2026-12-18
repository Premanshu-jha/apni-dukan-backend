package in.apnidukan.notifications.service;

import in.apnidukan.common.notify.AccountMovedAlerts;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.notifications.domain.Channel;
import in.apnidukan.notifications.domain.NotificationJob;
import in.apnidukan.notifications.domain.PushSubscription;
import in.apnidukan.notifications.repo.PushSubscriptionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link AccountMovedAlerts}: the account-moved message in the app. Two parts:
 * <ul>
 *   <li>a queued message (the bell's row, kept like any other, and a push to the account's devices when it is sent:
 *       by then usually none, or the new phone once it has signed in);</li>
 *   <li>a push straight to the devices registered before the move (read in the move's transaction, before sign-out
 *       everywhere forgets them), sent after the move is saved: the old phone, and any other device the account had.
 *       Up to 3 tries a device, 2 seconds apart; a device that unsubscribed is skipped.</li>
 * </ul>
 */
@Service
class AccountMovedNotices implements AccountMovedAlerts {

    private static final Logger log = LoggerFactory.getLogger(AccountMovedNotices.class);
    static final String TITLE = "Your account moved to a new number";
    static final String SUPPORT_PHONE = "+91 63016 47629";
    static final int TRIES = 3;
    static final long RETRY_MS = 2_000;

    private final Notifications notifications;
    private final PushSubscriptionStore devices;
    private final PushSender webPush;
    private final AppPushSender appPush;
    private final Clock clock;

    AccountMovedNotices(Notifications notifications, PushSubscriptionStore devices, PushSender webPush,
                        AppPushSender appPush, Clock clock) {
        this.notifications = notifications;
        this.devices = devices;
        this.webPush = webPush;
        this.appPush = appPush;
        this.clock = clock;
    }

    static String body(String last4) {
        return "Your Clozest account was moved to a new phone number ending " + last4 + ". If this wasn't you, "
                + "contact us at once: " + SUPPORT_PHONE + ".";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Runnable moved(UUID userId, String last4) {
        String body = body(last4);
        notifications.queue(new Notifications.Notice(userId, TYPE, null, clock.instant(), TITLE, body, null, Map.of())
                .in(TYPE, Map.of("last4", last4)));
        List<PushSubscription> before = devices.forUsers(List.of(userId)).getOrDefault(userId, List.of());
        NotificationJob message = new NotificationJob(UUID.randomUUID(), userId, Channel.PUSH, TYPE, TITLE, body, null,
                Map.of(), 1);
        String payload = NotificationSendJob.payload(message);
        return () -> before.forEach(device -> push(device, message, payload));
    }

    private void push(PushSubscription device, NotificationJob message, String payload) {
        for (int i = 1; i <= TRIES; i++) {
            PushSender.Result r;
            try {
                r = device.app() ? appPush.send(device, message) : webPush.send(device, payload);
            } catch (RuntimeException e) {
                r = PushSender.Result.FAILED;
            }
            if (r != PushSender.Result.FAILED) {
                return;   // SENT, or GONE (unsubscribed: nothing to reach)
            }
            if (i < TRIES) {
                try {
                    Thread.sleep(RETRY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        log.warn("Couldn't push the account-moved message to one of account {}'s devices from before the move",
                message.userId());
    }
}
