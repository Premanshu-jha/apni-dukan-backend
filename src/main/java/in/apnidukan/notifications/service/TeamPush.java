package in.apnidukan.notifications.service;

import in.apnidukan.common.context.CurrentUser;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.TeamAlarm;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.notifications.repo.TeamDeviceStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Notifications on the admin website: a browser turns them on for the sign-in it is in, and off again. What they are
 * told is worked out by {@link TeamWorkJob}; a security alert comes straight here.
 */
@Service
public class TeamPush implements TeamAlarm {

    /** Every type that goes to the admin website's browsers, and only there, starts with this. */
    static final String TYPE = "TEAM_";
    static final int PER_HOUR = 10;

    private final TeamDeviceStore devices;
    private final NotificationService notifications;
    private final UserDirectory users;
    private final RateLimiter limits;
    private final Clock clock;

    public TeamPush(TeamDeviceStore devices, NotificationService notifications, UserDirectory users,
                    RateLimiter limits, Clock clock) {
        this.devices = devices;
        this.notifications = notifications;
        this.users = users;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * Saves this browser for this person, for as long as this sign-in lasts. 404 for anyone not on the team; 401
     * SIGN_IN_AGAIN for a token from before sign-ins were named; 429 TOO_MANY_REQUESTS past {@value #PER_HOUR} an
     * hour; 400 VALIDATION_FAILED (the same checks as the apps' browsers).
     */
    @Transactional
    public void subscribe(CurrentUser who, String endpoint, String p256dh, String auth) {
        requireTeam(who.userId());
        if (who.sessionId() == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SIGN_IN_AGAIN", "Sign in again.");
        }
        String key = "team-push:" + who.userId();
        if (!limits.tryHit(key, PER_HOUR, Duration.ofHours(1))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many tries. Try again later.").retryAfter(limits.secondsLeft(key));
        }
        NotificationService.requireBrowser(endpoint, p256dh, auth);
        devices.save(who.userId(), who.sessionId(), endpoint, p256dh, auth, clock.instant());
        devices.trim(who.userId(), NotificationService.MAX_DEVICES);
    }

    @Transactional
    public void unsubscribe(UUID userId, String endpoint) {
        devices.delete(userId, endpoint);
    }

    /** The key the browser needs; empty while Web Push isn't set up. 404 for anyone not on the team. */
    public String publicKey(UUID userId) {
        requireTeam(userId);
        return notifications.publicKey();
    }

    @Override
    @Transactional
    public void superAdmins(String type, String title, String body, String url) {
        Instant now = clock.instant();
        List<Notice> notices = devices.people(now).entrySet().stream().filter(Map.Entry::getValue)
                .map(e -> new Notice(e.getKey(), type, null, now, title, body, url, Map.of())).toList();
        if (!notices.isEmpty()) {
            notifications.queueAll(notices);
        }
    }

    private void requireTeam(UUID userId) {
        if (users.teamRole(userId) == TeamRole.NONE) {
            throw ApiException.notFound("Page");
        }
    }
}
