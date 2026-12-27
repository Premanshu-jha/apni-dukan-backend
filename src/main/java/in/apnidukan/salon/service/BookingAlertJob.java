package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamEmails;
import in.apnidukan.salon.repo.BookingAlertStore;
import in.apnidukan.salon.repo.BookingAlertStore.Missed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Every 10 seconds, on one server: looks whether new bookings' messages reached a phone of the salon ({@link BookingAlerts#check}), and
 * emails the super admins about those that didn't. The email comes beside the notification on the admin website (BookingAlertTeamWork):
 * that one goes through the same push services, and to nobody while no browser of our team has it on.
 */
@Component
public class BookingAlertJob {

    static final String JOB = "booking-alerts";
    static final Duration BETWEEN_EMAILS = Duration.ofMinutes(10);
    /** While it is our side that fails: every new booking would be one more line of the same. */
    static final Duration BETWEEN_TROUBLE_EMAILS = Duration.ofHours(3);
    private static final int IN_ONE_EMAIL = 200;
    private static final int LINES = 20;
    private static final Logger log = LoggerFactory.getLogger(BookingAlertJob.class);

    private final BookingAlerts alerts;
    private final BookingAlertStore store;
    private final ShopDirectory shops;
    private final TeamEmails emails;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;

    BookingAlertJob(BookingAlerts alerts, BookingAlertStore store, ShopDirectory shops, TeamEmails emails, JobLeases leases, Clock clock,
                    @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.alerts = alerts;
        this.store = store;
        this.shops = shops;
        this.emails = emails;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 40_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively(JOB, Duration.ofMinutes(2), this::runOnce);
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 900_000)
    public void forget() {
        if (enabled) {
            store.forget(clock.instant().minus(BookingAlerts.KEEP), 1_000);
        }
    }

    /** One round. Called by tests too. */
    public void runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        alerts.check(now);
        email(now);
    }

    /** Marked only once it went: a server that stops in between sends it twice, never not at all. */
    private void email(Instant now) {
        List<Missed> fresh = alerts.waiting(now, IN_ONE_EMAIL).stream().filter(m -> toTell(m, now)).toList();
        if (fresh.isEmpty()) {
            return;
        }
        BookingAlerts.Trouble trouble = alerts.trouble(now);
        Duration between = trouble.any() && fresh.stream().noneMatch(m -> BookingAlerts.urgent(m, now)) ? BETWEEN_TROUBLE_EMAILS : BETWEEN_EMAILS;
        if (store.lastEmail(now.minus(BookingAlerts.KEEP)).filter(at -> at.isAfter(now.minus(between))).isPresent()) {
            return;
        }
        boolean told = false;
        try {
            told = emails.toSuperAdmins(subject(fresh, trouble), body(fresh, trouble, now)).done();
        } catch (RuntimeException e) {
            log.warn("The email about bookings that reached no phone wasn't sent: {}", e.getClass().getSimpleName());
        }
        if (told) {
            store.emailed(fresh.stream().map(Missed::bookingId).toList(), now);
        }
    }

    /** Once, and again an hour before its time ({@link BookingAlerts#rang}). */
    private static boolean toTell(Missed m, Instant now) {
        Instant rang = BookingAlerts.rang(m, now);
        return rang != null && (m.emailedAt() == null || m.emailedAt().isBefore(rang));
    }

    private static String subject(List<Missed> fresh, BookingAlerts.Trouble trouble) {
        return trouble.any() ? "Clozest: booking alerts don't reach salons" : fresh.size() == 1
                ? "Clozest: call a salon, a booking reached no phone there" : "Clozest: " + fresh.size() + " bookings reached no phone";
    }

    private String body(List<Missed> fresh, BookingAlerts.Trouble trouble, Instant now) {
        Map<java.util.UUID, ShopCard> salons = shops.findAll(fresh.stream().map(Missed::shopId).collect(Collectors.toSet()));
        StringBuilder out = new StringBuilder();
        if (trouble.any()) {
            out.append("In the last hour ").append(trouble.recent().bookings()).append(" bookings of ").append(trouble.recent().salons())
                    .append(" salons reached no phone. So many at once is most likely our side: look at the backend's log on Railway (search "
                            + "for \"push\") and at Firebase. While it lasts, this email comes every 3 hours, and "
                            + "for a visit within 2 hours at once.\n\n");
        }
        out.append("Nobody at the salon knows of ").append(fresh.size() == 1 ? "this booking" : "these bookings").append(" yet:\n");
        for (Missed m : fresh.subList(0, Math.min(LINES, fresh.size()))) {
            ShopCard s = salons.get(m.shopId());
            out.append("- ").append(LockScreenName.of(s == null ? null : s.name(), 60, "A salon")).append(": ")
                    .append(BookingAlertTeamWork.when(m.startsAt(), now)).append(m.moved() ? ", moved to this time" : "").append('\n');
        }
        if (fresh.size() > LINES) {
            out.append("- and ").append(fresh.size() - LINES).append(" more\n");
        }
        return out.append("\nThe salon's numbers are at the top of the admin website's first page. Call, then tick \"Called\".").toString();
    }
}
