package in.apnidukan.salon.service;

import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.NumberNeeded.Who;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.PublicNumberStore.Told;
import in.apnidukan.salon.repo.PublicNumberStore.Untold;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tells owners whose live salon has no number customers can call, in the app and by push: once when the policy that asks for one is
 * in force, and once more from {@value #DAYS_BEFORE} days before their salon would stop taking bookings (NumberNeeded; no setting of its
 * own). In the reminder's days one who was never told gets the reminder only.
 * Whose landline waits for our own team's call gets no notice, but the reminder, which says so.
 *
 * <p>Every 10 minutes, on one server, from 9 AM to 9 PM in India, {@value #BATCH} salons a transaction. That an owner was told is
 * written with the message, under a key: two servers at once, or a restart, send nothing twice.
 *
 * <p>Beside it, from 20 seconds after a start: salons that an older server approved before the policy, while a new version went out or was
 * taken back, are put on the list of those live before ({@link #keepWhoWasLive}), so each has its days to answer.
 */
@Component
public class NumberNotices {

    static final int DAYS_BEFORE = 2;
    static final int BATCH = 200;
    static final String URL = "/salon/day";
    private static final LocalTime FROM = LocalTime.of(9, 0);
    private static final LocalTime UNTIL = LocalTime.of(21, 0);
    private static final String DAY_PATTERN = "d MMM yyyy";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern(DAY_PATTERN, Locale.ENGLISH);
    private static final String QUESTION = "Which number can customers call?";
    private static final Logger log = LoggerFactory.getLogger(NumberNotices.class);

    private final NumberNeeded needed;
    private final PublicNumberStore store;
    private final Notifications notifications;
    private final TransactionTemplate transactions;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    public NumberNotices(NumberNeeded needed, PublicNumberStore store, Notifications notifications, TransactionTemplate transactions,
                         JobLeases leases, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.needed = needed;
        this.store = store;
        this.notifications = notifications;
        this.transactions = transactions;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 600_000, initialDelay = 300_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("number-notices", Duration.ofMinutes(10), this::runOnce);
        }
    }

    @Scheduled(fixedDelay = 600_000, initialDelay = 20_000)
    public void keep() {
        if (jobs) {
            leases.runExclusively("number-live-before", Duration.ofMinutes(10), this::keepWhoWasLive);
        }
    }

    /** Returns how many were missing. Called by tests too. */
    public int keepWhoWasLive() {
        Who who = needed.who();
        if (who == Who.EVERYBODY) {
            return 0;   // nobody reads that list any more
        }
        int missing = store.keepLiveBefore(who == Who.NOBODY ? null : LocalDate.parse(needed.version()).atStartOfDay(SalonTime.ZONE).toInstant());
        if (missing > 0) {
            log.info("Number for customers: {} salons were live before the rule and are listed so now", missing);
        }
        return missing;
    }

    /** One round; returns how many owners were told something. Called by tests too. */
    public int runOnce() {
        keepWhoWasLive();   // before anybody reads that bookings have stopped
        Instant now = clock.instant();
        LocalTime time = LocalTime.ofInstant(now, SalonTime.ZONE);
        if (needed.who() == Who.NOBODY || time.isBefore(FROM) || !time.isBefore(UNTIL)) {
            return 0;
        }
        LocalDate stops = needed.who() == Who.EVERYBODY ? null : needed.everybodyFrom().orElse(null);
        LocalDate policy = LocalDate.parse(needed.version());
        int told = 0;
        if (stops != null && !LocalDate.ofInstant(now, SalonTime.ZONE).isBefore(stops.minusDays(DAYS_BEFORE))) {
            told += all(Told.REMINDER, stops, true, policy, stops, now);
        }
        told += all(Told.NOTICE, policy, false, policy, stops, now);
        if (told > 0) {
            log.info("Number for customers: {} owners told", told);
        }
        return told;
    }

    private int all(Told what, LocalDate about, boolean onlyBefore, LocalDate policy, LocalDate stops, Instant now) {
        int told = 0;
        List<Untold> batch;
        int sent;
        do {
            batch = store.untold(what, about, needed.version(), onlyBefore, BATCH);
            List<Untold> these = batch;
            Integer n = transactions.execute(s -> {
                List<Notice> out = new ArrayList<>();
                for (Untold u : these) {
                    if (store.told(u, what, about, now)) {
                        out.add(what == Told.REMINDER ? reminder(u, stops, now) : notice(u, !u.liveBefore() || needed.who() == Who.EVERYBODY, stops, now));
                        if (what == Told.REMINDER) {
                            store.told(u, Told.NOTICE, policy, now);   // two on one day would be one too many
                        }
                    }
                }
                notifications.queueAll(out);
                return out.size();
            });
            sent = n == null ? 0 : n;
            told += sent;
        } while (batch.size() == BATCH && sent > 0);   // all told by another server meanwhile: never round and round
        return told;
    }

    private static Notice reminder(Untold u, LocalDate stops, Instant now) {
        if (u.waiting()) {
            return message(u, "SALON_NUMBER_REMINDER", now, "Your landline is waiting for our call", "We still have to call it once. If we don't "
                    + "reach you before " + DAY.format(stops) + ", new online bookings stop. To be safe, use the mobile number you sign in with for "
                    + "now. You can change it later.", "SALON_NUMBER_WAITING", stops);
        }
        return message(u, "SALON_NUMBER_REMINDER", now, "Choose your number for customers", "From " + DAY.format(stops)
                + ", your salon takes no new online bookings without it. Bookings already made stay.", "SALON_NUMBER_REMINDER", stops);
    }

    /** @param stopped it takes no bookings already; {@code stops}: from when it won't; null: not decided */
    private static Notice notice(Untold u, boolean stopped, LocalDate stops, Instant now) {
        String type = "SALON_NUMBER_NEEDED";
        if (stopped) {
            return message(u, type, now, QUESTION, "Your salon takes no new online bookings until you choose it. Bookings already made stay.",
                    "SALON_NUMBER_STOPPED", null);
        }
        if (stops == null) {
            return message(u, type, now, QUESTION, "Customers will see it on your salon's page before they book. Choose it now, it takes a "
                    + "minute.", "SALON_NUMBER_NO_DAY", null);
        }
        return message(u, type, now, QUESTION, "From " + DAY.format(stops) + ", a salon without a number takes no new online bookings. "
                + "Choose yours now, it takes a minute. Bookings already made stay.", "SALON_NUMBER_BY_DAY", stops);
    }

    private static Notice message(Untold u, String type, Instant now, String title, String body, String key, LocalDate day) {
        return new Notice(u.ownerId(), type, null, now, title, body, URL, Map.of())
                .in(key, day == null ? Map.of() : Map.of("day", new Notifications.Day(day, DAY_PATTERN)));
    }
}
