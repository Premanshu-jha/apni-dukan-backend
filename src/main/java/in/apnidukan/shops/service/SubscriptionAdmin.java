package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.repo.PlanChangeStore;
import in.apnidukan.shops.repo.ShopReviewStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Super admins' payment tools on the admin website (each logged on the salon's timeline):
 * <ul>
 *   <li>stop a salon's AutoPay (Razorpay and Google Play), as when it closes: paid time stays, nothing more is
 *       charged; the owner can set it up again;</li>
 *   <li>check a salon's payment again: read its paid invoices back from Razorpay and apply a charge whose webhook was
 *       lost (SubscriptionService.checkPayments);</li>
 *   <li>the refunds that don't go through (Razorpay failed one, or it was tried 3 times: an ERROR each try from then),
 *       their count for the menu's alert, and settling one paid back by hand.</li>
 * </ul>
 */
@Service
public class SubscriptionAdmin {

    /** Failing refunds listed at most (newest first). */
    static final int LIST_MAX = 200;

    /** A refund that isn't going through, as the admin list shows it. */
    public record FailingRefund(String paymentId, UUID shopId, String shopName, long amountPaise, String reason,
                                int attempts, int failures, Instant createdAt, Instant lastTriedAt) {
    }

    /** The menu's alert: how many refunds aren't going through. */
    public record Waiting(long failingRefunds, long cancelsStuck) {
    }

    private final ShopAssignments assignments;
    private final SubscriptionService subscriptions;
    private final PlanChangeStore changes;
    private final ShopReviewStore review;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final RazorpayGateway razorpay;
    private final in.apnidukan.shops.repo.PaymentLedger ledger;
    private final in.apnidukan.shops.repo.SubscriptionStore subscriptionStore;
    private final in.apnidukan.common.notify.SecurityAlerts alerts;

    public SubscriptionAdmin(ShopAssignments assignments, SubscriptionService subscriptions, PlanChangeStore changes,
                             ShopReviewStore review, PlatformTransactionManager transactions, Clock clock,
                             RazorpayGateway razorpay, in.apnidukan.shops.repo.PaymentLedger ledger,
                             in.apnidukan.shops.repo.SubscriptionStore subscriptionStore,
                             in.apnidukan.common.notify.SecurityAlerts alerts) {
        this.alerts = alerts;
        this.subscriptionStore = subscriptionStore;
        this.razorpay = razorpay;
        this.ledger = ledger;
        this.assignments = assignments;
        this.subscriptions = subscriptions;
        this.changes = changes;
        this.review = review;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /**
     * Stops the salon's AutoPay ({@code reason}: why, for the timeline, 3 to 300 characters). 409
     * SUBSCRIPTION_NOT_STARTED; 409 NO_AUTOPAY when there is none to stop. Razorpay is asked right after the commit
     * (and again by SubscriptionNoticeJob until it confirms). Answers the subscription after.
     */
    public SubscriptionService.View stopAutoPay(UUID adminId, UUID shopId, String reason) {
        assignments.requireSuperAdmin(adminId);
        String why = reason(reason);
        transactions.executeWithoutResult(s -> {
            if (subscriptions.forAdmin(shopId).state().equals("NONE")) {
                throw new ApiException(HttpStatus.CONFLICT, "SUBSCRIPTION_NOT_STARTED",
                        "This salon's subscription hasn't started yet.");
            }
            if (!subscriptions.stopAutoPay(shopId)) {
                throw new ApiException(HttpStatus.CONFLICT, "NO_AUTOPAY", "This salon has no AutoPay to stop.");
            }
            review.addEvent(shopId, clock.instant(), adminId, true, ShopEventType.NOTE, null,
                    "AutoPay stopped by a super admin: " + why, List.of());
            subscriptions.tellStoppedByClozest(shopId, clock.instant());   // Deepak's 4: the owner is told in the app
        });
        return subscriptions.forAdmin(shopId);
    }

    /**
     * Reads the salon's payments back from Razorpay and applies a charge whose webhook was lost. Logged with what it
     * found.
     */
    public SubscriptionService.PaymentCheck checkPayment(UUID adminId, UUID shopId) {
        assignments.requireSuperAdmin(adminId);
        SubscriptionService.PaymentCheck check = subscriptions.checkPayments(shopId);
        String found = check.applied().isEmpty() ? "nothing missed"
                : check.applied().size() + " applied (" + String.join(", ", check.applied().stream()
                        .map(a -> a.paymentId() + ": " + a.result()).toList()) + ")";
        String note = "Payment checked again with Razorpay by a super admin: " + check.paidInvoices()
                + " paid invoices, " + found;
        transactions.executeWithoutResult(s -> review.addEvent(shopId, clock.instant(), adminId, true,
                ShopEventType.NOTE, null, note.length() <= 500 ? note : note.substring(0, 500), List.of()));
        return check;
    }

    /** The refunds that aren't going through, newest first. */
    public List<FailingRefund> failingRefunds(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        return transactions.execute(s -> changes.failing(PlanChanges.REFUND_ALERT_TRIES, LIST_MAX)).stream()
                .map(f -> new FailingRefund(f.paymentId(), f.shopId(), f.shopName(), f.amountPaise(), f.reason(),
                        f.attempts(), f.failures(), f.createdAt(), f.triedAt())).toList();
    }

    /** Deepak's 2: the digest goes at most this often while anything waits. */
    static final java.time.Duration DIGEST_EVERY = java.time.Duration.ofHours(6);

    /**
     * Deepak's 2 (SubscriptionNoticeJob, hourly): while refunds don't go through or AutoPay cancels aren't confirmed,
     * the super admins are emailed how many, at most once every 6 hours, pointing to More → Payments. No phone, email
     * or id in it. Returns whether it went.
     */
    public boolean digestIfWaiting() {
        Instant now = clock.instant();
        Long refunds = transactions.execute(s -> changes.failingCount(PlanChanges.REFUND_ALERT_TRIES));
        Long cancels = transactions.execute(s -> subscriptionStore.cancelsStuck(SubscriptionService.CANCEL_ALERT_TRIES,
                now.minus(SubscriptionService.CANCEL_ALERT_AFTER)));
        long r = refunds == null ? 0 : refunds;
        long c = cancels == null ? 0 : cancels;
        if (r == 0 && c == 0) {
            return false;
        }
        if (!Boolean.TRUE.equals(transactions.execute(s -> subscriptionStore.claimDigest("PAYMENTS", now,
                now.minus(DIGEST_EVERY))))) {
            return false;
        }
        alerts.send(in.apnidukan.common.notify.SecurityAlerts.Kind.PAYMENTS_WAITING, "payments need a look",
                "As of " + alerts.now() + ":\n\n"
                        + r + (r == 1 ? " refund isn't" : " refunds aren't") + " going through.\n"
                        + c + (c == 1 ? " AutoPay cancel isn't" : " AutoPay cancels aren't")
                        + " confirmed by Razorpay yet (it may still charge).\n\n"
                        + "See More → Payments on the admin website. This email comes at most every 6 hours while "
                        + "anything waits.");
        return true;
    }

    /** The menu's alert (super admins). */
    public Waiting waiting(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        Long n = transactions.execute(s -> changes.failingCount(PlanChanges.REFUND_ALERT_TRIES));
        Instant now = clock.instant();
        Long stuck = transactions.execute(s -> subscriptionStore.cancelsStuck(SubscriptionService.CANCEL_ALERT_TRIES,
                now.minus(SubscriptionService.CANCEL_ALERT_AFTER)));
        return new Waiting(n == null ? 0 : n, stuck == null ? 0 : stuck);
    }

    /**
     * A failing refund was paid back by hand ({@code note}: how, 3 to 200 characters): no more tries, off the list.
     * 409 NOT_FAILING when it isn't a refund still to make.
     */
    public void settled(UUID adminId, String paymentId, String note) {
        assignments.requireSuperAdmin(adminId);
        String how = note == null ? "" : note.strip();
        if (how.length() < 3 || how.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    java.util.Map.of("note", "3 to 200 characters"));
        }
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")
                || transactions.execute(s -> changes.due(paymentId)).isEmpty()) {
            throw notFailing();
        }
        // Razorpay first: a refund it has (processed, or still on its way) means the money went or is going back
        List<RazorpayGateway.Refund> atRazorpay;
        try {
            atRazorpay = razorpay.refunds(paymentId);
        } catch (RazorpayGateway.UnknownToRazorpay e) {
            atRazorpay = List.of();   // a payment Razorpay doesn't know (made with other keys) has no refund there
        }
        for (RazorpayGateway.Refund r : atRazorpay) {
            if (RAZORPAY_REFUNDING.contains(r.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "REFUND_AT_RAZORPAY",
                        "Razorpay has a refund of this payment (" + r.status() + "): don't pay it back by hand.",
                        java.util.Map.of("refundId", r.id(), "status", r.status()));
            }
        }
        Instant now = clock.instant();
        PlanChangeStore.Settled done = transactions.execute(s -> {
            Optional<PlanChangeStore.Due> due = changes.due(paymentId);
            PlanChangeStore.Settled settled = changes.settledByHand(paymentId, adminId, how, now,
                    now.minus(PlanChanges.REFUND_RETRY));
            if (settled == PlanChangeStore.Settled.DONE && due.isPresent()) {
                // M1: the money given back, in revenue and the salon's payments, marked by hand
                ledger.refundByHand(paymentId, due.get().amountPaise(), now, now);
            }
            return settled;
        });
        if (done == PlanChangeStore.Settled.TRYING) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_IN_PROGRESS",
                    "A try of this refund is on its way to Razorpay. Check again in 10 minutes.");
        }
        if (done != PlanChangeStore.Settled.DONE) {
            throw notFailing();
        }
    }

    /** Razorpay's refund statuses that mean the money went or is going back. */
    private static final java.util.Set<String> RAZORPAY_REFUNDING = java.util.Set.of("processed", "pending",
            "created");

    private static ApiException notFailing() {
        return new ApiException(HttpStatus.CONFLICT, "NOT_FAILING", "This refund isn't one still to make.");
    }

    private static String reason(String reason) {
        String why = reason == null ? "" : reason.strip();
        if (why.length() < 3 || why.length() > 300) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    java.util.Map.of("reason", "3 to 300 characters"));
        }
        return why;
    }
}
