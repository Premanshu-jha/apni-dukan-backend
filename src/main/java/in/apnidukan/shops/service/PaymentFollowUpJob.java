package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Tanvi's P8: every minute, on one server at a time, the payment follow-ups still waiting in their queues are done
 * (PaymentFollowUps does each at once in the background; this catches any it dropped, any that failed, and any a
 * stopped server left): Razorpay cancels (razorpay_cancellations), refunds (subscription_refunds_due), captures
 * (payment_follow_ups RAZORPAY_CAPTURE), and Google orders of dropped purchases to refund (PLAY_ORDER_REFUND, Tanvi's P4). Each is
 * claimed before it is sent, so this and the background try never send one twice.
 */
@Component
public class PaymentFollowUpJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentFollowUpJob.class);
    static final int BATCH = 50;

    private final SubscriptionService subscriptions;
    private final PlanChanges planChanges;
    private final PlaySubscriptions play;
    private final JobLeases leases;
    private final boolean enabled;

    public PaymentFollowUpJob(SubscriptionService subscriptions, PlanChanges planChanges, PlaySubscriptions play,
                              JobLeases leases, @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.subscriptions = subscriptions;
        this.planChanges = planChanges;
        this.play = play;
        this.leases = leases;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 75_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("payment-follow-ups", Duration.ofMinutes(2), this::runOnce);
        }
    }

    /** One round; returns how many it sent. Called by tests too. */
    public int runOnce() {
        int n = subscriptions.retryCancellations(BATCH) + planChanges.retryRefunds(BATCH)
                + planChanges.retryCaptures(BATCH) + play.retryOrderRefunds(BATCH);
        if (n > 0) {
            log.info("Payment follow-ups: {} sent", n);
        }
        return n;
    }
}
