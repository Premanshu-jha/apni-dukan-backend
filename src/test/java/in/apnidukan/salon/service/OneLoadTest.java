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
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            Future<String> first = one.submit(() -> cache.get("k", () -> {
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
            // The second caller comes while the first is still reading: it waits for that read (parked), never
            // reading itself; without the waiting it would read at once and finish
            java.util.concurrent.atomic.AtomicReference<String> got = new java.util.concurrent.atomic.AtomicReference<>();
            Thread second = new Thread(() -> got.set(cache.get("k", () -> {
                reads.incrementAndGet();
                return "other";
            })));
            second.start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (second.getState() != Thread.State.WAITING && second.getState() != Thread.State.TERMINATED
                    && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertThat(second.getState()).as("waiting for the first read").isEqualTo(Thread.State.WAITING);
            finish.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo("V");
            second.join(10_000);
            assertThat(got.get()).isEqualTo("V");
            assertThat(reads.get()).isEqualTo(1);
        } finally {
            finish.countDown();
            one.shutdownNow();
        }
        assertThatThrownBy(() -> cache.get("x", () -> {
            throw new IllegalStateException("busy");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(cache.get("x", () -> "fine")).isEqualTo("fine");
    }
}
