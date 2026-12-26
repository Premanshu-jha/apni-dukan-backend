package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.repo.PageCheckStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.IntSupplier;

/** What of salons' pages is past its time goes, every hour, on one server: slices, each a short statement of its own. */
@Component
public class SalonPageCleanupJob {

    static final int BATCH = 5_000;
    /** The checks, which hold no picture and no words: a little longer than the limits look back, as the cards'. */
    static final Duration KEEP_CHECKS = SalonCardCleanupJob.KEEP_CHECKS;
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(SalonPageCleanupJob.class);

    private final PageCheckStore checks;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    public SalonPageCleanupJob(PageCheckStore checks, JobLeases leases, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.checks = checks;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 1_020_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("salon-pages", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many rows went. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        int gone = all(() -> checks.purge(now.minus(KEEP_CHECKS), BATCH));
        if (gone > 0) {
            log.info("Salons' pages: {} rows past their time deleted", gone);
        }
        return gone;
    }

    private static int all(IntSupplier slice) {
        int gone = 0;
        int n;
        do {
            n = slice.getAsInt();
            gone += n;
        } while (n == BATCH);
        return gone;
    }
}
