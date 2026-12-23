package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Every hour: which cards went to whom, and what they did with them, goes 90 days after it was sent (as the messages:
 * app.notifications.keep-days); then the versions of a card that nobody can see any more. In slices, each its own short
 * statement; one server at a time; safe to run twice.
 */
@Component
public class SalonCardCleanupJob {

    static final int BATCH = 5_000;
    /** A version just replaced may still be going with a message at this moment. */
    static final Duration JUST_REPLACED = Duration.ofDays(1);
    /** What our team took off can't be chosen again for this long. */
    static final Duration KEEP_TAKEN_OFF = Duration.ofDays(365);
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(SalonCardCleanupJob.class);

    private final SalonOwnCardStore cards;
    private final CardSendStore sends;
    private final OwnCardReads reads;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean jobs;

    public SalonCardCleanupJob(SalonOwnCardStore cards, CardSendStore sends, OwnCardReads reads, JobLeases leases,
                               LongStatements statements, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.cards = cards;
        this.sends = sends;
        this.reads = reads;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 900_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("salon-cards", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many rows went. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        int gone = 0;
        int n;
        do {
            n = statements.run(() -> sends.purge(reads.oldest(), BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> cards.purge(now.minus(JUST_REPLACED), now.minus(KEEP_TAKEN_OFF), BATCH));
            gone += n;
        } while (n == BATCH);
        if (gone > 0) {
            log.info("Salon cards past their time deleted: {} rows", gone);
        }
        return gone;
    }
}
