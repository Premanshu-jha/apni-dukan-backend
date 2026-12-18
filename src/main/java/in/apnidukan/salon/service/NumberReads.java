package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.JwtProperties;
import in.apnidukan.common.security.RateLimiter;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The counter's number lookups (Nikhil's F4, and Sneha's F1 of the app-side QA): at most {@value #PER_HOUR} DISTINCT
 * numbers an hour per person, over {@code POST /salon/walk-ins/number}, {@code POST /salon/loyalty/number} and
 * {@code POST /salon/walk-ins/prices} together. Looking at the same number again (its state, its loyalty, the
 * prices' minute refresh) is free, so a busy counter is never stopped by its own re-reads, while a script trying many
 * numbers is. The numbers are kept only as keyed hashes (HMAC with a key from the server's secret), for an hour, in
 * Redis; never the number. Redis not answering: 503 SERVICE_BUSY with Retry-After, never let through.
 */
@Component
public class NumberReads {

    static final int PER_HOUR = 120;
    static final Duration WINDOW = Duration.ofHours(1);
    /**
     * The per-person set of numbers looked up this hour (RateLimiter's "rl:" prefix). Not the old counter's
     * "number-reads:" key: a copy still on the old version during a rolling deploy keeps its own counter, and neither
     * meets a key of the other's type.
     */
    static final String KEY = "number-set:";

    private final RateLimiter limits;
    private final byte[] hashKey;

    public NumberReads(RateLimiter limits, JwtProperties jwt) {
        this.limits = limits;
        this.hashKey = ("number-reads:" + jwt.secret()).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Counts this number (as typed: +91, 0 and spaces taken off; 400 INVALID_PHONE before anything is counted) for this
     * person: 429 TOO_MANY_REQUESTS with Retry-After when it would be the 121st distinct number this hour.
     */
    public void require(UUID person, String typed) {
        String phone = SalonDayService.walkInPhone(typed);
        String key = KEY + person;
        boolean allowed;
        try {
            allowed = limits.tryAddDistinct(key, hash(phone), PER_HOUR, WINDOW);
        } catch (DataAccessException redisDown) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(5);
        }
        if (!allowed) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many numbers looked up in the last hour. Please try again a little later.")
                    .retryAfter(limits.secondsLeft(key));
        }
    }

    /** The number as kept in the set: a keyed hash, so the set can't be turned back into numbers without the key. */
    String hash(String phone) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hashKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(phone.getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
