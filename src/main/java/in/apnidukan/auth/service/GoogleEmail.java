package in.apnidukan.auth.service;

import in.apnidukan.auth.domain.User;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * "Continue with Google" for the email step: a person signed in with their phone proves an email with Google instead of
 * a code we send. It never signs anyone in and makes no account. The app first asks for a one-time value (a nonce)
 * kept for this person only, gives it to Google, and sends back the token Google signed with it, so a token taken from
 * somewhere else, or used before, proves nothing here. Off (503 GOOGLE_SIGN_IN_OFF) until GOOGLE_SIGN_IN_CLIENT_IDS is
 * set.
 */
@Service
public class GoogleEmail {

    static final Duration NONCE_VALID = Duration.ofMinutes(10);
    /** Starts and tries of one person in an hour, together. */
    static final int PER_HOUR = 20;
    private static final String KEY = "google-email-nonce:";

    private final GoogleIdTokens tokens;
    private final AuthService auth;
    private final StringRedisTemplate redis;
    private final RateLimiter limits;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public GoogleEmail(GoogleIdTokens tokens, AuthService auth, StringRedisTemplate redis, RateLimiter limits,
                       Clock clock) {
        this.tokens = tokens;
        this.auth = auth;
        this.redis = redis;
        this.limits = limits;
        this.clock = clock;
    }

    /** The one-time value to give Google, and until when it works. Asking again replaces the one before. */
    public record Start(String nonce, Instant expiresAt) {
    }

    public Start start(UUID userId) {
        requireOn();
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = clock.instant();
        try {
            requireTriesLeft(userId);
            redis.opsForValue().set(KEY + userId, nonce, NONCE_VALID);
        } catch (DataAccessException redisDown) {
            throw busy();
        }
        return new Start(nonce, now.plus(NONCE_VALID));
    }

    /**
     * The token Google gave for that value: its email becomes this person's verified one, by the same steps as an
     * emailed code (AuthService.verifyEmailByGoogle). One answer, 400 GOOGLE_TOKEN_INVALID, whatever is wrong with the
     * token or the value; 400 GOOGLE_EMAIL_NOT_PROVEN for an address Google isn't the authority for.
     */
    public User verify(UUID userId, UUID sessionId, String idToken, String phoneCode, String ip) {
        requireOn();
        try {
            requireTriesLeft(userId);
            GoogleIdTokens.Proven proven = tokens.read(idToken).orElseThrow(GoogleEmail::invalid);
            // Looked at first, used up last: a missing phone code (403) leaves it for the next try
            if (!same(redis.opsForValue().get(KEY + userId), proven.nonce())) {
                throw invalid();
            }
            if (!proven.ours()) {
                throw ApiException.badRequest("GOOGLE_EMAIL_NOT_PROVEN",
                        "Google can't vouch for this email. Type it in, and we'll send it a code.");
            }
            return auth.verifyEmailByGoogle(userId, sessionId, proven.email(), phoneCode, ip, () -> {
                // Read and deleted in one step: of two sends at the same moment only one finds it
                if (!same(redis.opsForValue().getAndDelete(KEY + userId), proven.nonce())) {
                    throw invalid();
                }
            });
        } catch (GoogleIdTokens.Unavailable | org.springframework.data.redis.RedisConnectionFailureException
                 | org.springframework.data.redis.RedisSystemException | org.springframework.dao.QueryTimeoutException e) {
            throw busy();
        }
    }

    private void requireOn() {
        if (!tokens.configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GOOGLE_SIGN_IN_OFF",
                    "Continue with Google isn't available. Type your email instead.");
        }
    }

    private void requireTriesLeft(UUID userId) {
        String key = "google-email:" + userId;
        if (!limits.tryHit(key, PER_HOUR, Duration.ofHours(1))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many tries. Try again later.").retryAfter(limits.secondsLeft(key));
        }
    }

    private static boolean same(String kept, String sent) {
        return kept != null && MessageDigest.isEqual(kept.getBytes(StandardCharsets.UTF_8),
                sent.getBytes(StandardCharsets.UTF_8));
    }

    private static ApiException invalid() {
        return ApiException.badRequest("GOOGLE_TOKEN_INVALID",
                "That didn't work. Tap Continue with Google again, or type your email.");
    }

    private static ApiException busy() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                "We're having a short problem. Try again in a few seconds.").retryAfter(3);
    }
}
