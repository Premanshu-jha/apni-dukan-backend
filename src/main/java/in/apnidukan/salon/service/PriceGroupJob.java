package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.domain.PriceGroupState;
import in.apnidukan.salon.repo.PriceGroupStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * What only time brings to price groups. Every hour: the salons whose new prices stood for 30 days move, and a live salon without a
 * group worked out gets its first (all of them in the first round of this version: their 7 days start then). Every night: every
 * live salon is looked at, for a change nobody told us of (saved by a server of an older version, our ranges changed). One server
 * at a time, each salon in its own short transaction.
 */
@Component
public class PriceGroupJob {

    private static final Logger log = LoggerFactory.getLogger(PriceGroupJob.class);

    private static final Duration MAX_ROUND = Duration.ofMinutes(55);
    /** A round looks at no other salon after this long, inside its lease. */
    private static final Duration WORK_FOR = Duration.ofMinutes(50);
    private static final int BATCH = 500;

    private final SalonPriceGroups groups;
    private final PriceGroupStore store;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;

    public PriceGroupJob(SalonPriceGroups groups, PriceGroupStore store, JobLeases leases, Clock clock,
                         @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.groups = groups;
        this.store = store;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    /** Also soon after a start: a new version's first round shouldn't wait for the hour. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 45_000)
    public void hourly() {
        if (enabled) {
            leases.runExclusively("price-groups", MAX_ROUND, this::runOnce);
        }
    }

    @Scheduled(cron = "0 10 2 * * *", zone = "Asia/Kolkata")
    public void nightly() {
        if (enabled) {
            leases.runExclusively("price-groups-all", MAX_ROUND, this::runAll);
        }
    }

    /** The hourly round; how many groups changed. Tests call it. */
    public int runOnce() {
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        return each(after -> store.movingSince(clock.instant().minus(PriceGroupState.STANDS), after, BATCH), stopAt)
                + each(after -> store.unset(after, BATCH), stopAt);
    }

    /** The nightly round. */
    public int runAll() {
        return each(after -> store.live(after, BATCH), System.nanoTime() + WORK_FOR.toNanos());
    }

    private int each(Function<UUID, List<UUID>> next, long stopAt) {
        int changed = 0;
        UUID after = new UUID(0, 0);
        List<UUID> batch;
        do {
            batch = next.apply(after);
            for (UUID shopId : batch) {
                if (System.nanoTime() - stopAt >= 0) {
                    log.warn("Price groups: this round's time is over at salon {}; the rest next time", shopId);
                    return changed;
                }
                after = shopId;
                try {
                    changed += groups.check(shopId) == PriceGroupState.Change.NONE ? 0 : 1;
                } catch (DataAccessException e) {
                    log.warn("The price group of salon {} stays as it is for now: {}", shopId, e.getClass().getSimpleName());
                }
            }
        } while (batch.size() == BATCH);
        if (changed > 0) {
            log.info("{} salons' price groups changed", changed);
        }
        return changed;
    }
}
