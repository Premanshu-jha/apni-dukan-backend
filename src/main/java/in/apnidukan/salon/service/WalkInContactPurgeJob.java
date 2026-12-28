package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.CustomerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Every hour: a walk-in's number goes when the walk-in ended without becoming a visit. A cancel deletes it at once
 * (SalonDayService.cancel); this round takes the rest once their day is over (India time): a no-show (a walk-in kept
 * for later that nobody came for), or cancelled (a no-show undone closes it as cancelled). A walk-in still in the
 * chair after midnight is never touched (the automatic end completes it). Deleting a "no" never brings back an older
 * yes (CustomerStore.purgeUnfinished). One booked by phone is looked for by its day, however long before it was written
 * down. Of the others only rows added in the last {@link #LOOK_BACK} are looked at (a walk-in is for today; older rows were dealt with by earlier rounds; a row older than that whose walk-in was closed even later
 * stays: scenario 18.34), 1,000 at a time, each slice its own short transaction. Safe on several servers (a job lease)
 * and to run twice.
 */
@Component
public class WalkInContactPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(WalkInContactPurgeJob.class);
    static final String JOB = "walk-in-contact-purge";
    static final Duration MAX_RUN = Duration.ofMinutes(5);
    /** How far back a round looks: a few days, so a round missed (a deploy, a server down) is caught up. */
    static final Duration LOOK_BACK = Duration.ofDays(3);
    static final int BATCH = 1_000;

    private final CustomerStore customers;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean enabled;

    public WalkInContactPurgeJob(CustomerStore customers, JobLeases leases, LongStatements statements, Clock clock,
                                 @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.customers = customers;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 120_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively(JOB, MAX_RUN, this::runOnce);
        }
    }

    /** One round; returns how many numbers went. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        Instant dayStart = Availability.dayStart(LocalDate.ofInstant(now, SalonTime.ZONE));
        int gone = 0;
        int n;
        do {   // a full slice means there may be more
            n = statements.run(() -> customers.purgeUnfinished(dayStart, now.minus(LOOK_BACK), BATCH));
            gone += n;
        } while (n == BATCH);
        if (gone > 0) {
            log.info("Removed {} walk-in numbers of walk-ins that never became a visit", gone);
        }
        return gone;
    }
}
