package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.JobMarks;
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
 *   <li>the walk-in's name on the visits of a number that goes (with its rows, in the same statement), and the
 *       number's first-notice record once no salon holds it (N4); and every hour, in batches, any first-notice record
 *       whose number no salon holds (whatever left it: a send that finished in the same instant as a delete, a
 *       deploy in between; Sneha's re-check);</li>
 *   <li>the typed name of a walk-in that kept no number (none typed, or it went with a cancel or a no-show), 12
 *       months after the visit (Pooja's G3; a cancel's or a no-show's name goes with its number already);</li>
 *   <li>walk-in come-back rows older than 12 months, WhatsApp queue rows older than 90 days (sent, skipped or
 *       cancelled; they hold the number) and wishes from before last year.</li>
 * </ul>
 * The STOP list stays: it is the number's own choice and must keep working. Batches of {@value #BATCH}, each its own
 * transaction; one server at a time; safe to run twice. The 12-month delete reads only the rows that crossed the 12
 * months since its last finished round (job_marks "walk-in-keep", from {@link #MARK_OVERLAP} before it), so its last, empty
 * round each hour reads about four days and an hour of rows (Siddharth's F1); its
 * first round ever reads them all once.
 */
@Component
public class WalkInRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(WalkInRetentionJob.class);

    static final Duration KEEP_WALK_INS = Duration.ofDays(365);
    static final Duration KEEP_MESSAGES = Duration.ofDays(90);
    /** The 12-month delete's mark (job_marks). */
    static final String MARK = "walk-in-keep";
    /** The names' mark (job_marks): walk-ins without a number, 12 months after the visit (Pooja's G3). */
    static final String NAMES_MARK = "walk-in-names";
    /**
     * Each round reads from this long before the last finished round's line: the unfinished-walk-in purge's look-back
     * plus a day (Siddharth's re-check). A no-show or cancelled walk-in row newer than a number's last visit keeps the
     * number at a round; WalkInContactPurgeJob deletes that row up to its LOOK_BACK (3 days) later, and the number's
     * last visit must still be inside the window then. The extra day covers clocks that differ and a late commit.
     */
    static final Duration MARK_OVERLAP = WalkInContactPurgeJob.LOOK_BACK.plus(Duration.ofDays(1));
    static final int BATCH = 1_000;
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);

    private final CustomerStore customers;
    private final BirthdayStore birthdays;
    private final WalkInWhatsAppStore messages;
    private final JobLeases leases;
    private final JobMarks marks;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean jobs;

    private final in.apnidukan.common.context.WhatsAppNumbers numbers;

    public WalkInRetentionJob(CustomerStore customers, BirthdayStore birthdays, WalkInWhatsAppStore messages,
                              JobLeases leases, JobMarks marks, LongStatements statements, Clock clock,
                              @Value("${app.jobs.enabled:true}") boolean jobs,
                              in.apnidukan.common.context.WhatsAppNumbers numbers) {
        this.numbers = numbers;
        this.customers = customers;
        this.birthdays = birthdays;
        this.messages = messages;
        this.leases = leases;
        this.marks = marks;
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
        // F1: only rows that crossed the line since the last finished round (all of them, the first time)
        Instant from = marks.get(MARK).map(m -> m.minus(MARK_OVERLAP)).orElse(Instant.EPOCH);
        int gone = 0;
        int n;
        do {
            n = statements.run(() -> customers.purgeOld(from, before, BATCH));
            gone += n;
        } while (n > 0);
        marks.advance(MARK, before, now);   // only once every number past the line went
        // G3: the names of walk-ins without a number, 12 months after the visit, from their own mark
        Instant namesFrom = marks.get(NAMES_MARK).map(m -> m.minus(MARK_OVERLAP)).orElse(Instant.EPOCH);
        do {
            n = statements.run(() -> customers.forgetOldNames(namesFrom, before, BATCH));
            gone += n;
        } while (n == BATCH);
        marks.advance(NAMES_MARK, before, now);
        do {
            n = statements.run(() -> birthdays.eraseWalkInBirthdays(BATCH));   // written by an older server meanwhile
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> birthdays.deleteOrphans(BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> birthdays.deleteOrphanWishes(BATCH));   // P2: wishes of numbers gone
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> messages.deleteOrphanNoticed(BATCH));   // N4: first notices of numbers gone
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> messages.deleteOrphanThanked(BATCH));   // thank-you marks of numbers gone
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> messages.deleteOrphanDayPeople(now, BATCH));   // WhatsApp day counts of numbers gone
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> numbers.forgetOrphans(BATCH));   // MSG91's words and user ids of numbers gone
            gone += n;
        } while (n >= BATCH);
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
