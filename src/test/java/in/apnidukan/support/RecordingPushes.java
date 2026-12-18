package in.apnidukan.support;

import in.apnidukan.notifications.domain.NotificationJob;
import in.apnidukan.notifications.domain.PushSubscription;
import in.apnidukan.notifications.service.AppPushSender;
import in.apnidukan.notifications.service.PushSender;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Replaces Web Push and the apps' push in tests: keeps "endpoint|body" for each message pushed (the browsers' JSON
 * payload, or the app message's body). The apps' sender still says it isn't configured (no app may register), as
 * on a server without Firebase.
 */
@TestConfiguration
public class RecordingPushes {

    public static final List<String> PUSHED = new CopyOnWriteArrayList<>();

    @Bean
    @Primary
    PushSender recordingWebPush() {
        return (device, payload) -> {
            PUSHED.add(device.endpoint() + "|" + payload);
            return PushSender.Result.SENT;
        };
    }

    @Bean
    @Primary
    AppPushSender recordingAppPush() {
        return new AppPushSender() {
            @Override
            public boolean configured() {
                return false;
            }

            @Override
            public PushSender.Result send(PushSubscription device, NotificationJob message) {
                PUSHED.add(device.endpoint() + "|" + message.type() + " " + message.body());
                return PushSender.Result.SENT;
            }
        };
    }

    /** Two devices of this person, registered now: a browser ("web-<tag>") and an installed app ("app-<tag>"). */
    public static void devices(org.springframework.jdbc.core.JdbcTemplate jdbc, UUID userId, String tag) {
        jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) "
                + "VALUES (?, ?, ?, 'p', 'a', 'WEB', now())", UUID.randomUUID(), userId, "web-" + tag);
        jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) "
                + "VALUES (?, ?, ?, NULL, NULL, 'APP', now())", UUID.randomUUID(), userId, "app-" + tag);
    }

    /** Waits up to 5 seconds (the push goes out in the background) for a push to this endpoint containing text. */
    public static boolean pushedTo(String endpoint, String text) {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            if (PUSHED.stream().anyMatch(p -> p.startsWith(endpoint + "|") && p.contains(text))) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }
}
