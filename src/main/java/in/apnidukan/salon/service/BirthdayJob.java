package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.WhatsAppOptOuts;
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
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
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
    /** Wishes are queued from here; each goes no earlier than its salon opens that day (WalkInWhatsApp). */
    static final LocalTime WISH_AT = WalkInWhatsApp.EARLIEST;
    static final int BATCH = 200;
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);

    private final BirthdayStore birthdays;
    private final CustomerStore customers;
    private final WalkInWhatsAppStore messages;
    private final SalonFeatures features;
    private final ShopDirectory shops;
    private final WhatsAppOptOuts optOuts;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean jobs;

    public BirthdayJob(BirthdayStore birthdays, CustomerStore customers, WalkInWhatsAppStore messages,
                       SalonFeatures features, ShopDirectory shops, WhatsAppOptOuts optOuts,
                       JobLeases leases,
                       LongStatements statements, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.birthdays = birthdays;
        this.customers = customers;
        this.messages = messages;
        this.features = features;
        this.shops = shops;
        this.optOuts = optOuts;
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

    /** One round (from 08:00 to 21:00 India time); returns how many wishes it queued. Called by tests too. */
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

    /** One letter as a reader sees it: a grapheme cluster (a consonant with its vowel signs, say). */
    private static final java.util.regex.Pattern LETTER = java.util.regex.Pattern.compile("\\X");
    /** Zero-width (non-)joiners: kept inside a word (Telugu and Hindi typing uses them), dropped elsewhere. */
    private static final java.util.regex.Pattern LOOSE_JOINERS = java.util.regex.Pattern.compile(
            "(?<![\\p{L}\\p{M}])[\\u200C\\u200D]+|[\\u200C\\u200D]+(?![\\p{L}\\p{M}])");

    /**
     * The typed name as the wish may carry it (Nikhil's F2): letters (any script, with their marks, and the joiners
     * inside a word) and spaces only, no digits, links or signs, spaces collapsed, at most {@value #NAME_MAX} letters
     * as a reader counts them (Sneha's L4: cut between grapheme clusters, never inside one, and never right after a
     * virama or a joiner, so no Telugu or Hindi conjunct is split: the cut moves back a letter instead); null when
     * nothing is left (the wish then goes without a name).
     */
    static String templateName(String typed) {
        if (typed == null) {
            return null;
        }
        String kept = typed.replaceAll("[^\\p{L}\\p{M}\\s\\u200C\\u200D]", " ");
        kept = LOOSE_JOINERS.matcher(kept).replaceAll(" ").replaceAll("\\s+", " ").strip();
        kept = firstLetters(kept, NAME_MAX).strip();
        return kept.isEmpty() ? null : kept;
    }

    /** At most {@code max} grapheme clusters of {@code text}, not ending on one that joins the next (see above). */
    static String firstLetters(String text, int max) {
        java.util.regex.Matcher m = LETTER.matcher(text);
        List<Integer> ends = new ArrayList<>();
        while (m.find()) {
            ends.add(m.end());
        }
        if (ends.size() <= max) {
            return text;
        }
        int i = max - 1;
        while (i >= 0 && joinsNext(text, ends.get(i))) {
            i--;
        }
        return i < 0 ? "" : text.substring(0, ends.get(i));
    }

    /** Whether the letter ending at {@code end} joins the next one (it ends with a virama or a zero-width joiner). */
    private static boolean joinsNext(String text, int end) {
        int last = text.codePointBefore(end);
        if (last == 0x200C || last == 0x200D) {
            return true;
        }
        String name = Character.getName(last);
        return name != null && name.contains("VIRAMA");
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

    /**
     * One batch of app customers' birthdays: {looked at, wishes queued}. Each salon's wish is queued for the person's
     * number (APP_WISH), so every wish to them that day, from walk-in salons too, goes in one order and spacing; it goes
     * in the app only (WalkInWhatsApp).
     */
    private int[] appCustomers(LocalDate today, Instant now, SalonFeatures.Cache plans) {
        List<BirthdayStore.UserBirthday> due = birthdays.usersToWish(today, now.minus(Duration.ofDays(365)), BATCH);
        int queued = 0;
        for (BirthdayStore.UserBirthday b : due) {
            if (!birthdays.markWished(b.shopId(), "U" + b.userId(), today.getYear(), now)
                    || !plans.grow(b.shopId()) || b.phone() == null || !b.phone().matches("[6-9][0-9]{9}")) {
                continue;
            }
            if (messages.queue(UUID.randomUUID(), b.shopId(), b.phone(), "APP_WISH", null,
                    b.language() == null ? "en" : b.language(), List.of(b.salonName() == null ? "" : b.salonName()),
                    now, now)) {
                queued++;
            }
        }
        return new int[] {due.size(), queued};
    }
}
