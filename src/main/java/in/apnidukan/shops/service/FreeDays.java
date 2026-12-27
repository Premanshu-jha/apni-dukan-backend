package in.apnidukan.shops.service;

import in.apnidukan.common.context.SalonFacts;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.repo.FreeDaysStore;
import in.apnidukan.shops.repo.FreeDaysStore.Given;
import in.apnidukan.shops.repo.PaymentLedger;
import in.apnidukan.shops.repo.ShopReviewStore;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Give 30 more free days": a super admin, once a salon, for one that Clozest brought no new customer in its trial; with a second reason
 * also for another. It moves the trial's end and nothing else, so everything that follows it (Pro's features, the messages before
 * the end, being hidden) follows the new one.
 *
 * <p>Only while no money is moving for that salon: refused while AutoPay is on or being stopped, a payment is due or not counted yet, a
 * payment screen is opening or open, a plan change waits, or Google Play runs. Nothing here stops AutoPay: our team does that first, with
 * its own button. Razorpay is asked what it knows right before they are given, under the salon's lock; no answer, no days. What can't be
 * asked for (Google Play's own screen, a payment reported late) reaches our team when it arrives
 * ({@link SubscriptionService#paidForFreeDays}).
 */
@Service
public class FreeDays {

    /**
     * @param newCustomers who booked for the first time through Clozest and came, as on the owner's Dashboard
     * @param until        when the trial would end
     * @param blocked      why they can't be given; null: nothing against it that we know (Razorpay is asked when they are given)
     * @param given        once they were
     */
    public record View(int newCustomers, Instant trialEndsAt, Instant until, String blocked, GivenView given) {
    }

    public record GivenView(Instant at, String by, String reason, String overrideReason, int newCustomers, Instant until) {
    }

    /** The stopped subscriptions Razorpay is asked about, the newest first: one call each, two for a stop not confirmed. */
    static final int ASKED = 20;

    private final ShopAssignments assignments;
    private final SubscriptionStore subscriptions;
    private final SubscriptionService service;
    private final FreeDaysStore store;
    private final SalonFacts salons;
    private final ShopReviewStore review;
    private final UserDirectory users;
    private final PlanChanges planChanges;
    private final RazorpayGateway razorpay;
    private final PaymentLedger ledger;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public FreeDays(ShopAssignments assignments, SubscriptionStore subscriptions, SubscriptionService service, FreeDaysStore store,
                    @Lazy SalonFacts salons, ShopReviewStore review, UserDirectory users, PlanChanges planChanges,
                    RazorpayGateway razorpay, PaymentLedger ledger, PlatformTransactionManager transactions, Clock clock) {
        this.planChanges = planChanges;
        this.razorpay = razorpay;
        this.ledger = ledger;
        this.transactions = new TransactionTemplate(transactions);
        this.assignments = assignments;
        this.subscriptions = subscriptions;
        this.service = service;
        this.store = store;
        this.salons = salons;
        this.review = review;
        this.users = users;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public View look(UUID adminId, UUID shopId) {
        assignments.requireSuperAdmin(adminId);
        return view(shopId, subscriptions.find(shopId).orElseThrow(SubscriptionService::notStarted), now());
    }

    /**
     * 409 HAS_NEW_CUSTOMERS without a second reason when there are any, counted again now; 409 with {@link #blocked}'s code; 503
     * PAYMENTS_UNAVAILABLE when Razorpay doesn't answer. The subscription's row is held from before Razorpay is asked until the days are
     * given, as payments and the owner's own taps hold it, so they come before this or after it.
     */
    public View give(UUID adminId, UUID shopId, String reason, String overrideReason) {
        assignments.requireSuperAdmin(adminId);
        String why = SubscriptionAdmin.reason("reason", reason);
        String whyStill = overrideReason == null || overrideReason.isBlank() ? null : SubscriptionAdmin.reason("overrideReason", overrideReason);
        Outcome done = transactions.execute(s -> giveHeld(adminId, shopId, why, whyStill));
        if (done.blocked() != null) {   // after the commit: an approval Razorpay told us of just now stays
            throw refused(done.blocked());
        }
        return done.view();
    }

    private record Outcome(View view, String blocked) {
    }

    private Outcome giveHeld(UUID adminId, UUID shopId, String why, String whyStill) {
        Row row = subscriptions.lock(shopId).orElseThrow(SubscriptionService::notStarted);
        Instant now = now();
        String blocked = blocked(shopId, row, now);
        if (blocked != null) {
            return new Outcome(null, blocked);
        }
        int newCustomers = salons.firstOnlineCustomers(shopId);
        if (newCustomers > 0 && whyStill == null) {
            throw new ApiException(HttpStatus.CONFLICT, "HAS_NEW_CUSTOMERS", "Clozest brought this salon new customers. Say why it gets free "
                    + "days all the same.", Map.of("newCustomers", newCustomers));
        }
        String there = atRazorpay(row, now);
        if (there != null) {
            return new Outcome(null, there);
        }
        Instant until = until(row, now);
        Given g = new Given(now, adminId, why, newCustomers == 0 ? null : whyStill, newCustomers, row.trialEndsAt(), until);
        if (!store.save(shopId, g)) {
            return new Outcome(null, "ALREADY_GIVEN");   // can't happen while the row is held
        }
        service.extendTrial(row, until, now);
        String day = SubscriptionService.day(until);
        service.tell(shopId, "SUBSCRIPTION_FREE_DAYS", "30 more free days", "Your free trial now ends on " + day
                + ". Nothing to pay before then.", now, Text.of("SUBSCRIPTION_FREE_DAYS", Map.of("day", SubscriptionService.dayValue(until))));
        String line = "30 more free days given by a super admin, to " + day + ": " + why + ". New customers through Clozest: " + newCustomers
                + (g.overrideReason() == null ? "" : ". Given all the same: " + g.overrideReason());
        review.addEvent(shopId, now, adminId, true, ShopEventType.NOTE, null, line.length() <= 500 ? line : line.substring(0, 500), List.of());
        return new Outcome(view(shopId, subscriptions.find(shopId).orElseThrow(), now), null);
    }

    private View view(UUID shopId, Row row, Instant now) {
        Given g = store.of(shopId).orElse(null);
        Person by = g == null ? null : users.find(List.of(g.by())).get(g.by());
        return new View(salons.firstOnlineCustomers(shopId), row.trialEndsAt(), until(row, now), blocked(shopId, row, now),
                g == null ? null : new GivenView(g.at(), by == null ? null : by.name(), g.reason(), g.overrideReason(), g.newCustomers(), g.until()));
    }

    /** From its end; 30 full days from now when that is over. */
    private static Instant until(Row row, Instant now) {
        return (row.trialEndsAt().isAfter(now) ? row.trialEndsAt() : now).plus(SubscriptionService.TRIAL);
    }

    /** Why they can't be given, from what we know ourselves; null: nothing against it here. */
    private String blocked(UUID shopId, Row row, Instant now) {
        if (store.of(shopId).isPresent()) {
            return "ALREADY_GIVEN";
        }
        if (row.paidUntil() != null) {
            return "ALREADY_PAID";
        }
        if (subscriptions.closedOrOwnerGone(shopId)) {
            return "SALON_CLOSED";
        }
        if (row.playToken() != null && (row.playAutoRenewing() || row.playRetrying()
                || row.playExpiresAt() != null && row.playExpiresAt().isAfter(now))) {
            return "GOOGLE_PLAY_ON";
        }
        if (SubscriptionService.autoPayApproved(row)) {
            return !now.isBefore(row.accessUntil()) && row.autoPayOn(now) ? "PAYMENT_ON_ITS_WAY" : "AUTOPAY_ON";
        }
        if (planChanges.waiting(shopId) != null) {
            return "PLAN_CHANGE_WAITING";
        }
        return row.creatingSince() != null && row.creatingSince().isAfter(now.minus(SubscriptionService.CREATING_FOR))
                || SubscriptionService.live(row) && row.subscriptionMadeAt() != null
                && row.subscriptionMadeAt().isAfter(now.minus(SubscriptionService.AUTHORISE_FOR)) ? "PAYMENT_SCREEN_OPEN" : null;
    }

    /**
     * What Razorpay knows and we don't: an approval, a payment not counted here, a stopped AutoPay it still runs. Of the salon's own
     * subscription and of those stopped before it, as a payment made just before a stop is told after it. Null: nothing moves there.
     */
    private String atRazorpay(Row row, Instant now) {
        try {
            String own = row.subscriptionId();
            if (own != null) {
                if (notCounted(own)) {
                    return "PAYMENT_ON_ITS_WAY";
                }
                if (SubscriptionService.live(row) && approvedThere(own)) {
                    // Its message never came: kept now, so "Stop AutoPay" has something to stop
                    subscriptions.confirmAuthenticated(row.shopId(), now);
                    return blocked(row.shopId(), subscriptions.find(row.shopId()).orElseThrow(), now);
                }
            }
            for (SubscriptionStore.Stopped s : subscriptions.stopped(row.shopId(), ASKED)) {
                if (notCounted(s.subscriptionId())) {
                    return "PAYMENT_ON_ITS_WAY";
                }
                if (!s.confirmed() && !SubscriptionService.overAtRazorpay(razorpay.subscription(s.subscriptionId()).status())) {
                    return "AUTOPAY_STOPPING";
                }
            }
            return null;
        } catch (RazorpayGateway.UnknownToRazorpay e) {
            throw SubscriptionService.unavailable();   // not an answer we can give 30 days on
        }
    }

    private boolean approvedThere(String subscriptionId) {
        String status = razorpay.subscription(subscriptionId).status();
        if (status.isEmpty()) {
            throw SubscriptionService.unavailable();
        }
        return !"CREATED".equals(status) && !SubscriptionService.overAtRazorpay(status);
    }

    /** Paid there, not in our payments: its message is late or lost ("Check payment again" counts it). */
    private boolean notCounted(String subscriptionId) {
        return razorpay.paidInvoices(subscriptionId, 0).stream()
                .anyMatch(i -> i.periodEnd() != null && ledger.chargeAmount(i.paymentId()).isEmpty());
    }

    private static ApiException refused(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, switch (code) {
            case "ALREADY_GIVEN" -> "This salon had its 30 more free days.";
            case "ALREADY_PAID" -> "This salon has paid for a month already.";
            case "PAYMENT_ON_ITS_WAY" -> "A payment of this salon is on its way. Tap Check payment again, or look again tomorrow.";
            case "AUTOPAY_ON" -> "AutoPay is on and would take its first payment on the old day. Stop AutoPay first.";
            case "AUTOPAY_STOPPING" -> "Razorpay hasn't stopped the AutoPay yet. Try again in a few minutes.";
            case "GOOGLE_PLAY_ON" -> "This salon pays through Google Play.";
            case "PLAN_CHANGE_WAITING" -> "The owner is changing the plan. Wait until that is done or over.";
            case "PAYMENT_SCREEN_OPEN" -> "The owner opened the payment screen. Ask them not to pay, and try again in about an hour.";
            default -> "This salon is closed.";
        });
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
