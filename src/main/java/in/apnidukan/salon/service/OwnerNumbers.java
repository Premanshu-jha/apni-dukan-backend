package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Nobody collects owners' numbers: one person opens the pages of at most {@code app.salon.pages-per-day} salons a day, and each has the
 * number its owner chose.
 * <p>Owners' own numbers, for those who only switched "Show my number" on: of {@value #A_DAY} salons a person a day, on salon pages. A made-up place lists every salon there, so a script could collect them otherwise.
 */
@Component
class OwnerNumbers {

    static final int A_DAY = 100;
    static final String KEY = "owner-numbers:";
    static final String PAGES = "salon-pages:";
    private static final Logger log = LoggerFactory.getLogger(OwnerNumbers.class);

    private final RateLimiter limits;

    private final int pagesPerDay;

    OwnerNumbers(RateLimiter limits, @Value("${app.salon.pages-per-day:200}") int pagesPerDay) {
        this.limits = limits;
        this.pagesPerDay = pagesPerDay;
    }

    /**
     * Before a salon's page is shown: 429 TOO_MANY_REQUESTS with Retry-After when it would be one salon too many today. The same salon again
     * is free. No answer from Redis: shown, since without the page nobody books; the reads a minute still count where they can.
     */
    void requirePageLeft(UUID userId, UUID shopId) {
        String key = PAGES + userId;
        try {
            if (!limits.tryAddDistinct(key, shopId.toString(), pagesPerDay, Duration.ofDays(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "You've looked at a lot of salons today. Try again tomorrow.").retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the salon pages ({}); letting it through", redisDown.getClass().getSimpleName());
        }
    }

    /** The same salon again is free. No answer from Redis: no number, as for a script that waits for that. */
    boolean allowed(UUID userId, UUID shopId) {
        try {
            return limits.tryAddDistinct(KEY + userId, shopId.toString(), A_DAY, Duration.ofDays(1));
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the owners' numbers ({}); shown without", redisDown.getClass().getSimpleName());
            return false;
        }
    }
}
