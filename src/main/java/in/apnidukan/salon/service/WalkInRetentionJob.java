package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.BirthdayStore;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.repo.WalkInWhatsAppStore;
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
 * Every hour, what walk-ins left behind goes once it is no longer needed (the policy's promise, M5 and M10):
 * <ul>
 *   <li>a walk-in's number, its WhatsApp yes and everything that hangs on them, 12 months after their last visit at
 *       that salon (all of the number's rows there together, so no older yes comes back);</li>
 *   <li>a birthday whose number has no walk-in row left at that salon (gone by this, a cancelled or no-show walk-in,
 *       or support's delete), and the records of when it was wished there;</li>
 *   <li>the walk-in's name on the visits of a number that goes (with its rows, in the same statement);</li>
 *   <li>walk-in come-back rows older than 12 months, WhatsApp queue rows older than 90 days (sent, skipped or
 *       cancelled; they hold the number) and wishes from before last year.</li>
 * </ul>
 * The STOP list stays: it is the number's own choice and must keep working. Batches of {@value #BATCH}, each its own
 * transaction; one server at a time; safe to run twice.
 */
@Component
public class WalkInRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(WalkInRetentionJob.class);

    static final Duration KEEP_WALK_INS = Duration.ofDays(365);
    static final Duration KEEP_MESSAGES = Duration.ofDays(90);
    static final int BATCH = 1_000;
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);

    private final CustomerStore customers;
    private final BirthdayStore birthdays;
    private final WalkInWhatsAppStore messages;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean jobs;

    public WalkInRetentionJob(CustomerStore customers, BirthdayStore birthdays, WalkInWhatsAppStore messages,
                              JobLeases leases, LongStatements statements, Clock clock,
                              @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.customers = customers;
        this.birthdays = birthdays;
        this.messages = messages;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 600_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("walk-in-retention", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many rows went. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        Instant before = now.minus(KEEP_WALK_INS);
        int gone = 0;
        int n;
        do {
            n = statements.run(() -> customers.purgeOld(before, BATCH));
            gone += n;
        } while (n > 0);
        do {
            n = statements.run(() -> birthdays.deleteOrphans(BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> birthdays.deleteOrphanWishes(BATCH));   // P2: wishes of numbers gone
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> messages.forgetFollowUps(before, BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> messages.forgetOld(now.minus(KEEP_MESSAGES), BATCH));
            gone += n;
        } while (n == BATCH);
        int lastYear = LocalDate.ofInstant(now, SalonTime.ZONE).getYear() - 1;
        gone += statements.run(() -> birthdays.forgetOld(lastYear));
        if (gone > 0) {
            log.info("Walk-in data past its time deleted: {} rows", gone);
        }
        return gone;
    }
}
