package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.TeamEmails;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * An email to the super admins within a minute, at any hour, when a customer told us of a work photo: one of somebody nude, or a
 * faked one, must be gone within two hours: what nobody decided on by then hides itself in the same round. One email for all since the
 * last. Never who told us, nor which salon.
 */
@Component
public class WorkPhotoAlerts {

    private static final Logger log = LoggerFactory.getLogger(WorkPhotoAlerts.class);

    /** More at once is one email all the same: "200 new reports". */
    private static final int MOST = 200;

    private final WorkPhotoStore photos;
    private final WorkPhotoReports reports;
    private final TeamEmails emails;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    WorkPhotoAlerts(WorkPhotoStore photos, WorkPhotoReports reports, TeamEmails emails, JobLeases leases, Clock clock,
                    @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.photos = photos;
        this.reports = reports;
        this.emails = emails;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 65_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("photo-reports", Duration.ofMinutes(5), this::round);
        }
    }

    void round() {
        hideUndecided();
        email();
    }

    /** Each in a transaction of its own. Also called by tests. */
    public int hideUndecided() {
        return (int) reports.undecided().stream().filter(reports::hideUndecided).count();
    }

    /**
     * Marked as told only once the email went: a server that stops in between leaves them for the next round, so our team may read of a
     * report twice, never of none. One server at a time (the lease).
     */
    public void email() {
        List<WorkPhotoStore.Report> fresh = photos.untold(MOST);
        if (fresh.isEmpty()) {
            return;
        }
        long urgent = fresh.stream().filter(r -> r.reason() == PhotoReport.NUDITY_OR_FAKE).count();
        boolean told = false;
        try {
            told = emails.toSuperAdmins(urgent > 0 ? "Clozest: a customer says a salon's photo is nude or faked"
                            : "Clozest: a customer told us about a salon's photo",
                    (fresh.size() == 1 ? "One new report" : fresh.size() + " new reports") + ", " + urgent + " of them of nudity or a faked "
                            + "picture: those must be decided on within 2 hours. Look on the admin website, Salon checks, Photos. If it may "
                            + "show a child in a sexual way, lock it: don't open, send or delete it, and follow the written procedure.").done();
        } catch (RuntimeException e) {
            log.warn("Photo report email not sent: {}", e.getClass().getSimpleName());
        }
        if (told) {
            photos.told(fresh, clock.instant().truncatedTo(ChronoUnit.MICROS));
        }
    }
}
