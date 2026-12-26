package in.apnidukan.common.config;

import io.lettuce.core.RedisException;
import org.springframework.data.redis.RedisSystemException;

import java.time.Duration;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * A connection to Redis that breaks is there again within milliseconds, as a rule. Commands sent in that moment are refused at once
 * (RedisSettings), so they are tried again here until {@link #BRIDGED} after the first refusal: nobody notices. When Redis is really gone
 * the wait is over for everybody at once, and each later command is refused without waiting, until one gets through again.
 *
 * <p><b>Only a command that never left is tried again</b>, as the client says so of it. One that was sent and got no answer may have been
 * carried out (a count, a code used up), so it isn't repeated here.
 */
class RedisGap {

    /** As long as a command may take when Redis is there but slow (spring.data.redis.timeout). */
    static final Duration BRIDGED = Duration.ofMillis(500);
    static final Duration PAUSE = Duration.ofMillis(20);
    /** No refusal for this long: the next one is of a new outage, though nobody asked in between. */
    static final Duration FORGOTTEN = Duration.ofSeconds(10);

    private final LongSupplier nanos;
    /** When commands began to be refused, and when one last was; {@link #NEVER}: the last one got through. */
    private volatile long since = NEVER;
    private volatile long last = NEVER;
    private static final long NEVER = Long.MIN_VALUE;

    RedisGap() {
        this(System::nanoTime);
    }

    RedisGap(LongSupplier nanos) {
        this.nanos = nanos;
    }

    <T> T over(Supplier<T> command) {
        while (true) {
            try {
                T answer = command.get();
                if (since != NEVER) {
                    since = NEVER;
                }
                return answer;
            } catch (RedisSystemException e) {
                if (!neverSent(e) || !worthWaiting()) {
                    throw e;
                }
            }
        }
    }

    /** False once the outage is older than {@link #BRIDGED}, or this server is stopping. */
    private boolean worthWaiting() {
        long now = nanos.getAsLong();
        long from = since;
        if (from == NEVER || now - last > FORGOTTEN.toNanos()) {
            from = now;
            since = now;   // two at once: a few milliseconds more or less
        }
        last = now;
        if (now - from >= BRIDGED.toNanos()) {
            return false;
        }
        try {
            Thread.sleep(PAUSE.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The client's own refusal ("Currently not connected. Commands are rejected."); it has no type of its own. */
    static boolean neverSent(RedisSystemException e) {
        Throwable cause = e.getCause();
        return cause != null && cause.getClass() == RedisException.class && cause.getMessage() != null
                && cause.getMessage().contains("Commands are rejected");
    }
}
