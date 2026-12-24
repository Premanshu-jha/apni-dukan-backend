package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Cache;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A cache whose values are read once per key at a time, without ever making another key wait. Caffeine's
 * {@code cache.get(key, loader)} runs the loader inside its map's compute, which locks the whole hash bin: a slow read
 * for one salon then holds back any other salon whose key falls in the same bin (with random ids, often), so it waits
 * for that read instead of getting its own answer or its 503 at the bulkhead. Here the loader runs outside any lock:
 * the first caller for a key reads, the others for that key wait for its answer (or its exception), and other keys go
 * on at once.
 */
final class OneLoad<K, V> {

    private final Cache<K, V> cache;
    private final ConcurrentHashMap<K, CompletableFuture<V>> loading = new ConcurrentHashMap<>();

    OneLoad(Cache<K, V> cache) {
        this.cache = cache;
    }

    V get(K key, Supplier<V> load) {
        return get(key, v -> true, load);
    }

    /** What is kept is used only while it is {@code right}; else read again. */
    V get(K key, Predicate<V> right, Supplier<V> load) {
        V hit = cache.getIfPresent(key);
        if (hit != null && right.test(hit)) {
            return hit;
        }
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> other = loading.putIfAbsent(key, mine);
        if (other != null) {
            return join(other);
        }
        try {
            V value = load.get();
            if (value != null) {
                cache.put(key, value);
            }
            mine.complete(value);
            return value;
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            loading.remove(key, mine);
        }
    }

    /** What the other caller's read gave: its value, or its exception as it was thrown. */
    private static <V> V join(CompletableFuture<V> other) {
        try {
            return other.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException r) {
                throw r;
            }
            if (e.getCause() instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }
}
