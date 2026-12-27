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
 * <p>Also tried again: a command that was on its way when the connection broke, as the client itself did before commands were refused. It may
 * then be carried out twice, which does little harm: a count is one too high (an alert sent once a day may so be missed that day), and what may happen once only (using up a code) is given to
 * the first and refused to the second. One that got no answer in time on a connection that stands isn't repeated.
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
                if (!cutOff(e) || !worthWaiting()) {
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

    /** The client's own two answers for a connection that isn't there, before and after sending; they have no type of their own. */
    static boolean cutOff(RedisSystemException e) {
        Throwable cause = e.getCause();
        return cause != null && cause.getClass() == RedisException.class && cause.getMessage() != null
                && (cause.getMessage().contains("Commands are rejected") || cause.getMessage().equals("Connection disconnected"));
    }
}
