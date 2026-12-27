package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Until December 2026 the address search kept Google's address text in Redis for everybody ("geocode:" and "geocode-at:"). Nobody
 * reads those any more; this deletes them, 10 minutes after a start (the servers of before are gone by then) and once a day, a
 * few hundred keys at a time. A later release drops it: 30 days after the last old server they are gone by themselves.
 */
@Component
public class OldAddressCache {

    static final int SLICE = 500;
    private static final Logger log = LoggerFactory.getLogger(OldAddressCache.class);

    private final StringRedisTemplate redis;
    private final JobLeases leases;
    private final boolean jobs;

    public OldAddressCache(StringRedisTemplate redis, JobLeases leases, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.redis = redis;
        this.leases = leases;
        this.jobs = jobs;
    }

    @Scheduled(initialDelay = 600_000, fixedDelay = 86_400_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("old-address-cache", Duration.ofMinutes(10), this::runOnce);
        }
    }

    /** Returns how many went. Called by tests too. */
    public int runOnce() {
        int gone = delete("geocode:*") + delete("geocode-at:*");
        if (gone > 0) {
            log.info("Address search: {} kept answers with address text deleted", gone);
        }
        return gone;
    }

    private int delete(String pattern) {
        int gone = 0;
        List<String> keys = new ArrayList<>();
        try (Cursor<String> all = redis.scan(ScanOptions.scanOptions().match(pattern).count(SLICE).build())) {
            while (all.hasNext()) {
                keys.add(all.next());
                if (keys.size() == SLICE) {
                    gone += unlink(keys);
                }
            }
        }
        return gone + unlink(keys);
    }

    private int unlink(List<String> keys) {
        Long n = keys.isEmpty() ? null : redis.unlink(keys);
        keys.clear();
        return n == null ? 0 : n.intValue();
    }
}
