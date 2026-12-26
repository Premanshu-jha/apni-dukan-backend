package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.TeamEmails;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * An email to the super admins within a minute, at any hour, when a customer told us of a work photo: one of somebody nude, or a
 * faked one, must be gone within two hours. One email for all since the last. Never who told us, nor which salon.
 */
@Component
public class WorkPhotoAlerts {

    private static final Logger log = LoggerFactory.getLogger(WorkPhotoAlerts.class);

    private final WorkPhotoStore photos;
    private final TeamEmails emails;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    WorkPhotoAlerts(WorkPhotoStore photos, TeamEmails emails, JobLeases leases, Clock clock,
                    @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.photos = photos;
        this.emails = emails;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 65_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("photo-reports", Duration.ofMinutes(5), this::email);
        }
    }

    /** Taken first, so a server beside this one sends none; given back when the email didn't go. */
    public void email() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        WorkPhotoStore.Untold reports = photos.takeUntold(now);
        if (reports.all() == 0) {
            return;
        }
        boolean told = false;
        try {
            told = emails.toSuperAdmins(reports.urgent() > 0 ? "Clozest: a customer says a salon's photo is nude or faked"
                            : "Clozest: a customer told us about a salon's photo",
                    (reports.all() == 1 ? "One new report" : reports.all() + " new reports") + ", " + reports.urgent() + " of them of nudity or "
                            + "a faked picture: those photos are hidden, and must be decided on within 2 hours. Look on the admin website, "
                            + "Salon checks, Photos. If it may show a child, lock it: don't open, send or delete it, and follow the written "
                            + "procedure.").done();
        } catch (RuntimeException e) {
            log.warn("Photo report email not sent: {}", e.getClass().getSimpleName());
        }
        if (!told) {
            photos.untold(now);
        }
    }
}
