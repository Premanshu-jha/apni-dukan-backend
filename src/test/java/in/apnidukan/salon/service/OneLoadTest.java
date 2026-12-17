package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** OneLoad: a slow read for one key never holds back another, even one in the same hash bin. */
class OneLoadTest {

    /** Keys that all fall in the same hash bin (what random salon ids sometimes do). */
    private record Same(String name) {
        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    void aSlowReadForOneKeyNeverHoldsBackAnotherInTheSameBin() throws Exception {
        OneLoad<Same, String> cache = new OneLoad<>(Caffeine.newBuilder().maximumSize(10).<Same, String>build());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = one.submit(() -> cache.get(new Same("a"), () -> {
                reading.countDown();
                try {
                    finish.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "A";
            }));
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            assertThat(cache.get(new Same("b"), () -> "B")).isEqualTo("B");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2_000);
            finish.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS)).isEqualTo("A");
        } finally {
            finish.countDown();
            one.shutdownNow();
        }
    }

    @Test
    void theSameKeyIsReadOnceAndAFailedReadIsTriedAgain() throws Exception {
        OneLoad<String, String> cache = new OneLoad<>(Caffeine.newBuilder().maximumSize(10).<String, String>build());
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = two.submit(() -> cache.get("k", () -> {
                reads.incrementAndGet();
                reading.countDown();
                try {
                    finish.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "V";
            }));
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
            Future<String> second = two.submit(() -> cache.get("k", () -> {
                reads.incrementAndGet();
                return "other";
            }));
            finish.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo("V");
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo("V");
            assertThat(reads.get()).isEqualTo(1);
        } finally {
            finish.countDown();
            two.shutdownNow();
        }
        assertThatThrownBy(() -> cache.get("x", () -> {
            throw new IllegalStateException("busy");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(cache.get("x", () -> "fine")).isEqualTo("fine");
    }
}
