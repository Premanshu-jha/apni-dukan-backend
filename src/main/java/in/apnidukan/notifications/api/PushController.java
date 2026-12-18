package in.apnidukan.notifications.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.notifications.service.AppDevices;
import in.apnidukan.notifications.service.NotificationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Notifications on this device: a browser (Web Push) or the Android app (Firebase Cloud Messaging). */
@RestController
public class PushController {

    private final NotificationService notifications;
    private final AppDevices apps;
    private final CurrentUserProvider currentUser;
    /** Nikhil's F1: at most 5 new devices an hour per account (429 TOO_MANY_REQUESTS). */
    private final in.apnidukan.notifications.service.NewDeviceLimit newDevices;
    /** Nikhil's F1c: devices registered before this sign-in are never pushed off for this sign-in's devices. */
    private final in.apnidukan.common.security.SignInStarts signIns;

    public PushController(NotificationService notifications, AppDevices apps, CurrentUserProvider currentUser,
                          in.apnidukan.notifications.service.NewDeviceLimit newDevices,
                          in.apnidukan.common.security.SignInStarts signIns) {
        this.newDevices = newDevices;
        this.signIns = signIns;
        this.notifications = notifications;
        this.apps = apps;
        this.currentUser = currentUser;
    }

    /**
     * The key to pass to the browser's pushManager.subscribe (applicationServerKey), empty if Web Push isn't set up;
     * and whether the Android app can turn notifications on (appPush: Firebase is set up).
     */
    @GetMapping("/api/v1/push/public-key")
    public PublicKey publicKey() {
        return new PublicKey(notifications.publicKey(), apps.available());
    }

    /**
     * Save this Android app after the person allowed notifications: its FCM registration token. 204. 409
     * APP_PUSH_OFF while Firebase isn't set up on the server. 429 TOO_MANY_REQUESTS past 5 new devices an hour (this
     * and push-subscriptions together; one already saved doesn't count).
     */
    @PostMapping("/api/v1/me/push-devices")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void registerApp(@Valid @RequestBody AppDevice body) {
        java.util.UUID userId = currentUser.get().userId();
        java.time.Instant signedInAt = signedInAt();
        newDevices.register(userId, body.token(), () -> apps.register(userId, body.token(), signedInAt));
    }

    /** Stop notifications to this app (sign-out). 204, also if it wasn't saved. */
    @DeleteMapping("/api/v1/me/push-devices")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unregisterApp(@Valid @RequestBody AppDevice body) {
        apps.unregister(currentUser.get().userId(), body.token());
    }

    /**
     * Save this device after the person allowed notifications: the browser's PushSubscription as JSON. 204. 429
     * TOO_MANY_REQUESTS past 5 new devices an hour (as push-devices).
     */
    @PostMapping("/api/v1/me/push-subscriptions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void subscribe(@Valid @RequestBody Subscription body) {
        java.util.UUID userId = currentUser.get().userId();
        java.time.Instant signedInAt = signedInAt();
        newDevices.register(userId, body.endpoint(), () -> notifications.subscribe(userId, body.endpoint(),
                body.keys().p256dh(), body.keys().auth(), signedInAt));
    }

    /** When this request's sign-in began; null when it can't be found (then no device is held back). */
    private java.time.Instant signedInAt() {
        var who = currentUser.get();
        return signIns.started(who.userId(), who.sessionId()).orElse(null);
    }

    /** Stop notifications on this device (e.g. on sign-out). 204, also if it wasn't saved. */
    @DeleteMapping("/api/v1/me/push-subscriptions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unsubscribe(@Valid @RequestBody Unsubscribe body) {
        notifications.unsubscribe(currentUser.get().userId(), body.endpoint());
    }

    /**
     * @param publicKey empty while Web Push isn't set up
     * @param appPush   whether the Android app can turn notifications on
     */
    public record PublicKey(String publicKey, boolean appPush) {
    }

    /** The Android app's FCM registration token. */
    public record AppDevice(@NotBlank @Size(max = 1000) String token) {
    }

    /**
     * The browser's PushSubscription.toJSON(). expirationTime, if the browser sends it, is ignored.
     */
    public record Subscription(@NotBlank @Size(max = 1000) String endpoint, Long expirationTime,
                               @NotNull @Valid Keys keys) {
    }

    public record Keys(@NotBlank @Size(max = 100) String p256dh, @NotBlank @Size(max = 50) String auth) {
    }

    public record Unsubscribe(@NotBlank @Size(max = 1000) String endpoint) {
    }
}
