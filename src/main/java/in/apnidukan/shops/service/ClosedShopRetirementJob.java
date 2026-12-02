package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.shops.repo.ShopRepository;
import in.apnidukan.shops.repo.ShopRetirementStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Every 10 minutes: retires closed shops whose personal data is still in use (ShopRetirement), those closed before
 * retiring existed; a shop closed now is retired as it closes. {@value #SLICE} shops per transaction (each locked, SKIP
 * LOCKED so two servers never take the same one), at most {@value #MAX_PER_RUN} a run, on one server at a time.
 */
@Component
public class ClosedShopRetirementJob {

    private static final Logger log = LoggerFactory.getLogger(ClosedShopRetirementJob.class);
    static final String JOB = "closed-shop-retirement";
    static final int SLICE = 20;
    static final int MAX_PER_RUN = 1_000;

    private final ShopRetirementStore store;
    private final ShopRepository shops;
    private final ShopRetirement retirement;
    private final JobLeases leases;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean enabled;

    public ClosedShopRetirementJob(ShopRetirementStore store, ShopRepository shops, ShopRetirement retirement,
                                   JobLeases leases, TransactionOperations transactions, Clock clock,
                                   @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.shops = shops;
        this.retirement = retirement;
        this.leases = leases;
        this.transactions = transactions;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 600_000, initialDelay = 240_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively(JOB, Duration.ofMinutes(10), this::runOnce);
        }
    }

    /** One round; returns how many shops were retired. Called by tests too. */
    public int runOnce() {
        int retired = 0;
        while (retired < MAX_PER_RUN) {
            Integer done = transactions.execute(status -> {
                List<UUID> due = store.due(SLICE);
                for (UUID id : due) {
                    shops.lockById(id).ifPresent(shop -> retirement.retire(shop, null, clock.instant()));
                }
                return due.size();
            });
            if (done == null || done == 0) {
                break;
            }
            retired += done;
        }
        if (retired > 0) {
            log.info("Took the personal data of {} closed shops out of use (locked copy kept a year)", retired);
        }
        return retired;
    }
}
