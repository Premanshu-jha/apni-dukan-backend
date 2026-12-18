package in.apnidukan.notifications.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.notifications.repo.PushSubscriptionStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Nikhil's F1: at most {@link #PER_HOUR} new devices an hour per account (POST /me/push-devices and
 * /me/push-subscriptions together), so nobody can register device after device to push an owner's phone off the
 * account's ten in moments. A device the account has already (the app sends its token after every sign-in) is no new
 * one. A request refused further on (a bad key, APP_PUSH_OFF) gives its count back. 429 TOO_MANY_REQUESTS with
 * Retry-After.
 */
@Component
public class NewDeviceLimit {

    public static final int PER_HOUR = 5;

    private final RateLimiter limits;
    private final PushSubscriptionStore devices;

    public NewDeviceLimit(RateLimiter limits, PushSubscriptionStore devices) {
        this.limits = limits;
        this.devices = devices;
    }

    static String key(UUID userId) {
        return "push-devices:" + userId;
    }

    /** Runs {@code save} (registering this endpoint or app token) within the account's limit. */
    public void register(UUID userId, String endpoint, Runnable save) {
        if (devices.isActive(userId, endpoint)) {
            save.run();
            return;
        }
        String key = key(userId);
        if (!limits.tryHit(key, PER_HOUR, Duration.ofHours(1))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many new devices for this account in an hour. Try again later.")
                    .retryAfter(limits.secondsLeft(key));
        }
        try {
            save.run();
        } catch (RuntimeException e) {
            limits.giveBack(key);
            throw e;
        }
    }
}
