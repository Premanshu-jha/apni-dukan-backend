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
    /**
     * @param paidElsewherePaise what Razorpay already refunds of it (a refund made in its dashboard for less than the
     *                           amount); null when none
     * @param remainingPaise     what is still to refund: the amount less paidElsewherePaise
     * @param todo               what support does: for a part-paid one, refund the rest in Razorpay's dashboard
     */
    public record FailingRefund(String paymentId, UUID shopId, String shopName, long amountPaise, String reason,
                                int attempts, int failures, Instant createdAt, Instant lastTriedAt,
                                Long paidElsewherePaise, long remainingPaise, String todo) {
    }

    /**
     * The menu's alert: how many refunds aren't going through, AutoPay cancels aren't confirmed, and other payment
     * items wait for a person (the By hand list: Deepak's 1).
     */
    public record Waiting(long failingRefunds, long cancelsStuck, long byHand) {
    }

    /**
     * One item of the By hand list (Deepak's 1): {@code kind} and {@code refId} name it (the path of its actions);
     * {@code status} its state where it is kept; {@code todo} what a person does; {@code actions}: DONE (mark it done,
     * with a note) and, for Play reports, RESEND (send it again once its cause is fixed: developer).
     */
    public record ByHandItem(String kind, String refId, UUID shopId, String shopName, String status, Instant since,
                             String detail, String todo, List<String> actions) {

        public ByHandItem {
            actions = List.copyOf(actions);
        }
    }

    /** By hand items listed at most (oldest first). */
    static final int BY_HAND_MAX = 500;
    /** A Play report still waiting after this long is late (Google wants each within 24 hours). */
    static final java.time.Duration PLAY_REPORT_LATE = java.time.Duration.ofHours(20);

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
    private final in.apnidukan.shops.repo.PaymentAttentionStore attention;
    private final in.apnidukan.shops.repo.PlayReportStore playReports;

    public SubscriptionAdmin(ShopAssignments assignments, SubscriptionService subscriptions, PlanChangeStore changes,
                             ShopReviewStore review, PlatformTransactionManager transactions, Clock clock,
                             RazorpayGateway razorpay, in.apnidukan.shops.repo.PaymentLedger ledger,
                             in.apnidukan.shops.repo.SubscriptionStore subscriptionStore,
                             in.apnidukan.common.notify.SecurityAlerts alerts,
                             in.apnidukan.shops.repo.PaymentAttentionStore attention,
                             in.apnidukan.shops.repo.PlayReportStore playReports) {
        this.attention = attention;
        this.playReports = playReports;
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
        String why = reason("reason", reason);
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
                + " paid invoices, " + found + (check.notAtRazorpay().isEmpty() ? "" : "; Razorpay doesn't know "
                + String.join(", ", check.notAtRazorpay()));
        transactions.executeWithoutResult(s -> review.addEvent(shopId, clock.instant(), adminId, true,
                ShopEventType.NOTE, null, note.length() <= 500 ? note : note.substring(0, 500), List.of()));
        return check;
    }

    /** The refunds that aren't going through, newest first. */
    public List<FailingRefund> failingRefunds(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        return transactions.execute(s -> changes.failing(PlanChanges.REFUND_ALERT_TRIES, LIST_MAX)).stream()
                .map(f -> {
                    long remaining = f.amountPaise() - (f.paidElsewherePaise() == null ? 0 : f.paidElsewherePaise());
                    String todo = f.paidElsewherePaise() == null
                            ? "Razorpay didn't take this refund. Check it in Razorpay's dashboard; if you pay it back "
                                    + "another way, mark it paid back by hand."
                            : "Part-paid: Razorpay already refunds " + rupees(f.paidElsewherePaise()) + " of "
                                    + rupees(f.amountPaise()) + ". Refund the remaining " + rupees(remaining)
                                    + " in Razorpay's dashboard; it leaves this list by itself once Razorpay's "
                                    + "refunds cover it.";
                    return new FailingRefund(f.paymentId(), f.shopId(), f.shopName(), f.amountPaise(), f.reason(),
                            f.attempts(), f.failures(), f.createdAt(), f.triedAt(), f.paidElsewherePaise(), remaining,
                            todo);
                }).toList();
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
        Long hand = transactions.execute(s -> attention.count(now.minus(PLAY_REPORT_LATE)));
        long r = refunds == null ? 0 : refunds;
        long c = cancels == null ? 0 : cancels;
        long h = hand == null ? 0 : hand;
        if (r == 0 && c == 0 && h == 0) {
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
                        + " confirmed by Razorpay yet (it may still charge).\n"
                        + h + (h == 1 ? " other payment item needs" : " other payment items need")
                        + " a person (More → Payments → By hand).\n\n"
                        + "See More → Payments on the admin website. This email comes at most every 6 hours while "
                        + "anything waits.");
        return true;
    }

    /** The menu's alert (super admins). */
    public Waiting waiting(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        return waitingNow();
    }

    /** The same counts, for the super admins' notifications (PaymentTeamWork). */
    Waiting waitingNow() {
        Long n = transactions.execute(s -> changes.failingCount(PlanChanges.REFUND_ALERT_TRIES));
        Instant now = clock.instant();
        Long stuck = transactions.execute(s -> subscriptionStore.cancelsStuck(SubscriptionService.CANCEL_ALERT_TRIES,
                now.minus(SubscriptionService.CANCEL_ALERT_AFTER)));
        Long hand = transactions.execute(s -> attention.count(now.minus(PLAY_REPORT_LATE)));
        return new Waiting(n == null ? 0 : n, stuck == null ? 0 : stuck, hand == null ? 0 : hand);
    }

    /** Deepak's 1: the By hand list (super admins), oldest first, each with what to do. */
    public List<ByHandItem> byHand(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        Instant late = clock.instant().minus(PLAY_REPORT_LATE);
        List<in.apnidukan.shops.repo.PaymentAttentionStore.Item> items =
                transactions.execute(s -> attention.items(late, BY_HAND_MAX));
        return (items == null ? List.<in.apnidukan.shops.repo.PaymentAttentionStore.Item>of() : items).stream()
                .map(SubscriptionAdmin::byHandItem).toList();
    }

    static ByHandItem byHandItem(in.apnidukan.shops.repo.PaymentAttentionStore.Item i) {
        boolean resend = "PLAY_REPORT".equals(i.kind()) || "PLAY_REFUND_REPORT".equals(i.kind());
        return new ByHandItem(i.kind(), i.refId(), i.shopId(), i.shopName(), i.status(), i.since(), i.detail(),
                todo(i.kind(), i.status()), resend ? List.of("RESEND", "DONE") : List.of("DONE"));
    }

    /** What a person does for each kind of item (the list's "todo"). */
    static String todo(String kind, String status) {
        return switch (kind) {
            case "CAPTURE_FAILED" -> "Razorpay didn't capture this plan change's payment after 30 tries. If the "
                    + "change should stand, capture it in Razorpay's dashboard; otherwise leave it: Razorpay refunds "
                    + "an uncaptured payment by itself after the capture timeout (3 days by default). Then mark it done.";
            case "PLAY_ORDER_REFUND_FAILED" -> "Google didn't refund this order of a dropped purchase after 30 tries. "
                    + "Refund it with revoke in Play Console › Order management, then mark it done.";
            case "PLAY_REFUND_REPORT" -> "This refund's report to Google " + ("REFUSED".equals(status)
                    ? "was refused" : "didn't go through") + ". Fix the cause (often the payment's own report, which "
                    + "must be at Google first) and send the report again (developer: Resend).";
            case "PLAY_REPORT" -> switch (status) {
                case "NO_STATE" -> "The salon's PIN code has no known state, so this in-app payment's report to "
                        + "Google waits. Fix the salon's PIN code, then send the report again (developer: Resend).";
                case "LATE" -> "This in-app payment's report has waited over 20 hours (Google wants it within 24). "
                        + "Check the ERROR log for why, fix the cause and send it again (developer: Resend).";
                default -> "Google refused this in-app payment's report. Fix the cause (see the ERROR log, e.g. the "
                        + "salon's PIN code) and send the report again (developer: Resend).";
            };
            case "CHARGE_NO_SALON" -> "Razorpay charged a subscription no salon has. Find the payment in Razorpay's "
                    + "dashboard: refund it there, or tell a developer which salon it belongs to. Then mark it done.";
            case "CHARGE_GONE_SHOP_UNKNOWN" -> "Razorpay charged a closed or deleted shop, and when the payment was "
                    + "made (or when the shop went) isn't known, so it was kept. Check it in Razorpay's dashboard and "
                    + "refund it there if it was made after the shop went. Then mark it done.";
            case "CHARGE_CLOSED_NO_PAYMENT" -> "Razorpay charged a closed shop, but its event named no usable payment. "
                    + "Find the payment in Razorpay's dashboard and refund it there, then mark it done.";
            case "PLAY_DROP_NO_REASON" -> "Google charged a purchase the salon dropped before Clozest kept why. Check "
                    + "in Play Console whether a plan change replaced it: if not, refund the order there (revoke). "
                    + "Then mark it done.";
            case "PAID_FOR_FREE_DAYS" -> "The salon paid for days we gave it free. Give the whole amount back: a Razorpay payment (pay_...) "
                    + "in Razorpay's dashboard, a Google order (GPA...) in Play Console \u203a Order management, without revoke. Tell the "
                    + "owner. Then mark it done.";
            default -> "Look into it, then mark it done.";
        };
    }

    /**
     * Deepak's 1: a By hand item finished by a person ({@code note}: how, 3 to 200 characters): off the list, and a
     * line on the salon's timeline when the salon is known. 404 NOT_WAITING when it isn't on the list.
     */
    public void byHandDone(UUID adminId, String kind, String refId, String note) {
        assignments.requireSuperAdmin(adminId);
        String how = note == null ? "" : note.strip();
        if (how.length() < 3 || how.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    java.util.Map.of("note", "3 to 200 characters"));
        }
        Instant now = clock.instant();
        transactions.executeWithoutResult(s -> {
            in.apnidukan.shops.repo.PaymentAttentionStore.Item item = attention.item(kind, refId,
                    now.minus(PLAY_REPORT_LATE)).orElseThrow(SubscriptionAdmin::notWaiting);
            if (attention.done(item, adminId, how, now) && item.shopId() != null) {
                String line = "Payment item done by hand by a super admin (" + kind + " " + refId + "): " + how;
                review.addEvent(item.shopId(), now, adminId, true, ShopEventType.NOTE, null,
                        line.length() <= 500 ? line : line.substring(0, 500), List.of());
            }
        });
    }

    /**
     * Deepak's 2: a Play report (PLAY_REPORT) or refund report (PLAY_REFUND_REPORT) on the list sent again once its
     * cause is fixed: PENDING, due now, its tries from 0 (a payment report with the state of the salon's PIN code
     * now). Google offers no form in Play Console for these: this is the only way. 404 NOT_WAITING; 409
     * NOT_RESENDABLE (another kind); 409 PIN_HAS_NO_STATE (fix the salon's PIN code first).
     */
    public void byHandResend(UUID adminId, String kind, String refId) {
        assignments.requireSuperAdmin(adminId);
        Instant now = clock.instant();
        transactions.executeWithoutResult(s -> {
            in.apnidukan.shops.repo.PaymentAttentionStore.Item item = attention.item(kind, refId,
                    now.minus(PLAY_REPORT_LATE)).orElseThrow(SubscriptionAdmin::notWaiting);
            boolean sent;
            if ("PLAY_REPORT".equals(kind)) {
                UUID shop = playReports.waitingShop(refId).orElseThrow(SubscriptionAdmin::notWaiting);
                String state = subscriptionStore.pincode(shop).flatMap(PincodeStates::of).orElseThrow(() ->
                        new ApiException(HttpStatus.CONFLICT, "PIN_HAS_NO_STATE",
                                "The salon's PIN code has no known state: fix it first."));
                sent = playReports.resend(refId, state, now);
            } else if ("PLAY_REFUND_REPORT".equals(kind)) {
                sent = playReports.resendRefund(refId, now);
            } else {
                throw new ApiException(HttpStatus.CONFLICT, "NOT_RESENDABLE",
                        "Only Play reports are sent again; mark this one done when it is finished.");
            }
            if (!sent) {
                throw notWaiting();
            }
            attention.forgetDone(kind, refId);
            if (item.shopId() != null) {
                review.addEvent(item.shopId(), now, adminId, true, ShopEventType.NOTE, null,
                        "Google Play report " + refId + " sent again by a super admin", List.of());
            }
        });
    }

    /** Paise as the admin reads them: "₹499", or "₹499.50". */
    static String rupees(long paise) {
        return paise % 100 == 0 ? "₹" + in.apnidukan.common.notify.IndianRupees.format(paise / 100)
                : "₹" + java.math.BigDecimal.valueOf(paise, 2).toPlainString();
    }

    private static ApiException notWaiting() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_WAITING", "This item isn't waiting for a person.");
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
        long going = atRazorpay.stream().filter(r -> RAZORPAY_REFUNDING.contains(r.status()))
                .mapToLong(RazorpayGateway.Refund::amountPaise).sum();
        for (RazorpayGateway.Refund r : atRazorpay) {
            if (RAZORPAY_REFUNDING.contains(r.status())) {
                long due = transactions.execute(s -> changes.due(paymentId)).map(PlanChangeStore.Due::amountPaise)
                        .orElse(0L);
                if (going < due) {
                    // A part refund in the dashboard: paying it all back by hand would pay twice; the rest goes there
                    throw new ApiException(HttpStatus.CONFLICT, "REFUND_AT_RAZORPAY",
                            "Razorpay already has a refund of " + rupees(going) + " of this payment's "
                                    + rupees(due) + " (" + r.status() + "): don't pay it back by hand. Refund the "
                                    + "remaining " + rupees(due - going) + " in Razorpay's dashboard; it leaves this "
                                    + "list by itself once Razorpay's refunds cover it.",
                            java.util.Map.of("refundId", r.id(), "status", r.status(), "paidElsewherePaise", going,
                                    "remainingPaise", due - going));
                }
                throw new ApiException(HttpStatus.CONFLICT, "REFUND_AT_RAZORPAY",
                        "Razorpay already has a refund of this payment (" + r.status() + "): nothing more to do, "
                                + "it leaves this list by itself.",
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

    /** 3 to 300 characters: 400 VALIDATION_FAILED naming the {@code field} otherwise. */
    static String reason(String field, String reason) {
        String why = reason == null ? "" : reason.strip();
        if (why.length() < 3 || why.length() > 300) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    java.util.Map.of(field, "3 to 300 characters"));
        }
        return why;
    }
}
