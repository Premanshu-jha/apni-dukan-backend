package in.apnidukan.privacy.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.privacy.repo.RetainedDataStore;
import in.apnidukan.privacy.repo.SecurityEventStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Once a day (03:50 in India): erases what the DPDP year is over for, the locked copies whose {@code erase_after} has
 * come and the security log's lines older than {@link Retention#KEEP}. In slices of {@code batch} rows, each its own
 * short statement (LongStatements), until a slice comes back short; on one server at a time (JobLeases). Files taken out
 * of use go by their own queue (file_deletions, due a year after), not here.
 */
@Component
public class RetentionEraseJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionEraseJob.class);
    static final String JOB = "retention-erase";
    static final Duration MAX_RUN = Duration.ofHours(2);

    private final RetainedDataStore vault;
    private final SecurityEventStore events;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final int batch;
    private final boolean enabled;

    public RetentionEraseJob(RetainedDataStore vault, SecurityEventStore events, JobLeases leases,
                             LongStatements statements, Clock clock,
                             @Value("${app.cleanup.batch:10000}") int batch,
                             @Value("${app.jobs.enabled:true}") boolean enabled) {
        if (batch < 1) {
            throw new IllegalStateException("app.cleanup.batch must be at least 1");
        }
        this.vault = vault;
        this.events = events;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.batch = batch;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 50 3 * * *", zone = "Asia/Kolkata")
    public void scheduled() {
        if (enabled) {
            leases.runExclusively(JOB, MAX_RUN, this::runOnce);
        }
    }

    /** One round; returns how many rows went (both tables). Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        int copies = 0;
        int n;
        do {
            n = statements.run(() -> vault.eraseDue(now, batch));
            copies += n;
        } while (n == batch);
        Instant before = now.minus(Retention.KEEP);
        int lines = 0;
        do {
            n = statements.run(() -> events.eraseBefore(before, batch));
            lines += n;
        } while (n == batch);
        if (copies + lines > 0) {
            log.info("Erased {} locked copies and {} security log lines a year after they were kept", copies, lines);
        }
        return copies + lines;
    }
}
