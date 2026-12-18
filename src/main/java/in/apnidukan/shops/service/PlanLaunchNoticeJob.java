package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.shops.repo.PlanLaunchStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The one-time notice to the salons that existed before this release about the three plans (Pooja's F5, the
 * backend's G2): "New plans. Clozest now has three plans…", with the release date ({@code app.plans.release-date},
 * RELEASE_DATE, default 2026-12-17, written as the other subscription notices write days: "17 Dec 2026", the month in
 * the reader's language). To the owner, in the app and as a push (as the other subscription notices), opening the
 * Terms page.
 *
 * <p>Once only: each salon's row in plan_launch_notices is written in the same transaction as its notice, and a
 * second insert writes nothing (so neither a second server nor a restart sends it again). Every 10 minutes from start,
 * 200 salons a transaction, one server at a time (JobLeases), only from 9 AM to 9 PM India time (no messages at night,
 * as the subscription notices). Salons created after the release (release_marks, V230) are never told, and nobody is
 * told before the trials were counted from the release (subscription_enforcement: written by the first server with
 * payments set up; PlanLaunchStore.due), nor a salon whose free trial isn't in effect (the notice promises Pro).
 */
@Component
public class PlanLaunchNoticeJob {

    private static final Logger log = LoggerFactory.getLogger(PlanLaunchNoticeJob.class);

    /** The notice's type (notification_jobs.type: at most 30 characters). */
    public static final String TYPE = "SUBSCRIPTION_NEW_PLANS";
    /** "[read them]" opens the Terms page; the refund and privacy pages are linked from it. */
    static final String URL = "/terms";
    static final int BATCH = 200;
    static final String DEFAULT_RELEASE_DATE = "2026-12-17";
    private static final LocalTime FROM = LocalTime.of(9, 0);
    private static final LocalTime UNTIL = LocalTime.of(21, 0);
    private static final String DAY_PATTERN = "d MMM yyyy";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern(DAY_PATTERN, Locale.ENGLISH);

    private final PlanLaunchStore store;
    private final SubscriptionService subscriptions;
    private final JobLeases leases;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final LocalDate releaseDate;

    public PlanLaunchNoticeJob(PlanLaunchStore store, SubscriptionService subscriptions, JobLeases leases,
                               PlatformTransactionManager transactionManager, Clock clock,
                               @Value("${app.jobs.enabled:true}") boolean enabled,
                               @Value("${app.plans.release-date:" + DEFAULT_RELEASE_DATE + "}") String releaseDate) {
        this.store = store;
        this.subscriptions = subscriptions;
        this.leases = leases;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.enabled = enabled;
        this.releaseDate = parse(releaseDate);
    }

    /** RELEASE_DATE as YYYY-MM-DD; anything else falls back to the default (logged), never thrown here. */
    private static LocalDate parse(String value) {
        if (value == null) {
            return LocalDate.parse(DEFAULT_RELEASE_DATE);
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            log.error("RELEASE_DATE '{}' isn't a YYYY-MM-DD date: the plans notice says {}", value,
                    DEFAULT_RELEASE_DATE);
            return LocalDate.parse(DEFAULT_RELEASE_DATE);
        }
    }

    @Scheduled(fixedDelay = 600_000, initialDelay = 240_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("plan-launch-notice", Duration.ofMinutes(10), this::runOnce);
        }
    }

    /** One round, in batches until none is left; returns how many salons were told. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        LocalTime time = LocalTime.ofInstant(now, SubscriptionService.INDIA);
        if (time.isBefore(FROM) || !time.isBefore(UNTIL)) {
            return 0;
        }
        int told = 0;
        List<UUID> batch;
        do {
            batch = store.due(now, BATCH);
            List<UUID> these = batch;
            Integer sent = transactions.execute(s -> {
                int n = 0;
                for (UUID shopId : these) {
                    if (store.markSent(shopId, now)) {
                        tell(shopId, now);
                        n++;
                    }
                }
                return n;
            });
            int done = sent == null ? 0 : sent;
            told += done;
            if (done == 0) {
                break;   // a batch all told meanwhile by another server: stop, never loop
            }
        } while (batch.size() == BATCH);
        if (told > 0) {
            log.info("Plans notice: {} salons told", told);
        }
        return told;
    }

    private void tell(UUID shopId, Instant now) {
        String day = DAY.format(releaseDate);
        subscriptions.tell(shopId, TYPE, URL, "New plans",
                "Clozest now has three plans: Clozest Start ₹499, Clozest Grow ₹999 and Clozest Pro ₹1,999 a month. "
                        + "Your salon has everything in Clozest Pro, at no extra cost, for at least 30 days from "
                        + day + ", with up to 150 WhatsApp messages a month. See what each plan gives and pick yours in Subscription before then. "
                        + "Our terms, refund policy and privacy policy changed on " + day + ": read them.",
                now, Notifications.Text.of(TYPE, Map.of("day", new Notifications.Day(releaseDate, DAY_PATTERN))));
    }
}
