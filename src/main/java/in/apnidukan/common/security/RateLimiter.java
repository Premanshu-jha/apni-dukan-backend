package in.apnidukan.common.security;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Simple counters in Redis: "at most N per window". The window starts with the first hit.
 * Adding 1 and starting the timer happen in one Redis script, so a counter can never be left without a timer
 * (which would block that phone or IP forever), and parallel requests are counted correctly.
 */
@Component
public class RateLimiter {

    /** INCR, and on the first hit start the expiry timer: both in one atomic step. */
    /** One less, only if the counter is there and above 0. */
    private static final DefaultRedisScript<Long> GIVE_BACK = new DefaultRedisScript<>(
            "if (tonumber(redis.call('GET', KEYS[1])) or 0) > 0 then return redis.call('DECR', KEYS[1]) end return 0",
            Long.class);

    private static final DefaultRedisScript<Long> INCREMENT_WITH_EXPIRY = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            return n
            """, Long.class);

    /**
     * A set of distinct members per window: a member already in it is free; a new one is added only while the set has
     * fewer than ARGV[2]; the window (ARGV[3] ms) starts with the first member. 1 allowed, 0 refused. One atomic step,
     * so two servers adding at once never pass the limit together.
     */
    private static final DefaultRedisScript<Long> ADD_DISTINCT = new DefaultRedisScript<>("""
            if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then return 1 end
            if redis.call('SCARD', KEYS[1]) >= tonumber(ARGV[2]) then return 0 end
            redis.call('SADD', KEYS[1], ARGV[1])
            if redis.call('PTTL', KEYS[1]) < 0 then redis.call('PEXPIRE', KEYS[1], ARGV[3]) end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    public RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Counts one hit; returns false if this hit goes over the limit. */
    public boolean tryHit(String key, int max, Duration window) {
        return hit(key, window) <= max;
    }

    /**
     * Counts {@code member} once per window under this key: true when it is already counted, or is a new one within
     * {@code max} distinct members; false when it would be the {@code max + 1}th. The caller passes a hash, never a
     * raw phone number or address. Redis not answering: the DataAccessException goes to the caller.
     */
    public boolean tryAddDistinct(String key, String member, int max, Duration window) {
        Long allowed = redis.execute(ADD_DISTINCT, List.of("rl:" + key), member, Integer.toString(max),
                Long.toString(window.toMillis()));
        return allowed != null && allowed == 1L;
    }

    /** Counts one hit and returns the count so far in this window. */
    public long hit(String key, Duration window) {
        return incrementWithExpiry(redis, "rl:" + key, window);
    }

    /**
     * Takes back one hit counted by {@link #hit} or {@link #tryHit} for something that was refused further on (so a
     * refusal doesn't use up an allowance). Atomic: only an existing count above 0 goes down (one that expired meanwhile stays gone, never a counter without a window).
     */
    public void giveBack(String key) {
        redis.execute(GIVE_BACK, List.of("rl:" + key));
    }

    /** Seconds until this counter's window ends (for Retry-After); 1 if unknown. */
    public long secondsLeft(String key) {
        Long ttl = redis.getExpire("rl:" + key);
        return ttl == null || ttl < 1 ? 1 : ttl;
    }

    /** The count so far, without adding a hit. */
    public long current(String key) {
        String value = redis.opsForValue().get("rl:" + key);
        return value == null ? 0 : Long.parseLong(value);
    }

    /**
     * Adds 1 to a Redis counter and, if it was just created, makes it expire after {@code window}.
     * If Redis gives no answer, returns Long.MAX_VALUE so the caller treats it as over the limit.
     */
    public static long incrementWithExpiry(StringRedisTemplate redis, String fullKey, Duration window) {
        Long count = redis.execute(INCREMENT_WITH_EXPIRY, List.of(fullKey), Long.toString(window.toMillis()));
        return count == null ? Long.MAX_VALUE : count;
    }
}
