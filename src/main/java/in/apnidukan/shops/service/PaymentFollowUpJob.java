package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.shops.repo.PaymentFollowUpStore;
import in.apnidukan.shops.repo.PlayReportStore;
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
import java.time.ZoneId;

/**
 * Tanvi's P8: every minute, on one server at a time, the payment follow-ups still waiting in their queues are done
 * (PaymentFollowUps does each at once in the background; this catches any it dropped, any that failed, and any a
 * stopped server left): Razorpay cancels (razorpay_cancellations), refunds (subscription_refunds_due), captures
 * (payment_follow_ups RAZORPAY_CAPTURE), and Google orders of dropped purchases to refund (PLAY_ORDER_REFUND, Tanvi's P4). Each is
 * claimed before it is sent, so this and the background try never send one twice. At night (3 AM India time,
 * Siddharth's G4) the rows of both queues finished more than {@link #KEEP} ago are deleted (payment_follow_ups DONE,
 * play_external_refunds DONE or REFUSED), {@link #PURGE_BATCH} a transaction; FAILED ones stay (done by hand).
 */
@Component
public class PaymentFollowUpJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentFollowUpJob.class);
    static final int BATCH = 50;
    /**
     * Siddharth's G1, Nikhil's F3: payment_follow_ups claimed a round, per kind. Each row may wait up to its HTTP
     * timeouts: a capture 3 s to connect + 8 s to answer at Razorpay, twice when a refusal is checked (22 s); a
     * Google refund 5 + 10 s, and its token fetch as long (30 s). 8 x 30 s = 4 minutes, inside the 5 minutes after
     * which a claim counts as stale (PaymentFollowUpStore.STALE_CLAIM) and another round could take it.
     */
    static final int QUEUE_BATCH = 8;
    /**
     * Imran's F6: the round's lease, longer than a round can take at the worst timeouts (captures and order refunds
     * at 8 x 30 s each, plus the cancels and refunds), so a second server never starts one alongside it.
     */
    public static final Duration LEASE = Duration.ofMinutes(10);

    /** Finished rows are kept this long (G4). */
    static final Duration KEEP = Duration.ofDays(90);
    static final int PURGE_BATCH = 5_000;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final SubscriptionService subscriptions;
    private final PlanChanges planChanges;
    private final PlaySubscriptions play;
    private final PaymentFollowUpStore queue;
    private final PlayReportStore reports;
    private final LongStatements statements;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;
    /** The India day of the last night's delete on this server. */
    private volatile LocalDate purgedOn;

    public PaymentFollowUpJob(SubscriptionService subscriptions, PlanChanges planChanges, PlaySubscriptions play,
                              PaymentFollowUpStore queue, PlayReportStore reports, LongStatements statements,
                              JobLeases leases, Clock clock, @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.subscriptions = subscriptions;
        this.planChanges = planChanges;
        this.play = play;
        this.queue = queue;
        this.reports = reports;
        this.statements = statements;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 75_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("payment-follow-ups", LEASE, this::runOnce);
        }
    }

    /** Siddharth's J4: refunds the nightly backstop reads at Razorpay a page at a time. */
    static final int BACKSTOP_BATCH = 50;

    /**
     * J4: each night (4:40 AM India time, after the purge's hour), the refunds taken as done in the last 14 days are
     * checked at Razorpay (PlanChanges.recheckRefunded), on one server at a time (its own lease).
     */
    @Scheduled(cron = "0 40 4 * * *", zone = "Asia/Kolkata")
    public void nightlyRefundBackstop() {
        if (enabled) {
            leases.runExclusively("refund-backstop", LEASE, () -> planChanges.recheckRefunded(BACKSTOP_BATCH));
        }
    }

    /** One round; returns how many it sent. Called by tests too. */
    public int runOnce() {
        int n = subscriptions.retryCancellations(BATCH) + planChanges.retryRefunds(BATCH)
                + planChanges.retryCaptures(QUEUE_BATCH) + play.retryOrderRefunds(QUEUE_BATCH);
        if (n > 0) {
            log.info("Payment follow-ups: {} sent", n);
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, INDIA);
        if (LocalTime.ofInstant(now, INDIA).getHour() == 3 && !today.equals(purgedOn)) {
            purge(now);
            purgedOn = today;
        }
        return n;
    }

    /** G4: both queues' rows finished before {@code now} less {@link #KEEP}; returns how many went. Tests call it. */
    public int purge(Instant now) {
        Instant before = now.minus(KEEP);
        int gone = 0;
        int batch;
        do {
            batch = statements.run(() -> queue.forgetDone(before, PURGE_BATCH));
            gone += batch;
        } while (batch == PURGE_BATCH);
        do {
            batch = statements.run(() -> reports.forgetReportedRefunds(before, PURGE_BATCH));
            gone += batch;
        } while (batch == PURGE_BATCH);
        if (gone > 0) {
            log.info("Payment follow-ups: {} finished rows over {} days old deleted", gone, KEEP.toDays());
        }
        return gone;
    }
}
