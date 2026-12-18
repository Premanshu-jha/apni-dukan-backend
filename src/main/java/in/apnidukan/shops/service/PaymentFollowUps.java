package in.apnidukan.shops.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tanvi's P8: the calls to Razorpay and Google that a webhook's (or any payment step's) transaction decides, made
 * after it commits and off the request's thread, so Razorpay gets its answer within its 5 seconds
 * (razorpay.com/docs/webhooks/best-practices): cancelling a subscription, a refund, capturing a plan change's payment,
 * updating a card's AutoPay in place, stopping a dropped Google Play purchase.
 * <p>
 * Each of these is written first in its own queue in the same transaction (razorpay_cancellations,
 * subscription_refunds_due, payment_follow_ups, salon_plan_changes' card update, play_dropped_purchases), and each is
 * idempotent there (claimed before it is sent, done once). So this is only "as soon as possible": a task this pool
 * drops (full, or the server stopping) is done by PaymentFollowUpJob's next round, every minute, with the same
 * claims. {@code app.payments.follow-ups.inline} (tests): run on the caller's thread after the commit instead.
 */
@Component
public class PaymentFollowUps implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PaymentFollowUps.class);
    static final int THREADS = 2;
    static final int WAITING = 500;

    private final ThreadPoolExecutor pool;
    private volatile boolean inline;

    public PaymentFollowUps(@Value("${app.payments.follow-ups.inline:false}") boolean inline) {
        this.inline = inline;
        AtomicInteger n = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(THREADS, THREADS, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(WAITING),
                r -> {
                    Thread t = new Thread(r, "payment-follow-up-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, (r, p) -> log.warn("Payment follow-ups are busy: one waits for the next round of the job"));
    }

    /** Tests only: run the work on the caller's thread (true) or in the background (false). */
    public void inline(boolean on) {
        this.inline = on;
    }

    /** {@code task} right after the caller's transaction commits (now, without one), in the background. */
    public void afterCommit(Runnable task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            run(task);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                run(task);
            }
        });
    }

    private void run(Runnable task) {
        Runnable safe = () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                // Left in its queue: the job's next round tries it again
                log.warn("A payment follow-up didn't finish now ({}): the job tries it again",
                        e.getClass().getSimpleName());
            }
        };
        if (inline) {
            safe.run();
        } else {
            pool.execute(safe);
        }
    }

    @Override
    public void destroy() {
        pool.shutdown();
    }
}
