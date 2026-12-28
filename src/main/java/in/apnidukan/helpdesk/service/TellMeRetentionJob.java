package in.apnidukan.helpdesk.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.helpdesk.repo.TicketStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneId;

/**
 * "Tell me when one opens", asked 12 months ago and no salon since: it ends and the place in it is erased, as Privacy says. (When she was
 * told, or deleted her account, it went then: TicketStore.)
 */
@Component
public class TellMeRetentionJob {

    static final Period KEPT = Period.ofMonths(12);
    static final int SLICE = 200;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final TicketStore store;
    private final JobLeases leases;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean enabled;

    public TellMeRetentionJob(TicketStore store, JobLeases leases, TransactionOperations transactions, Clock clock,
                              @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.leases = leases;
        this.transactions = transactions;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 420_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("tell-me-retention", Duration.ofMinutes(10), this::runOnce);
        }
    }

    /** One slice an hour; returns how many ended. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        Integer ended = transactions.execute(s -> store.endOldTellMe(now.atZone(INDIA).minus(KEPT).toInstant(), now, SLICE));
        return ended == null ? 0 : ended;
    }
}
