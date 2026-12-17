package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.WhatsAppOptOuts;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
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
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Birthday wishes (Grow and Pro), from 10:00 India time on the day (a birthday on 29 February is wished on the 28th in
 * other years), once per salon, person and year (birthday_sent; two servers or a rerun never wish twice):
 * <ul>
 *   <li>a walk-in with a birthday and a yes under the current words: T3 on WhatsApp (queued; WalkInWhatsApp checks the
 *       STOP list, the plan and the cap again when it goes);</li>
 *   <li>an app customer with a birthday who completed a visit at the salon in the last 12 months: a message in the
 *       customer app from each such Grow or Pro salon (never on WhatsApp, never SMS).</li>
 * </ul>
 * A plain wish: no offer and no discount. A closed day or holiday doesn't stop it (a wish, not a booking).
 */
@Component
public class BirthdayJob {

    private static final Logger log = LoggerFactory.getLogger(BirthdayJob.class);

    static final String APP_TYPE = "BOOKING_BIRTHDAY";
    static final LocalTime WISH_AT = LocalTime.of(10, 0);
    static final int BATCH = 200;
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);

    private final BirthdayStore birthdays;
    private final CustomerStore customers;
    private final WalkInWhatsAppStore messages;
    private final SalonFeatures features;
    private final ShopDirectory shops;
    private final WhatsAppOptOuts optOuts;
    private final Notifications notifications;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean jobs;

    public BirthdayJob(BirthdayStore birthdays, CustomerStore customers, WalkInWhatsAppStore messages,
                       SalonFeatures features, ShopDirectory shops, WhatsAppOptOuts optOuts,
                       Notifications notifications, JobLeases leases,
                       LongStatements statements, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.birthdays = birthdays;
        this.customers = customers;
        this.messages = messages;
        this.features = features;
        this.shops = shops;
        this.optOuts = optOuts;
        this.notifications = notifications;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("birthdays", MAX_ROUND, this::runOnce);
        }
    }

    /** One round (from 10:00 to 21:00 India time); returns how many wishes it queued. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalTime t = LocalTime.ofInstant(now, SalonTime.ZONE);
        if (t.isBefore(WISH_AT) || !t.isBefore(WalkInWhatsApp.UNTIL)) {
            return 0;
        }
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        SalonFeatures.Cache plans = features.cache();
        int queued = 0;
        int[] round;
        do {
            round = statements.run(() -> walkIns(today, now, plans));
            queued += round[1];
        } while (round[0] == BATCH);
        do {
            round = statements.run(() -> appCustomers(today, now, plans));
            queued += round[1];
        } while (round[0] == BATCH);
        if (queued > 0) {
            log.info("Queued {} birthday wishes", queued);
        }
        return queued;
    }

    /** A name in a wish is at most this long. */
    static final int NAME_MAX = 30;

    /**
     * The typed name as the wish may carry it (Nikhil's F2): letters (any script, with their marks) and spaces only,
     * no digits, links or signs, spaces collapsed, at most {@value #NAME_MAX} characters; null when nothing is left
     * (the wish then goes without a name).
     */
    static String templateName(String typed) {
        if (typed == null) {
            return null;
        }
        String kept = typed.replaceAll("[^\\p{L}\\p{M}\\s]", " ").replaceAll("\\s+", " ").strip();
        if (kept.length() > NAME_MAX) {
            kept = kept.substring(0, NAME_MAX).strip();
        }
        return kept.isEmpty() ? null : kept;
    }

    /** One batch of walk-ins' birthdays: {looked at, wishes queued}. */
    private int[] walkIns(LocalDate today, Instant now, SalonFeatures.Cache plans) {
        List<BirthdayStore.WalkInBirthday> due = birthdays.walkInsToWish(today, BATCH);
        int queued = 0;
        for (BirthdayStore.WalkInBirthday b : due) {
            // Marked first, whatever happens next: one decision per salon, number and year
            if (!birthdays.markWished(b.shopId(), "P" + b.phone(), today.getYear(), now)) {
                continue;
            }
            Optional<CustomerStore.WhatsAppYes> yes = customers.whatsAppYesOf(b.shopId(), b.phone());
            if (!plans.grow(b.shopId()) || yes.isEmpty() || !yes.get().birthdays() || optOuts.stopped(b.phone())
                    || !customers.completedWalkIn(b.shopId(), b.phone())) {
                continue;   // only a number that really came to this salon is wished (Nikhil's F2)
            }
            String salon = shops.find(b.shopId()).map(ShopDirectory.ShopCard::name).orElse("");
            String name = templateName(customers.walkInName(b.shopId(), b.phone()));
            List<String> values = name == null ? List.of(salon) : List.of(name, salon);
            if (messages.queue(UUID.randomUUID(), b.shopId(), b.phone(), "BIRTHDAY", null, yes.get().language(),
                    values, now, now)) {
                queued++;
            }
        }
        return new int[] {due.size(), queued};
    }

    /** One batch of app customers' birthdays: {looked at, wishes queued}. */
    private int[] appCustomers(LocalDate today, Instant now, SalonFeatures.Cache plans) {
        List<BirthdayStore.UserBirthday> due = birthdays.usersToWish(today, now.minus(Duration.ofDays(365)), BATCH);
        List<Notice> out = new ArrayList<>();
        for (BirthdayStore.UserBirthday b : due) {
            if (!birthdays.markWished(b.shopId(), "U" + b.userId(), today.getYear(), now)
                    || !plans.grow(b.shopId())) {
                continue;
            }
            out.add(new Notice(b.userId(), APP_TYPE, b.shopId(), now, "Happy birthday!",
                    "Wishes from " + b.salonName() + ", on Clozest.", "/salons/" + b.shopId(), Map.of())
                    .in(APP_TYPE, Map.of("salon", b.salonName() == null ? "" : b.salonName())));
        }
        if (!out.isEmpty()) {
            notifications.queueAll(out);
        }
        return new int[] {due.size(), out.size()};
    }
}
