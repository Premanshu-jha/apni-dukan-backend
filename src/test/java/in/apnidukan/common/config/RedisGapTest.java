package in.apnidukan.common.config;

import io.lettuce.core.RedisException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisSystemException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What is tried again while the connection to Redis is away for a moment, and for how long. */
class RedisGapTest {

    private final AtomicLong clock = new AtomicLong(-5);   // System.nanoTime may be negative
    private final RedisGap gap = new RedisGap(clock::get);
    private final AtomicInteger asked = new AtomicInteger();

    private static RedisSystemException refused() {
        return new RedisSystemException("Redis exception", new RedisException("Currently not connected. Commands are rejected."));
    }

    /** Refused so many times, 100 ms apart, then it gets through. */
    private String after(int refusals) {
        asked.set(0);
        return gap.over(() -> {
            if (asked.incrementAndGet() > refusals) {
                return "yes";
            }
            clock.addAndGet(Duration.ofMillis(100).toNanos());
            throw refused();
        });
    }

    @Test
    void aShortBreakIsNoErrorAndALongOneIsWaitedForOnlyOnce() {
        assertThat(after(3)).isEqualTo("yes");
        assertThatThrownBy(() -> after(1_000)).isInstanceOf(RedisSystemException.class);
        assertThat(asked.get()).as("half a second").isBetween(5, 7);
        assertThatThrownBy(() -> after(1_000)).isInstanceOf(RedisSystemException.class);
        assertThat(asked.get()).as("at once from then on").isEqualTo(1);
        assertThat(after(0)).isEqualTo("yes");
        assertThat(after(3)).as("a new break").isEqualTo("yes");
    }

    @Test
    void aBreakLongAfterOneNobodySawTheEndOfIsANewOne() {
        assertThatThrownBy(() -> after(1_000)).isInstanceOf(RedisSystemException.class);
        clock.addAndGet(RedisGap.FORGOTTEN.toNanos());
        assertThat(after(2)).isEqualTo("yes");
    }

    /** One that was on its way when the connection broke is sent again; whatever else went wrong isn't. */
    @Test
    void onlyABrokenConnectionIsTriedAgain() {
        asked.set(0);
        assertThat(gap.over(() -> {
            if (asked.incrementAndGet() == 1) {
                throw new RedisSystemException("x", new RedisException("Connection disconnected"));
            }
            return "yes";
        })).isEqualTo("yes");
        for (RuntimeException e : new RuntimeException[] {new QueryTimeoutException("no answer"), new RedisSystemException("x", null),
                new RedisSystemException("x", new io.lettuce.core.RedisCommandExecutionException("LOADING")),
                new RedisSystemException("x", new RedisException("Connection closed"))}) {
            asked.set(0);
            assertThatThrownBy(() -> gap.over(() -> {
                asked.incrementAndGet();
                throw e;
            })).isSameAs(e);
            assertThat(asked.get()).isEqualTo(1);
        }
    }
}
