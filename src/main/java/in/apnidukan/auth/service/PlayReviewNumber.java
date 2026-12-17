package in.apnidukan.auth.service;

import in.apnidukan.auth.domain.User;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

/**
 * The Play review number (the Play launch plan's G1): Google's reviewer signs in to the apps with one phone number and
 * a fixed code that we write in Play Console's "App access" instructions, for as long as the review takes (up to 7
 * days or more), where OTP test mode lasts 8 hours at most.
 * <ul>
 *   <li><b>Off unless both are set on Railway:</b> {@code PLAY_REVIEW_PHONE} (the number) and {@code PLAY_REVIEW_CODE}
 *       (6 digits, a secret pasted by the founder). Unset, that number is like any other (an SMS code). One set
 *       without the other, a code that isn't 6 digits, or an easy one (one digit repeated, 123456, 654321): the server
 *       refuses to start. So does a number that a real (not test) account already has (N6): its owner would get the
 *       fixed code's way in, or lose their account to the reviewer. Removing them signs the reviewer out at the next refresh (within 15 minutes).</li>
 *   <li><b>No SMS</b> is ever sent to it; the fixed code works for sign-in and the salon's edit code only (never
 *       account recovery, deletion, an email or the admin website).</li>
 *   <li><b>Only a test account:</b> the account is made as a test account (users.test_account: kept out of the
 *       analytics, may end its own trial). The code is refused for an account that is a real one, an admin, or a
 *       member of any salon whose owner is not a test account (so it never opens a real salon), at sign-in and at
 *       every refresh.</li>
 *   <li><b>Rate-limited:</b> {@link #TRIES_PER_HOUR} tries an hour for the number, right or wrong (429 with
 *       Retry-After), on top of the usual per-network limits; Redis not answering: 503 SERVICE_BUSY, never let
 *       through. Reaching the limit emails the super admins once (someone may be guessing the code).</li>
 *   <li><b>Every sign-in</b> is in the security log and the team's change log (admin_events PLAY_REVIEW_SIGN_IN) and
 *       emailed to the super admins (SecurityAlerts).</li>
 * </ul>
 */
@Component
final class PlayReviewNumber implements org.springframework.beans.factory.SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(PlayReviewNumber.class);

    /** Codes tried for the number an hour, right or wrong. */
    static final int TRIES_PER_HOUR = 10;
    static final String TRIES_KEY = "play-review-tries";
    private static final Set<String> EASY = Set.of("123456", "654321", "012345", "543210");

    private final String phone;
    private final byte[] code;
    private final RateLimiter limits;
    private final JdbcTemplate jdbc;
    private final AdminEvents events;
    private final TeamAlerts alerts;

    PlayReviewNumber(@Value("${app.auth.play-review.phone:}") String phoneSetting,
                     @Value("${app.auth.play-review.code:}") String codeSetting,
                     RateLimiter limits, JdbcTemplate jdbc, AdminEvents events, TeamAlerts alerts) {
        String p = phoneSetting == null ? "" : phoneSetting.strip();
        String c = codeSetting == null ? "" : codeSetting.strip();
        if (p.isEmpty() != c.isEmpty()) {
            throw new IllegalStateException("PLAY_REVIEW_PHONE and PLAY_REVIEW_CODE are set together, or neither");
        }
        if (!c.isEmpty() && (!c.matches("\\d{6}") || c.chars().distinct().count() == 1 || EASY.contains(c))) {
            throw new IllegalStateException("PLAY_REVIEW_CODE must be 6 digits and not an easy one (like 111111 or "
                    + "123456)");
        }
        String normalized = null;
        if (!p.isEmpty()) {
            try {
                normalized = PhoneNumbers.normalize(p);
            } catch (ApiException e) {
                throw new IllegalStateException("PLAY_REVIEW_PHONE must be a 10-digit Indian mobile number", e);
            }
        }
        this.phone = normalized;
        this.code = c.getBytes(StandardCharsets.US_ASCII);
        this.limits = limits;
        this.jdbc = jdbc;
        this.events = events;
        this.alerts = alerts;
    }

    /**
     * N6, once the database is migrated (every bean made): the review number must not be a real person's. A live
     * account with it that isn't a test account stops the server, with what to do.
     */
    @Override
    public void afterSingletonsInstantiated() {
        if (phone == null) {
            return;
        }
        Boolean real = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE phone = ? AND NOT test_account "
                + "AND deleted_at IS NULL)", Boolean.class, phone);
        if (Boolean.TRUE.equals(real)) {
            throw new IllegalStateException("PLAY_REVIEW_PHONE is the phone number of a real Clozest account (not a "
                    + "test account). Choose a number no one uses (a spare SIM of ours) and set it on Railway, or take "
                    + "PLAY_REVIEW_PHONE and PLAY_REVIEW_CODE off; the server won't start until then.");
        }
    }

    /** Whether the review number is on (both settings set). */
    boolean on() {
        return phone != null;
    }

    /** Whether the review number is on and this (normalised) phone is it. */
    boolean isReviewPhone(String normalizedPhone) {
        return phone != null && phone.equals(normalizedPhone);
    }

    /** The review number's own account, still safe to keep signed in: a test account, not an admin, no real salon. */
    boolean keepsSignedIn(User user) {
        return isReviewPhone(user.getPhone()) && user.isTestAccount() && !user.isAdmin() && !user.isDeleted()
                && onlyTestSalons(user.getId());
    }

    /**
     * The fixed code typed for the review number: counted (429 past {@link #TRIES_PER_HOUR} an hour; 503 while Redis
     * doesn't answer), then compared in constant time (400 WRONG_CODE).
     */
    void check(String typed) {
        long tries;
        try {
            tries = limits.hit(TRIES_KEY, Duration.ofHours(1));
        } catch (DataAccessException redisDown) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(5);
        }
        if (tries > TRIES_PER_HOUR) {
            if (tries == TRIES_PER_HOUR + 1L) {
                log.warn("Play review number: over {} code tries in an hour", TRIES_PER_HOUR);
                alerts.playReviewGuessing(TRIES_PER_HOUR);
            }
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many tries. Please wait and try again.").retryAfter(limits.secondsLeft(TRIES_KEY));
        }
        byte[] given = (typed == null ? "" : typed.strip()).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(code, given)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WRONG_CODE", "That code is not correct");
        }
    }

    /** Signed in with the fixed code (in the sign-in's transaction): the change log, and the super admins emailed. */
    void signedIn(UUID userId, String device) {
        events.record(userId, "PLAY_REVIEW_SIGN_IN", phone, device == null ? null
                : "device: " + in.apnidukan.common.notify.SecurityAlerts.deviceName(device));   // N7
        alerts.playReviewSignedIn(device);
    }

    /** Every salon this account is a member of has a test account as its owner (or it is in none). */
    boolean onlyTestSalons(UUID userId) {
        Boolean safe = jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM shop_members m "
                + "JOIN shop_members o ON o.shop_id = m.shop_id AND o.role = 'OWNER' "
                + "JOIN users ou ON ou.id = o.user_id "
                + "WHERE m.user_id = ? AND NOT ou.test_account)", Boolean.class, userId);
        return Boolean.TRUE.equals(safe);
    }
}
