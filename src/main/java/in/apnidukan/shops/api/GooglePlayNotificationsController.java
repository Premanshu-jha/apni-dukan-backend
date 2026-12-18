package in.apnidukan.shops.api;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.shops.service.GooglePushTokens;
import in.apnidukan.shops.service.PlaySubscriptions;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Google Play's Real-time developer notifications for the Play Store app's subscriptions, pushed by Google Cloud
 * Pub/Sub. Open to the internet without a sign-in. Imran's F3: the push subscription authenticates with OIDC
 * ({@code Authorization: Bearer <Google's ID token>}, checked by GooglePushTokens once GOOGLE_PLAY_PUSH_AUDIENCE and
 * GOOGLE_PLAY_PUSH_SERVICE_ACCOUNT are set: 403 BAD_PUSH_TOKEN). For the switch-over, a push without one may still
 * carry ?secret=GOOGLE_PLAY_NOTIFICATION_SECRET (403 BAD_SECRET); once that secret is unset, OIDC only. Answers 200
 * {"result": UPDATED | UNKNOWN | TEST | IGNORED}; Google is asked again about the purchase, so a forged or replayed
 * notification can only make us read Google's own truth again.
 */
@RestController
@RequestMapping("/api/v1/payments/google-play")
public class GooglePlayNotificationsController {

    private final PlaySubscriptions play;
    private final GooglePushTokens tokens;

    public GooglePlayNotificationsController(PlaySubscriptions play, GooglePushTokens tokens) {
        this.play = play;
        this.tokens = tokens;
    }

    @PostMapping(value = "/notifications", consumes = "application/json")
    public Map<String, String> receive(@RequestParam(value = "secret", required = false) String secret,
                                       @RequestHeader(value = "Authorization", required = false) String authorization,
                                       @RequestBody byte[] body) {
        if (tokens.configured() && authorization != null && authorization.startsWith("Bearer ")) {
            if (!tokens.valid(authorization)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "BAD_PUSH_TOKEN", "Not from Google Play.");
            }
            return Map.of("result", play.fromGoogle(body));
        }
        return Map.of("result", play.notification(secret, body));   // the ?secret= (403 BAD_SECRET once it's unset)
    }
}
