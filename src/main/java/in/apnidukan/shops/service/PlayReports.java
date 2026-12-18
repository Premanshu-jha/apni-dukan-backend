package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.shops.repo.PlayReportStore;
import in.apnidukan.shops.repo.SubscriptionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Razorpay payments made from the Play Store app, reported to Google (user choice billing: Google charges its reduced
 * fee on them, and must hear of each within 24 hours).
 * <ul>
 *   <li>{@link #recordFromApp}, from Razorpay's webhook (subscription.charged) in its transaction: for a
 *       subscription the app opened (it has Google's externalTransactionToken), each charge is queued once
 *       (play_external_transactions). The first charge (at once: the app offers paying only once the salon's free or
 *       paid time is over) is the first transaction, "s-&lt;subscription&gt;", with the token; each later one is
 *       "p-&lt;payment&gt;", naming the first.</li>
 *   <li>{@link #runOnce}, every minute (on any server: each round claims its own rows): sends what is due, the first
 *       before the charges that name it; Google's 409 (it has it already) counts as done; a refusal that won't change
 *       is kept as REFUSED and logged as an ERROR (Google offers no form for it: the cause is fixed and the report sent again, Admin > Payments > By hand), and so are the charges naming a
 *       refused first (Google can't take them either); a refused first also takes the app's billing off the salon (its
 *       token cleared), so no later charge is queued against it; anything else is tried again after 1, 2, 4 ...
 *       minutes (at most an hour apart). A round stops after {@link #ROUND} so it never runs into the next. Reports still waiting
 *       after 20 hours are logged as an ERROR. Google is asked outside any database transaction.</li>
 * </ul>
 * Payments made on the website are never reported: the token exists only for subscriptions the app opened.
 */
@Component
public class PlayReports {

    private static final Logger log = LoggerFactory.getLogger(PlayReports.class);
    static final int BATCH = 50;
    static final Duration MAX_WAIT = Duration.ofHours(1);
    /**
     * Siddharth's G3: a refund report Google hasn't answered after this many tries (about a day: 1, 2, 4 ... minutes,
     * then hourly) is FAILED, with an ERROR: reported by hand. Waiting for the payment's own report isn't a try.
     */
    public static final int MAX_REFUND_ATTEMPTS = 30;
    /** Neha's R3: a refund report waits at most this long for its payment's own report, then FAILED (by hand). */
    public static final Duration MAX_REFUND_WAIT = Duration.ofHours(24);
    static final Duration LATE = Duration.ofHours(20);
    /** A round's time; its claimed rows wait {@link #CLAIM} before another round may take them. */
    static final Duration ROUND = Duration.ofMinutes(3);
    static final Duration CLAIM = Duration.ofMinutes(10);

    private final PlayReportStore reports;
    private final SubscriptionStore subscriptions;
    private final in.apnidukan.shops.repo.PlanChangeStore changes;
    private final GooglePlay googlePlay;
    private final JobLeases leases;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;

    public PlayReports(PlayReportStore reports, SubscriptionStore subscriptions, GooglePlay googlePlay,
                       JobLeases leases, org.springframework.transaction.PlatformTransactionManager transactions,
                       Clock clock, @Value("${app.jobs.enabled:true}") boolean enabled,
                       in.apnidukan.shops.repo.PlanChangeStore changes) {
        this.changes = changes;
        this.reports = reports;
        this.subscriptions = subscriptions;
        this.googlePlay = googlePlay;
        this.leases = leases;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(transactions);
        this.clock = clock;
        this.enabled = enabled;
    }

    /**
     * Razorpay charged subscription {@code subscriptionId} (payment {@code paymentId}): if the app opened it, queue
     * its report. In the webhook's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordFromApp(UUID shopId, String subscriptionId, String paymentId, long amountPaise, Instant at,
                              Instant now) {
        Optional<String> token = subscriptions.appBillingToken(subscriptionId);
        if (token.isEmpty() || paymentId == null || paymentId.isBlank()) {
            return;   // the website's: not Google's business
        }
        String state = subscriptions.pincode(shopId).flatMap(PincodeStates::of).orElse(null);
        if (state == null) {
            // Deepak's 2: kept (NO_STATE), on the By hand list: fix the PIN code, then send it again
            log.error("Salon {} has a PIN code with no known state: its in-app payment's report waits; fix the salon's "
                    + "PIN code and send the report again (developer: Admin > Payments > By hand)", shopId);
        }
        int amount = (int) Math.max(0, Math.min(amountPaise, Integer.MAX_VALUE));
        Optional<String> initial = initialFor(shopId, subscriptionId, token.get());
        if (initial.isEmpty()) {
            // Its first charge with this token: the first transaction, with Google's token. A card changed in place
            // in the app already has its own "s-" (with the old token): this one gets its own id
            String id = reports.ownFirst(subscriptionId).isEmpty() ? "s-" + subscriptionId : "d-" + paymentId;
            reports.queue(id, paymentId, shopId, subscriptionId, null, token.get(), amount, at, state, now);
        } else {
            // Its first charge again (a replayed webhook) adds nothing: one report per payment
            reports.queue("p-" + paymentId, paymentId, shopId, subscriptionId, initial.get(), null, amount, at, state,
                    now);
        }
    }

    /**
     * The first report the subscription's payments name (Google's originalExternalTransactionId), if it was made yet:
     * for a subscription carrying a plan change's token (a promoted one, or a card changed in place in the app), the
     * salon's first report with that token (the change's "d-" when its difference was paid); for any other, its own
     * "s-" only (never a "d-" of a change dropped unfinished, kept under the same subscription). Empty for a
     * subscription the app didn't open.
     */
    public Optional<String> initialFor(UUID shopId, String subscriptionId) {
        return subscriptions.appBillingToken(subscriptionId).flatMap(t -> initialFor(shopId, subscriptionId, t));
    }

    private Optional<String> initialFor(UUID shopId, String subscriptionId, String token) {
        if (changes.promoted(subscriptionId) || changes.cardChangedWithToken(shopId, token)) {
            return reports.initialOfToken(shopId, token);
        }
        return reports.ownFirst(subscriptionId);
    }

    /**
     * A plan change's difference paid with Razorpay inside the Play Store app (user choice billing): reported to
     * Google as a new purchase with the token Google gave the app for this upgrade (Google: report an upgrade "sending
     * the externalTransactionToken that was provided to the app for the upgrade or downgrade transaction", with a new
     * external transaction id), so the new AutoPay's charges name it. In the payment's transaction; the same payment
     * again adds nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordChangeFromApp(UUID shopId, String subscriptionId, String token, String paymentId,
                                    long amountPaise, Instant at, Instant now) {
        if (token == null || paymentId == null || paymentId.isBlank() || subscriptionId == null) {
            return;
        }
        String state = subscriptions.pincode(shopId).flatMap(PincodeStates::of).orElse(null);
        if (state == null) {
            // Deepak's 2: kept (NO_STATE), on the By hand list: fix the PIN code, then send it again
            log.error("Salon {} has a PIN code with no known state: its in-app payment's report waits; fix the salon's "
                    + "PIN code and send the report again (developer: Admin > Payments > By hand)", shopId);
        }
        int amount = (int) Math.max(0, Math.min(amountPaise, Integer.MAX_VALUE));
        reports.queue("d-" + paymentId, paymentId, shopId, subscriptionId, null, token, amount, at, state, now);
    }

    /**
     * Tanvi's P2: Razorpay refunded (part of) a payment from the app that is reported to Google: queued for
     * externaltransactions.refundexternaltransaction, in the caller's transaction. {@code refundId}: Razorpay's refund
     * (null: our own full refund). A refund of the whole reported amount is one full refund per payment, whichever
     * path tells of it first (our refund job, or refund.processed); a part refund is its own, by Razorpay's refund id.
     * Nothing for a payment never reported (the website's).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRefund(String paymentId, String refundId, long amountPaise, Instant at, Instant now) {
        if (paymentId == null || amountPaise <= 0) {
            return;
        }
        reports.forPayment(paymentId).ifPresent(r -> {
            boolean full = amountPaise >= r.amountPaise();
            if (!full && refundId == null) {
                return;   // only Razorpay's own word names a part refund
            }
            int amount = (int) Math.min(amountPaise, Integer.MAX_VALUE);
            reports.queueRefund(full ? "r-" + paymentId : "r-" + refundId, r.id(), paymentId, r.shopId(), amount,
                    full, at, now);
        });
    }

    /**
     * Tanvi's P6: a plan change made through Google's choice screen in the Play Store app is a new purchase at Google
     * from the moment it is approved (its new subscription promoted, or a card's AutoPay changed in place), not weeks
     * later at its first charge: its first transaction is reported now, for ₹0, with the change's token ("z-" + the
     * change). Nothing when that token was reported already (an upgrade's difference, "d-": Google takes each token
     * once). In the caller's transaction; the same change again adds nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordChangeStart(UUID shopId, UUID changeId, String subscriptionId, String token, Instant now) {
        if (token == null || subscriptionId == null || reports.tokenReported(token)) {
            return;
        }
        String state = subscriptions.pincode(shopId).flatMap(PincodeStates::of).orElse(null);
        if (state == null) {
            log.error("Salon {} has a PIN code with no known state: its in-app plan change's report waits; fix the "
                    + "salon's PIN code and send the report again (developer: Admin > Payments > By hand)", shopId);
        }
        reports.queue("z-" + changeId, "z-" + changeId, shopId, subscriptionId, null, token, 0, now, state, now);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void scheduled() {
        if (enabled && googlePlay.configured()) {
            leases.runExclusively("play-reports", CLAIM, this::runOnce);
        }
    }

    /** One round; returns how many Google accepted (reports and refunds). Called by tests too. */
    public int runOnce() {
        int done = reportRound();
        return done + refundRound();
    }

    /**
     * Tanvi's P2: the refunds due, each once Google has the transaction it refunds (DONE); one whose transaction Google
     * refused can't be reported either (an ERROR, by hand); one whose transaction still waits waits too.
     */
    private int refundRound() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<PlayReportStore.RefundPending> due = transactions.execute(s -> reports.claimRefunds(now,
                now.plus(CLAIM), BATCH));
        int done = 0;
        for (PlayReportStore.RefundPending r : due == null ? List.<PlayReportStore.RefundPending>of() : due) {
            String of = transactions.execute(s -> reports.initialStatus(r.transactionId()).orElse("REFUSED"));
            if ("REFUSED".equals(of)) {
                transactions.executeWithoutResult(s -> reports.refundFinished(r.id(), "REFUSED", clock.instant()));
                log.error("Refund report {} is of an in-app payment Google refused: fix the cause and send the "
                        + "payment's report again, then this one (developer: Admin > Payments > By hand)", r.id());
                continue;
            }
            if (!"DONE".equals(of)) {
                // Waiting for the payment's own report: not a try (G3), but not for ever (R3): after a day, by hand
                if (!now.isBefore(r.createdAt().plus(MAX_REFUND_WAIT))) {
                    if (Boolean.TRUE.equals(transactions.execute(s -> reports.refundGivenUp(r.id())))) {
                        log.error("Refund report {} waited {} hours for its payment's own report ({}): fix the cause "
                                + "and send both again (developer: Admin > Payments > By hand)", r.id(), MAX_REFUND_WAIT.toHours(), r.transactionId());
                    }
                    continue;
                }
                transactions.executeWithoutResult(s -> reports.refundWait(r.id(), now.plus(Duration.ofMinutes(1))));
                continue;
            }
            GooglePlay.Reported answer = googlePlay.refundExternal(r.transactionId(), r.id(), r.amountPaise(),
                    r.full(), r.refundTime());
            Instant after = clock.instant();
            switch (answer) {
                case DONE -> {
                    transactions.executeWithoutResult(s -> reports.refundFinished(r.id(), "DONE", after));
                    done++;
                }
                case REFUSED -> {
                    transactions.executeWithoutResult(s -> reports.refundFinished(r.id(), "REFUSED", after));
                    log.error("Google refused refund report {}: fix the cause and send it again (developer: Admin > "
                            + "Payments > By hand)", r.id());
                }
                default -> {
                    long minutes = Math.min(MAX_WAIT.toMinutes(), 1L << Math.min(r.attempts(), 6));
                    if (Boolean.TRUE.equals(transactions.execute(s -> reports.refundRetry(r.id(),
                            after.plus(Duration.ofMinutes(minutes)), MAX_REFUND_ATTEMPTS)))) {
                        log.error("Google didn't take refund report {} after {} tries: fix the cause and send it "
                                + "again (developer: Admin > Payments > By hand)", r.id(), MAX_REFUND_ATTEMPTS);
                    }
                }
            }
        }
        return done;
    }

    private int reportRound() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        long stopAt = System.nanoTime() + ROUND.toNanos();
        List<PlayReportStore.Pending> due = transactions.execute(s -> reports.claimDue(now, now.plus(CLAIM), BATCH));
        int done = 0;
        for (PlayReportStore.Pending p : due == null ? List.<PlayReportStore.Pending>of() : due) {
            if (System.nanoTime() - stopAt > 0) {
                // Out of time: the rest wait for their claim to run out (CLAIM), then go in a later round
                break;
            }
            if (p.initialId() != null) {
                String first = transactions.execute(s -> reports.initialStatus(p.initialId()).orElse("REFUSED"));
                if ("REFUSED".equals(first)) {
                    transactions.executeWithoutResult(s -> reports.refused(p.id(), clock.instant()));
                    log.error("In-app payment report {} names a first one Google refused: fix the cause and send "
                            + "both again (developer: Admin > Payments > By hand)", p.id());
                    continue;
                }
                if (!"DONE".equals(first)) {
                    transactions.executeWithoutResult(s -> reports.retry(p.id(), now.plus(Duration.ofMinutes(1))));
                    continue;   // Google needs the first one first
                }
            }
            GooglePlay.Reported answer = googlePlay.reportExternal(new GooglePlay.ExternalTransaction(p.id(),
                    p.amountPaise(), p.transactionTime(), p.token(), p.initialId(), p.taxState()));
            Instant after = clock.instant();
            switch (answer) {
                case DONE -> {
                    transactions.executeWithoutResult(s -> reports.done(p.id(), after));
                    done++;
                }
                case REFUSED -> {
                    transactions.executeWithoutResult(s -> {
                        reports.refused(p.id(), after);
                        if (p.initialId() == null) {
                            // A first ("s-" or "d-") refused: its token is no good, so the salon's subscription is no
                            // longer the app's, and its later charges aren't queued against a refused first
                            subscriptions.forgetAppBilling(p.shopId(), p.token(), after);
                            changes.forgetAppToken(p.shopId(), p.token());
                        }
                    });
                    log.error("Google refused in-app payment report {}: fix the cause and send it again (developer: "
                            + "Admin > Payments > By hand)", p.id());
                }
                default -> {
                    long minutes = Math.min(MAX_WAIT.toMinutes(), 1L << Math.min(p.attempts(), 6));
                    Instant next = after.plus(Duration.ofMinutes(minutes));
                    transactions.executeWithoutResult(s -> reports.retry(p.id(), next));
                }
            }
        }
        Integer late = transactions.execute(s -> reports.waitingOlderThan(now.minus(LATE)));
        if (late != null && late > 0) {
            log.error("{} in-app payment reports to Google are over 20 hours old (Google wants them within 24)", late);
        }
        return done;
    }
}
