package in.apnidukan.leads.service;

import in.apnidukan.common.jobs.JobLeases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Once a day (04:00 in India): a contacted lead nobody worked on for {@link #IDLE} (a year) has its details forgotten
 * (LeadService.forgetInactive: into the locked copy, out of the lead), since we no longer need a business's name and
 * number we stopped talking to (DPDP: erase once the purpose is over). {@value #SLICE} per transaction, at most
 * {@value #MAX_PER_RUN} a run, on one server at a time. Saving such a lead again starts afresh.
 */
@Component
public class LeadInactivityJob {

    private static final Logger log = LoggerFactory.getLogger(LeadInactivityJob.class);
    static final String JOB = "lead-inactivity";
    static final Duration IDLE = Duration.ofDays(365);
    static final int SLICE = 200;
    static final int MAX_PER_RUN = 10_000;

    private final LeadService leads;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;

    public LeadInactivityJob(LeadService leads, JobLeases leases, Clock clock,
                             @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.leads = leads;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Kolkata")
    public void scheduled() {
        if (enabled) {
            leases.runExclusively(JOB, Duration.ofMinutes(30), this::runOnce);
        }
    }

    /** One round; returns how many leads were forgotten. Called by tests too. */
    public int runOnce() {
        int forgotten = 0;
        int n;
        do {
            n = leads.forgetInactive(clock.instant().minus(IDLE), SLICE);
            forgotten += n;
        } while (n == SLICE && forgotten < MAX_PER_RUN);
        if (forgotten > 0) {
            log.info("Forgot the details of {} leads nobody worked on for a year (locked copy kept a year)", forgotten);
        }
        return forgotten;
    }
}
