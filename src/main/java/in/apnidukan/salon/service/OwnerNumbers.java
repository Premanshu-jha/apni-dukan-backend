package in.apnidukan.salon.service;

import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Owners' own numbers, for those who chose to show them: of {@value #A_DAY} salons a person a day, on salon pages and opened
 * ads together. A made-up place lists every salon there, so a script could collect them otherwise.
 */
@Component
class OwnerNumbers {

    static final int A_DAY = 100;
    static final String KEY = "owner-numbers:";
    private static final Logger log = LoggerFactory.getLogger(OwnerNumbers.class);

    private final RateLimiter limits;

    OwnerNumbers(RateLimiter limits) {
        this.limits = limits;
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
