package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.repo.LeaveRequestStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Every 5 minutes, on one server at a time (JobLeases), in short batches (each its own transaction):
 * <ul>
 *   <li>leave requests still waiting after their last day ended (India time) LAPSE, and each barber is told no;</li>
 *   <li>the salons with a request waiting are read a page at a time, and those whose plan in effect is now Start
 *       (SalonFeatures) have their waiting requests CLOSED, each barber told "Ask the owner".</li>
 * </ul>
 * Safe to run twice: each change names the status it expects (LeaveRequestStore), so nothing is changed or told twice.
 */
@Component
public class LeaveRequestJob {

    private static final Logger log = LoggerFactory.getLogger(LeaveRequestJob.class);

    /** A round never runs longer than this (another server takes over after it). */
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);

    private final LeaveRequests requests;
    private final LeaveRequestStore store;
    private final SalonFeatures features;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean enabled;
    /** Rows (or salons) per batch (app.jobs.leave-requests-batch, default 200). */
    private final int batchSize;

    public LeaveRequestJob(LeaveRequests requests, LeaveRequestStore store, SalonFeatures features, JobLeases leases,
                           LongStatements statements, Clock clock,
                           @Value("${app.jobs.enabled:true}") boolean enabled,
                           @Value("${app.jobs.leave-requests-batch:200}") int batchSize) {
        this.requests = requests;
        this.store = store;
        this.features = features;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.enabled = enabled;
        // At least one (0 would loop forever); never thrown from here (SpotBugs CT_CONSTRUCTOR_THROW)
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 45_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("leave-requests", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many requests lapsed or closed. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int lapsed = 0;
        int batch;
        do {
            batch = statements.run(() -> requests.lapseEnded(now, batchSize));
            lapsed += batch;
        } while (batch == batchSize);

        int closed = 0;
        SalonFeatures.Cache plans = features.cache();
        UUID after = null;
        List<UUID> page;
        do {
            UUID from = after;
            page = statements.run(() -> store.salonsWaiting(from, batchSize));
            for (UUID shopId : page) {
                if (!plans.grow(shopId)) {
                    closed += statements.run(() -> requests.close(shopId, now));
                }
            }
            after = page.isEmpty() ? null : page.get(page.size() - 1);
        } while (page.size() == batchSize);
        if (lapsed + closed > 0) {
            log.info("Leave requests: {} lapsed after their last day, {} closed (salon now on Start)", lapsed, closed);
        }
        return lapsed + closed;
    }
}
