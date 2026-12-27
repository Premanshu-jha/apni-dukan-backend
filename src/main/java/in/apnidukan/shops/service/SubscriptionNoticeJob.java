package in.apnidukan.shops.service;

import in.apnidukan.common.context.SalonFacts;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.IndianRupees;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.repo.SubscriptionStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * Tells salon owners without AutoPay about their trial's or paid month's end, each message once per end
 * (salon_subscriptions.notice_level, written in the same transaction as the message):
 * <ol>
 *   <li>{@value #REMIND_DAYS} days before: "your free trial ends on ..., set up AutoPay";</li>
 *   <li>at the end: "ended: pay within 3 days to stay visible";</li>
 *   <li>3 days later: "your salon is hidden from customers until you pay".</li>
 * </ol>
 * The first one of a trial begins with how many people booked the salon for the first time ({@link #came}), and so does AutoPay's.
 * Each names the salon's plan and its price, except for a trial salon that hasn't picked a plan: "pick your plan",
 * with no plan or price (the _PICK texts), at every level.
 * A salon that passed several steps between two rounds gets only the latest. Every hour between 9:00 and 21:00 India
 * time, on one server at a time, while payments are set up (PaymentsReady: a guard, not a switch). Every round, at
 * any hour, it also cancels at Razorpay the subscriptions still waiting for it (razorpay_cancellations: a salon closed or handed over, a replaced checkout) and forgets Razorpay webhook ids
 * older than 30 days.
 */
@Component
public class SubscriptionNoticeJob {

    static final int REMIND_DAYS = 7;
    /** Pooja's M3: the notice before an AutoPay's first charge comes this long before it (at most). */
    static final Duration FIRST_CHARGE_NOTICE = Duration.ofDays(3);
    static final int BATCH = 200;
    static final Duration KEEP_EVENTS = Duration.ofDays(30);
    private static final LocalTime FROM = LocalTime.of(9, 0);
    private static final LocalTime UNTIL = LocalTime.of(21, 0);

    private final SubscriptionStore store;
    private final SubscriptionService subscriptions;
    private final JobLeases leases;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final SubscriptionAdmin admin;
    private final SalonFacts salons;

    public SubscriptionNoticeJob(SubscriptionStore store, SubscriptionService subscriptions, JobLeases leases,
                                 PlatformTransactionManager transactions, Clock clock,
                                 @Value("${app.jobs.enabled:true}") boolean enabled, SubscriptionAdmin admin,
                                 @Lazy SalonFacts salons) {
        this.salons = salons;
        this.admin = admin;
        this.store = store;
        this.subscriptions = subscriptions;
        this.leases = leases;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 180_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("subscription-notices", Duration.ofMinutes(10), this::runOnce);
        }
    }

    /**
     * Pooja's M3: "Your free trial ends on {day}: {plan}, ₹{price}, is taken by AutoPay then. To stop it, open
     * Subscription in the app." ("Your paid month ends…" after a paid month), once per Razorpay subscription, from
     * 3 days before its first charge, within the round's 9 AM–9 PM India time. Returns how many it queued.
     */
    int firstChargeNotices(Instant now) {
        int sent = 0;
        List<SubscriptionStore.Row> due;
        int before;
        do {
            before = sent;
            due = store.dueForFirstChargeNotice(now, FIRST_CHARGE_NOTICE, SubscriptionService.MIN_START_AHEAD, BATCH);
            for (SubscriptionStore.Row r : due) {
                Boolean told = transactions.execute(s -> {
                    if (!store.firstChargeTold(r.shopId(), r.subscriptionId(), now)) {
                        return false;   // another server, or the subscription changed meanwhile
                    }
                    boolean trial = r.paidUntil() == null || !r.paidUntil().isAfter(r.trialEndsAt());
                    String day = SubscriptionService.day(r.accessUntil());
                    Plan plan = subscriptions.messagePlan(r);
                    String shown = IndianRupees.format(subscriptions.priceFor(r));
                    String label = PlanChanges.label(plan);
                    Came came = trial ? came(r.shopId()) : Came.NOBODY;
                    subscriptions.tell(r.shopId(), "SUBSCRIPTION_FIRST_CHARGE", "AutoPay's first payment is on " + day,
                            came.english() + "Your " + (trial ? "free trial" : "paid month") + " ends on " + day + ": " + label
                                    + ", ₹" + shown + ", is taken by AutoPay then. To stop it, open Subscription in "
                                    + "the app.", now,
                            trial ? Text.of("SUBSCRIPTION_FIRST_CHARGE", Map.of("came", came.value(), "day",
                                    SubscriptionService.dayValue(r.accessUntil()), "plan", label, "price", shown))
                                    : Text.of("SUBSCRIPTION_FIRST_CHARGE_PAID", Map.of("day",
                                    SubscriptionService.dayValue(r.accessUntil()), "plan", label, "price", shown)));
                    return true;
                });
                if (Boolean.TRUE.equals(told)) {
                    sent++;
                }
            }
        } while (due.size() == BATCH && sent > before);
        return sent;
    }

    /** What Clozest brought the salon so far, at the head of the messages before the trial ends. */
    private record Came(String english, Object value) {
        static final Came NOBODY = new Came("", "");
    }

    /** Nothing at 0: our team calls such a salon. */
    private Came came(java.util.UUID shopId) {
        int people = salons.firstOnlineCustomers(shopId);
        return people == 0 ? Came.NOBODY : people == 1
                ? new Came("1 person booked you on Clozest for the first time. ", Text.of("sub.cameOne"))
                : new Came(people + " people booked you on Clozest for the first time. ", Text.of("sub.cameMany", Map.of("people", people)));
    }

    /** One round; returns how many messages it queued. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        transactions.executeWithoutResult(s -> store.forgetEvents(now.minus(KEEP_EVENTS), 1000));
        subscriptions.retryCancellations(BATCH);
        admin.digestIfWaiting();   // Deepak's 2: refunds or cancels stuck, emailed at most every 6 hours
        LocalTime time = LocalTime.ofInstant(now, SubscriptionService.INDIA);
        // Only while salons can pay (PaymentsReady): without payments set up nobody is hidden, so nobody is told so
        if (!subscriptions.paymentsReady() || time.isBefore(FROM) || !time.isBefore(UNTIL)) {
            return 0;
        }
        int sent = firstChargeNotices(now);
        List<SubscriptionStore.Row> due;
        int before;
        do {
            before = sent;
            due = store.dueForNotice(now, Duration.ofDays(REMIND_DAYS), BATCH);
            for (SubscriptionStore.Row r : due) {
                int level = !now.isBefore(r.bookableUntil()) ? 3 : !now.isBefore(r.accessUntil()) ? 2 : 1;
                Boolean told = transactions.execute(s -> {
                    if (!store.noticeSent(r.shopId(), r.accessUntil(), level, now)) {
                        return false;   // another server, a payment or AutoPay meanwhile
                    }
                    boolean trial = r.paidUntil() == null || !r.paidUntil().isAfter(r.trialEndsAt());
                    String what = trial ? "free trial" : "paid month";
                    String day = SubscriptionService.day(r.accessUntil());
                    // Hidden from midnight starting bookableUntil's day: paying any time the day before is in time
                    String payBy = SubscriptionService.day(r.bookableUntil().minusSeconds(1));
                    // The salon's own plan and its price (Indian grouping: ₹1,999)
                    Plan plan = subscriptions.messagePlan(r);
                    int rupees = subscriptions.priceFor(r);
                    String shown = IndianRupees.format(rupees);
                    String price = SubscriptionService.named(plan, ", ") + "₹" + shown + " a month";
                    String forPlan = " for " + PlanChanges.label(plan);
                    // A trial salon that hasn't picked a plan (no AutoPay made on Razorpay or Google Play): no price
                    boolean noPlanPicked = trial && r.plan() == null && r.subscriptionId() == null
                            && r.playToken() == null;
                    // The same words for an owner who reads another language (notices/*.properties)
                    Text whatText = Text.of(trial ? "sub.freeTrial" : "sub.paidMonth");
                    Object dayValue = SubscriptionService.dayValue(r.accessUntil());
                    Text priceText = Text.of("sub.planPerMonth", Map.of("price", shown, "plan",
                            PlanChanges.label(plan)));
                    switch (level) {
                        case 1 -> {
                            Came came = trial ? came(r.shopId()) : Came.NOBODY;
                            if (noPlanPicked) {
                                subscriptions.tell(r.shopId(), "SUBSCRIPTION_ENDING", "Your " + what + " ends on " + day,
                                        came.english() + "Pick your plan and set up AutoPay in Clozest so customers can keep booking "
                                                + "you. Your first payment is on " + day + ", or on the day you set "
                                                + "up AutoPay if that's later.", now,
                                        Text.of("SUBSCRIPTION_ENDING_PICK", Map.of("came", came.value(), "what", whatText,
                                                "day", dayValue)));
                            } else {
                                subscriptions.tell(r.shopId(), "SUBSCRIPTION_ENDING", "Your " + what + " ends on " + day,
                                        came.english() + "Set up AutoPay (" + price + ") in Clozest so customers can keep booking you. "
                                                + "Your first payment is on " + day + ", or on the day you set up "
                                                + "AutoPay if that's later.", now,
                                        Text.of("SUBSCRIPTION_ENDING", Map.of("came", came.value(), "what", whatText, "day", dayValue,
                                                "price", priceText)));
                            }
                        }
                        // Neha's 1b: no plan picked, no plan named or priced at levels 2 and 3 either (as level 1)
                        case 2 -> {
                            if (noPlanPicked) {
                                subscriptions.tell(r.shopId(), "SUBSCRIPTION_ENDED", "Your " + what + " has ended",
                                        "Pick your plan and pay in Clozest by " + payBy
                                                + ", or customers won't find your salon from the next day.", now,
                                        Text.of("SUBSCRIPTION_ENDED_PICK", Map.of("what", whatText, "payBy",
                                                SubscriptionService.dayValue(r.bookableUntil().minusSeconds(1)))));
                            } else {
                                subscriptions.tell(r.shopId(), "SUBSCRIPTION_ENDED",
                                r.autoPayFailed(now) ? "Your AutoPay payment didn't go through"
                                        : "Your " + what + " has ended",
                                "Pay ₹" + shown + forPlan + " in Clozest by " + payBy
                                        + ", or customers won't find your salon from the next day.", now,
                                SubscriptionService.text(r.autoPayFailed(now) ? "SUBSCRIPTION_ENDED_AUTOPAY"
                                        : "SUBSCRIPTION_ENDED", plan, Map.of("what", whatText, "price", shown,
                                                "payBy", SubscriptionService.dayValue(
                                                        r.bookableUntil().minusSeconds(1)))));
                            }
                        }
                        default -> {
                            if (noPlanPicked) {
                                subscriptions.tell(r.shopId(), "SUBSCRIPTION_HIDDEN",
                                        "Customers can't find your salon",
                                        "Your salon is hidden on Clozest and takes no new online bookings. Pick your "
                                                + "plan and pay in Clozest to show it again. Bookings already made "
                                                + "stay.", now, Text.of("SUBSCRIPTION_HIDDEN_PICK"));
                            } else {
                                subscriptions.tell(r.shopId(), "SUBSCRIPTION_HIDDEN",
                                        "Customers can't find your salon",
                                        "Your salon is hidden on Clozest and takes no new online bookings. Pay for "
                                                + PlanChanges.label(plan) + " (₹" + shown + " a month) in Clozest to "
                                                + "show it again. Bookings already made stay.", now,
                                        Text.of("SUBSCRIPTION_HIDDEN", Map.of("plan", PlanChanges.label(plan),
                                                "price", shown)));
                            }
                        }
                    }
                    return true;
                });
                if (Boolean.TRUE.equals(told)) {
                    sent++;
                }
            }
        } while (due.size() == BATCH && sent > before);   // a full batch none of which changed: stop, never loop
        return sent;
    }
}
