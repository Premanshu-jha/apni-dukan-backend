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
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * "Give 30 more free days": a super admin, once a salon, for one that Clozest brought no new customer in its trial; with a second reason
 * also for another. It moves the trial's end and nothing else, so everything that follows it (Pro's features, the messages before
 * the end, being hidden) follows the new one.
 *
 * <p>Only while no money is moving for that salon: refused while AutoPay is on or being stopped, a payment is due or not counted yet, a
 * payment screen is opening or open, a plan change waits, or Google Play runs. Nothing here stops AutoPay: our team does that first, with
 * its own button. Razorpay is asked what it knows right before they are given, with nothing locked: we look at the salon, let go, ask, then
 * lock it and look again, and give only if nothing changed meanwhile (as {@link SubscriptionService#checkout} does). No answer within
 * {@link SubscriptionService#ASK_FOR}, no days. What can't be asked for (Google Play's own screen, a payment reported late) reaches our team when it arrives
 * ({@link SubscriptionService#paidForFreeDays}).
 */
@Service
public class FreeDays {

    /**
     * @param newCustomers who booked for the first time through Clozest and came, as on the owner's Dashboard
     * @param bookings     what became of all its online bookings: why that number may be 0. Refuses nothing
     * @param until        when the trial would end
     * @param blocked      why they can't be given; null: nothing against it that we know (Razorpay is asked when they are given)
     * @param given        once they were
     */
    public record View(int newCustomers, SalonFacts.Booked bookings, Instant trialEndsAt, Instant until, String blocked, GivenView given) {
    }

    public record GivenView(Instant at, String by, String reason, String overrideReason, int newCustomers, Instant until) {
    }

    /** Google told us of a payment that isn't finished (a slow way to pay): it may still complete. */
    static final String PLAY_PENDING = "SUBSCRIPTION_STATE_PENDING";
    private static final String AUTOPAY_ON = "AUTOPAY_ON";
    /** The salon's own subscription and the stopped ones: all of them can be unknown to Razorpay. */
    private static final int MOST_ASKED = SubscriptionService.STOPPED_ASKED + 1;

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
     * 409 HAS_NEW_CUSTOMERS without a second reason when there are any, counted again when they are given; 409 with {@link #blocked}'s code;
     * 409 NOT_AT_RAZORPAY (subscriptions) until somebody searched for them there; 409 TRY_AGAIN when something changed while Razorpay was
     * asked; 503 PAYMENTS_UNAVAILABLE when it doesn't answer. Two at once: both may ask, the second one finds the days given.
     *
     * @param notAtRazorpay subscriptions a super admin searched for in Razorpay's dashboard and didn't find
     */
    public View give(UUID adminId, UUID shopId, String reason, String overrideReason, List<String> notAtRazorpay) {
        assignments.requireSuperAdmin(adminId);
        String why = SubscriptionAdmin.reason("reason", reason);
        String whyStill = overrideReason == null || overrideReason.isBlank() ? null : SubscriptionAdmin.reason("overrideReason", overrideReason);
        if (notAtRazorpay.size() > MOST_ASKED || !notAtRazorpay.stream().allMatch(s -> s.matches("sub_[A-Za-z0-9]{1,36}"))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("notAtRazorpay", "the subscriptions the last answer named"));
        }
        Seen seen = transactions.execute(s -> see(shopId, whyStill));
        if (seen.blocked() != null && !AUTOPAY_ON.equals(seen.blocked())) {
            throw refused(seen.blocked());
        }
        There there = ask(seen);
        Outcome done = transactions.execute(s -> giveHeld(adminId, shopId, why, whyStill, seen, there, Set.copyOf(notAtRazorpay)));
        if (done.blocked() != null) {   // after the commit: an approval Razorpay told us of just now stays
            throw refused(done.blocked());
        }
        return done.view();
    }

    private record Outcome(View view, String blocked) {
    }

    /** The salon before Razorpay is asked. */
    private record Seen(Row row, List<SubscriptionStore.Stopped> stopped, String blocked) {
    }

    /**
     * What Razorpay knows of the salon's own subscription and of those stopped before it, as a payment made just before a stop is told
     * after it.
     * @param notCounted a payment there isn't in our payments: its message is late or lost ("Check payment again" counts it)
     * @param approved   its own one was approved, and that message never came
     * @param stopping   a stopped one still runs there
     * @param unknown    those it doesn't know (made with other keys)
     */
    private record There(boolean notCounted, boolean approved, boolean stopping, Set<String> unknown) {
    }

    private Seen see(UUID shopId, String whyStill) {
        Row row = subscriptions.lock(shopId).orElseThrow(SubscriptionService::notStarted);
        String blocked = blocked(shopId, row, now());
        if (blocked == null) {
            requireReason(salons.firstOnlineCustomers(shopId), whyStill);
        }
        return new Seen(row, subscriptions.stopped(shopId, SubscriptionService.STOPPED_ASKED), blocked);
    }

    private static void requireReason(int newCustomers, String whyStill) {
        if (newCustomers > 0 && whyStill == null) {
            throw new ApiException(HttpStatus.CONFLICT, "HAS_NEW_CUSTOMERS", "Clozest brought this salon new customers. Say why it gets free "
                    + "days all the same.", Map.of("newCustomers", newCustomers));
        }
    }

    private Outcome giveHeld(UUID adminId, UUID shopId, String why, String whyStill, Seen seen, There there, Set<String> searched) {
        Row row = subscriptions.lock(shopId).orElseThrow(SubscriptionService::notStarted);
        Instant now = now();
        String blocked = blocked(shopId, row, now);
        if (there.notCounted() && (blocked == null || AUTOPAY_ON.equals(blocked))) {
            return new Outcome(null, "PAYMENT_ON_ITS_WAY");   // before AUTOPAY_ON: nobody stops an AutoPay that has just paid
        }
        if (blocked != null) {
            return new Outcome(null, blocked);
        }
        if (!same(seen, row)) {
            return new Outcome(null, "TRY_AGAIN");
        }
        if (there.approved()) {
            // Its message never came: kept now, so "Stop AutoPay" has something to stop
            subscriptions.confirmAuthenticated(shopId, now);
            return new Outcome(null, blocked(shopId, subscriptions.find(shopId).orElseThrow(), now));
        }
        if (there.stopping()) {
            return new Outcome(null, "AUTOPAY_STOPPING");
        }
        if (!searched.containsAll(there.unknown())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_AT_RAZORPAY", "Razorpay doesn't know this salon's AutoPay. Search for it in Razorpay's "
                    + "dashboard, in live mode, before you give the days.", Map.of("subscriptions", List.copyOf(there.unknown())));
        }
        int newCustomers = salons.firstOnlineCustomers(shopId);
        requireReason(newCustomers, whyStill);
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
                + " (" + booked(salons.booked(shopId)) + ")" + (g.overrideReason() == null ? "" : ". Given all the same: " + g.overrideReason());
        note(shopId, adminId, line, now);
        if (!there.unknown().isEmpty()) {
            note(shopId, adminId, "Searched for in Razorpay and not there: " + String.join(", ", there.unknown()), now);
        }
        return new Outcome(view(shopId, subscriptions.find(shopId).orElseThrow(), now), null);
    }

    private void note(UUID shopId, UUID adminId, String line, Instant now) {
        review.addEvent(shopId, now, adminId, true, ShopEventType.NOTE, null, line.length() <= 500 ? line : line.substring(0, 500), List.of());
    }

    /** Nothing changed since: the same row, and no other subscription of the salon was stopped (one of them confirmed meanwhile is fine). */
    private boolean same(Seen seen, Row row) {
        return row.equals(seen.row()) && subscriptions.stopped(row.shopId(), SubscriptionService.STOPPED_ASKED).stream().allMatch(s ->
                seen.stopped().contains(s) || s.confirmed() && seen.stopped().stream().anyMatch(x -> x.subscriptionId().equals(s.subscriptionId())));
    }

    private static String booked(SalonFacts.Booked b) {
        return "booked online " + b.made() + ": came " + b.came() + ", missed " + b.missed() + ", of them never started " + b.neverStarted()
                + ", cancelled by the salon " + b.cancelledBySalon() + ", by customers " + b.cancelledByCustomer() + ", to come " + b.toCome();
    }

    private View view(UUID shopId, Row row, Instant now) {
        Given g = store.of(shopId).orElse(null);
        Person by = g == null ? null : users.find(List.of(g.by())).get(g.by());
        return new View(salons.firstOnlineCustomers(shopId), salons.booked(shopId), row.trialEndsAt(), until(row, now), blocked(shopId, row, now),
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
        if (row.playToken() != null && PLAY_PENDING.equals(row.playState())) {
            return "GOOGLE_PLAY_PENDING";
        }
        if (row.playToken() != null && (row.playAutoRenewing() || row.playRetrying()
                || row.playExpiresAt() != null && row.playExpiresAt().isAfter(now))) {
            return "GOOGLE_PLAY_ON";
        }
        if (SubscriptionService.autoPayApproved(row)) {
            return !now.isBefore(row.accessUntil()) && row.autoPayOn(now) ? "PAYMENT_ON_ITS_WAY" : AUTOPAY_ON;
        }
        if (planChanges.waiting(shopId) != null) {
            return "PLAN_CHANGE_WAITING";
        }
        return row.creatingSince() != null && row.creatingSince().isAfter(now.minus(SubscriptionService.CREATING_FOR))
                || SubscriptionService.live(row) && row.subscriptionMadeAt() != null
                && row.subscriptionMadeAt().isAfter(now.minus(SubscriptionService.AUTHORISE_FOR)) ? "PAYMENT_SCREEN_OPEN" : null;
    }

    /** Outside any transaction; all of it within {@link SubscriptionService#ASK_FOR}, else 503. */
    private There ask(Seen seen) {
        RazorpayGateway.Together together = razorpay.within(SubscriptionService.ASK_FOR);
        Set<String> unknown = new TreeSet<>();
        boolean approved = false;
        boolean stopping = false;
        boolean on = seen.blocked() != null;   // AutoPay is on: only whether it has paid
        String own = seen.row().subscriptionId();
        if (own != null) {
            try {
                if (notCounted(together, own)) {
                    return new There(true, false, false, Set.of());
                }
                approved = !on && SubscriptionService.live(seen.row()) && approvedThere(together, own);
            } catch (RazorpayGateway.UnknownToRazorpay e) {
                unknown.add(own);
            }
        }
        for (SubscriptionStore.Stopped s : seen.stopped()) {
            try {
                if (notCounted(together, s.subscriptionId())) {
                    return new There(true, false, false, Set.of());
                }
                stopping |= !on && !s.confirmed() && !SubscriptionService.overAtRazorpay(together.subscription(s.subscriptionId()).status());
            } catch (RazorpayGateway.UnknownToRazorpay e) {
                unknown.add(s.subscriptionId());
            }
        }
        return new There(false, approved, stopping, unknown);
    }

    private static boolean approvedThere(RazorpayGateway.Together together, String subscriptionId) {
        String status = together.subscription(subscriptionId).status();
        if (status.isEmpty()) {
            throw SubscriptionService.unavailable();
        }
        return !"CREATED".equals(status) && !SubscriptionService.overAtRazorpay(status);
    }

    private boolean notCounted(RazorpayGateway.Together together, String subscriptionId) {
        return together.paidInvoices(subscriptionId).stream()
                .anyMatch(i -> i.periodEnd() != null && ledger.chargeAmount(i.paymentId()).isEmpty());
    }

    private static ApiException refused(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, switch (code) {
            case "ALREADY_GIVEN" -> "This salon had its 30 more free days.";
            case "ALREADY_PAID" -> "This salon has paid for a month already.";
            case "PAYMENT_ON_ITS_WAY" -> "A payment of this salon is on its way. Tap Check payment again, or look again tomorrow.";
            case AUTOPAY_ON -> "AutoPay is on and would take its first payment on the old day. Stop AutoPay first.";
            case "AUTOPAY_STOPPING" -> "Razorpay hasn't stopped the AutoPay yet. Try again in a few minutes.";
            case "GOOGLE_PLAY_PENDING" -> "The owner started a payment in Google Play that isn't finished. Look again tomorrow.";
            case "TRY_AGAIN" -> "Something changed at this salon just now. Nothing was given. Look again, then try again.";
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
