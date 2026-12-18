package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.domain.ShopMember;
import in.apnidukan.shops.domain.ShopRole;
import in.apnidukan.shops.repo.PaymentLedger;
import in.apnidukan.shops.repo.PaymentFollowUpStore;
import in.apnidukan.shops.repo.PlanChangeStore;
import in.apnidukan.shops.repo.PlanChangeStore.Change;
import in.apnidukan.shops.repo.PlayReportStore;
import in.apnidukan.shops.repo.ShopMemberRepository;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Changing plan on Razorpay (see "Plans" in the README). Razorpay can't change a UPI AutoPay's plan, and
 * offers no add-ons on UPI, so:
 * <ul>
 *   <li><b>Upgrade</b> (UPI, netbanking): step 1, the pro-rated difference for the days left (PlanQuote, fixed when
 *       the change is made) as a one-off Razorpay order; once paid the higher plan starts today. Step 2, a NEW
 *       subscription on the new plan, its first charge on the old next payment date, approved with the UPI PIN. (Taking
 *       the difference with that approval, in one step, was removed: Razorpay's help says add-ons aren't available on
 *       UPI. It can come back if Razorpay's answer to ticket #22411531 says otherwise.)</li>
 *   <li><b>Downgrade</b> or a change in the trial: nothing now; the new subscription from the next payment date (the
 *       higher plan runs to it, nothing is refunded).</li>
 *   <li><b>Card</b> AutoPays are changed in place (Razorpay's update, from the next charge): no new approval; an
 *       upgrade pays the same difference first.</li>
 *   <li>The new subscription waits next to the live one (salon_plan_changes) and becomes the salon's only on
 *       <i>subscription.authenticated</i> (or activated or charged, or Razorpay saying so when asked, for a webhook lost
 *       on the way); the old one is cancelled only then. The checkout's signed answer marks it APPROVED only.</li>
 *   <li>No change starts within 25 hours of the next charge, and none is promoted then: an approval that comes so late
 *       is cancelled (never two AutoPays for the same month). If two ever charge the same month, the second is
 *       refunded in full at once and logged as an ERROR (see SubscriptionService.record).</li>
 *   <li>One change waits per salon. The same pick again reuses it (its order, or its subscription for an hour); a
 *       different pick replaces one nothing happened on; one in progress (the difference paid, or the new AutoPay
 *       approved and not yet confirmed) refuses another phone's different pick: 409 PLAN_CHANGE_WAITING with when it
 *       started.</li>
 * </ul>
 * Razorpay is asked outside database transactions; every write is under the salon's subscription row lock.
 */
@Service
public class PlanChanges {

    private static final Logger log = LoggerFactory.getLogger(PlanChanges.class);
    /** A subscription or order made for a change and left unpaid or unapproved is offered again for this long. */
    static final Duration REUSE_FOR = SubscriptionService.REUSE_FOR;
    static final Duration CREATING_FOR = SubscriptionService.CREATING_FOR;
    /** An approval Razorpay hasn't confirmed by webhook after this long is asked about. */
    static final Duration ASK_AFTER = Duration.ofMinutes(5);
    static final int BATCH = 50;
    /** A refund taken by a server is left to it this long before another try. */
    static final Duration REFUND_RETRY = Duration.ofMinutes(10);
    /** A refund tried this many times (or failed by Razorpay once) is on the admin website's failing list. */
    public static final int REFUND_ALERT_TRIES = 3;
    /** The owner is reminded to finish a change this long before it closes (25 hours before the next charge). */
    static final Duration REMIND_BEFORE = Duration.ofHours(48);
    /** A round stops after this, well inside its 4-minute lease. */
    static final Duration ROUND = Duration.ofMinutes(3);
    private static final Set<String> STATUSES = Set.of("CREATED", "AUTHENTICATED", "ACTIVE", "PENDING", "HALTED",
            "CANCELLED", "COMPLETED", "EXPIRED", "PAUSED");
    private static final Set<String> OVER = Set.of("CANCELLED", "COMPLETED", "EXPIRED");

    /** The step the app opens. */
    public enum Step {
        /** a one-off payment of the difference (Razorpay's checkout with {@code difference}) */
        PAY_DIFFERENCE,
        /** the new AutoPay's approval (Razorpay's checkout with {@code autoPay}) */
        APPROVE_AUTOPAY,
        /** nothing more: done (a card's AutoPay updated, nothing to pay) */
        DONE
    }

    /** Razorpay's checkout for the difference: an order. */
    public record OrderCheckout(String keyId, String orderId, long amountPaise, String name, String description,
                                String image, String themeColor, SubscriptionService.Prefill prefill,
                                boolean testMode) {
    }

    /**
     * What the app shows and opens for a plan change.
     * @param kind         UPGRADE, DOWNGRADE, SAME (a pick at the same level: undoing a waiting downgrade), TRIAL (in
     *                     the free trial: nothing to pay, the trial goes on)
     * @param amountRupees paid now (the quote, rounded down); 0 when nothing is
     * @param exact        the quote before rounding down ("433.33"), for the sum line
     * @param from         the next payment date: the new price's first charge (a downgrade's start)
     * @param priceRupees  the new plan's monthly price
     * @param approveBy    by when the change must be finished (the new AutoPay approved): 25 hours before the next
     *                     charge; after that it is dropped
     */
    public record PlanCheckout(UUID changeId, String plan, String kind, Step step, int amountRupees, int diffRupees,
                               int daysLeft, int cycleDays, String exact, Instant from, int priceRupees,
                               Instant approveBy, OrderCheckout difference, SubscriptionService.Checkout autoPay) {
    }

    /**
     * A change waiting, for the subscription's view: {@code approveBy} as in PlanCheckout; {@code card}: a card's
     * AutoPay changed in place (no new approval, nothing "stopped").
     */
    public record Waiting(UUID id, String plan, String status, int amountRupees, int daysLeft, int cycleDays,
                          Instant from, Instant approveBy, Instant startedAt, boolean card) {
    }

    private final SubscriptionStore store;
    private final PlanChangeStore changes;
    private final PaymentFollowUpStore queue;
    private final PlanCatalog catalog;
    private final PlanCheck planCheck;
    private final RazorpayGateway razorpay;
    private final ShopMemberRepository members;
    private final PaymentLedger ledger;
    private final PlayReports reports;
    private final PlayReportStore reportStore;
    private final GooglePlay googlePlay;
    private final Notifications notifications;
    private final JobLeases leases;
    private final TransactionTemplate transactions;
    private final TransactionTemplate ownTransaction;
    private final Clock clock;
    private final boolean jobs;
    private final String logoUrl;

    public PlanChanges(SubscriptionStore store, PlanChangeStore changes, PlanCatalog catalog, PlanCheck planCheck,
                       RazorpayGateway razorpay,
                       ShopMemberRepository members, PaymentLedger ledger, PlayReports reports,
                       PlayReportStore reportStore, GooglePlay googlePlay, PaymentFollowUpStore queue,
                       PaymentFollowUps followUps, Notifications notifications, JobLeases leases, PlatformTransactionManager transactions,
                       Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs,
                       @Value("${app.subscriptions.logo-url:https://partner.clozest.in/icon-512.png}") String logoUrl) {
        this.store = store;
        this.changes = changes;
        this.queue = queue;
        this.followUps = followUps;
        this.catalog = catalog;
        this.planCheck = planCheck;
        this.razorpay = razorpay;
        this.members = members;
        this.ledger = ledger;
        this.reports = reports;
        this.reportStore = reportStore;
        this.googlePlay = googlePlay;
        this.notifications = notifications;
        this.leases = leases;
        this.transactions = new TransactionTemplate(transactions);
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.jobs = jobs;
        this.logoUrl = logoUrl;
    }

    /** Tanvi's P8: where the calls to Razorpay after a commit go (in the background). */
    private final PaymentFollowUps followUps;

    /** What change() decided under the lock: the change, and what this server must ask Razorpay for (if anything). */
    private record Decided(Change change, Step step, boolean create, Instant markedAt, String liveSubscription) {
    }

    /**
     * POST /shops/me/subscription/plan (owner): change to {@code planName}. 400 VALIDATION_FAILED for a
     * plan that isn't one; 409 PLAN_NOT_OFFERED (its Razorpay plan isn't set up), PLAN_UNCHANGED, PLAN_CHANGE_WAITING
     * (another change in progress: its plan and startedAt), PLAN_CHANGE_TOO_CLOSE (chargeOn, changesFrom),
     * PLAN_CHANGE_UNPAID, PLAN_CHANGE_NEEDS_AUTOPAY, PLAN_CHANGE_IN_GOOGLE_PLAY, PAYMENT_STARTING; 403 OWNER_ONLY; 409
     * SUBSCRIPTION_NOT_STARTED; 503 SUBSCRIPTIONS_OFF, PAYMENTS_UNAVAILABLE.
     */
    public PlanCheckout change(UUID userId, String planName) {
        return change(userId, planName, null);
    }

    /**
     * As above, from the Play Store app after the owner picked Razorpay on Google's choice screen (user choice
     * billing): {@code appToken} is the externalTransactionToken Google gave the app for this upgrade or downgrade;
     * the change's payments are reported to Google with it (PlayReports). Null from the website. 503
     * IN_APP_PAYMENTS_OFF while Google Play isn't set up on the server (nothing could be reported); 400
     * VALIDATION_FAILED when it isn't Google's token, or when it was used already (another change's, a salon's
     * subscription's, or in a report to Google: Google takes each token for one purchase only).
     */
    public PlanCheckout change(UUID userId, String planName, String appToken) {
        if (appToken != null && !googlePlay.configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "IN_APP_PAYMENTS_OFF",
                    "Paying in the app isn't available yet.");
        }
        if (appToken != null && !GooglePlay.externalToken(appToken)) {
            throw badToken("is not Google's token");
        }
        ShopMember owner = owner(userId);
        UUID shopId = owner.getShopId();
        Plan to = Plan.of(planName).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "Some fields are not valid", Map.of("plan", "is not START, GROW or PRO")));
        if (!catalog.offered(to)) {
            throw new ApiException(HttpStatus.CONFLICT, "PLAN_NOT_OFFERED", "This plan isn't available yet.");
        }
        String keyId = razorpay.keyId();   // 503 SUBSCRIPTIONS_OFF before anything else
        planCheck.require(to);   // its Razorpay plan is monthly at its price (else 409 PLAN_NOT_OFFERED)
        // A card's AutoPay is changed in place: Razorpay says how the live one pays (asked before any lock)
        Row before = store.find(shopId).orElseThrow(PlanChanges::notStarted);
        boolean card = before.subscriptionId() != null && before.autoPaySetUp()
                && razorpay.subscription(before.subscriptionId()).card();
        Instant now = now();
        Decided d;
        try {
            d = transactions.execute(s -> {
                Decided decided = decide(shopId, to, card, now);
                if (appToken != null) {
                    saveAppToken(decided.change().id(), appToken);   // the latest choice screen's token
                }
                return decided;
            });
        } catch (DuplicateKeyException e) {
            // Another change took the same token at the same moment (ux_salon_plan_changes_app_token)
            if (String.valueOf(e.getMessage()).contains("ux_salon_plan_changes_app_token")) {
                throw badToken("was used already");
            }
            throw e;
        }
        if (d == null) {
            throw unavailable();
        }
        Change c = d.change();
        try {
            if (d.step() == Step.PAY_DIFFERENCE && d.create()) {
                String orderId = razorpay.createOrder(shopId, c.id(), c.amountPaise());
                saved(Boolean.TRUE.equals(transactions.execute(s -> {
                    store.lock(shopId);
                    return changes.saveOrder(c.id(), orderId, d.markedAt(), now());
                })), null);
            } else if (d.step() == Step.APPROVE_AUTOPAY && d.create()) {
                RazorpayGateway.Created created = razorpay.createSubscription(shopId, c.periodEnd(),
                        catalog.razorpayPlan(to), c.id(), now().plus(SubscriptionService.AUTHORISE_FOR));
                saved(Boolean.TRUE.equals(transactions.execute(s -> {
                    store.lock(shopId);
                    return changes.saveSubscription(c.id(), created.id(), d.markedAt(), now());
                })), created.id());
            } else if (d.step() == Step.DONE && d.create()) {
                updateCard(c, d.liveSubscription(), transactions);
            }
        } catch (RuntimeException e) {
            if (d.create()) {
                transactions.executeWithoutResult(s -> changes.clearCreating(c.id(), d.markedAt(), now()));
            }
            throw e;
        }
        Change done = changes.find(c.id()).orElseThrow();
        return checkout(userId, keyId, done, d.step(), to);
    }

    /**
     * The change's token from the Play Store app (the salon's row locked): the same token again on the same change (a
     * step-2 tap) is kept; a token used anywhere else is refused (400 VALIDATION_FAILED), so a token never reports two
     * purchases, nor another salon's. Once the change's own token is in a report to Google (its difference paid), the
     * change keeps it whatever comes later: a step-2 tap that opened Google's choice screen again brings a new token,
     * but the upgrade was reported already, and the new AutoPay's charges must name that report.
     */
    private void saveAppToken(UUID changeId, String token) {
        Optional<String> had = changes.appToken(changeId);
        if (token.equals(had.orElse(null))) {
            return;
        }
        if (had.isPresent() && reportStore.tokenReported(had.get())) {
            return;   // the upgrade is at Google with the first token; the new one is never stored or reported
        }
        if (changes.tokenTakenByOther(token, changeId) || store.tokenOnASubscription(token)
                || reportStore.tokenReported(token)) {
            throw badToken("was used already");
        }
        changes.saveAppToken(changeId, token);
    }

    private static ApiException badToken(String why) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of("externalTransactionToken", why));
    }

    /** Under the salon's lock: refuse, reuse the waiting change, or open a new one. */
    private Decided decide(UUID shopId, Plan to, boolean card, Instant now) {
        Row r = store.lock(shopId).orElseThrow(PlanChanges::notStarted);
        String blocked = PlanRules.blocked(r, now);
        if (blocked != null) {
            throw refused(blocked, r);
        }
        Optional<Change> waiting = changes.waiting(shopId);
        if (waiting.isPresent()) {
            Change w = waiting.get();
            if (w.startedAt() != null && !w.toPlan().equals(to.name())) {
                throw inProgress(w);
            }
            if (w.toPlan().equals(to.name())) {
                if ("APPROVED".equals(w.status())) {
                    throw inProgress(w);
                }
                if (w.creatingSince() != null && w.creatingSince().isAfter(now.minus(CREATING_FOR))) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_STARTING",
                            "The payment screen is opening. Please wait a moment.").retryAfter(5);
                }
                boolean fresh = w.createdAt().isAfter(now.minus(REUSE_FOR));
                if ("PAID".equals(w.status()) || fresh) {
                    Step step = step(w);
                    boolean create = needsCreate(w, step);
                    if (create) {
                        changes.markCreating(w.id(), now);
                    }
                    return new Decided(changes.find(w.id()).orElseThrow(), step, create, now, r.subscriptionId());
                }
            }
            // Nothing happened on it (or an hour went by): replaced, and its AutoPay cancelled so it can't be approved
            replace(w, now);
        }
        boolean trial = PlanRules.inTrial(r);
        Plan paid = trial ? null : PlanRules.paidPlan(r);
        if (r.autoPaySetUp() && PlanRules.autoPayPlan(r) == to && (trial || paid.includes(to))) {
            throw new ApiException(HttpStatus.CONFLICT, "PLAN_UNCHANGED", "This is your plan already.");
        }
        PlanQuote quote = trial ? PlanQuote.of(Plan.START, Plan.START, r.accessUntil(), now)
                : PlanQuote.of(paid, to, r.accessUntil(), now);
        boolean inPlace = card && r.subscriptionId() != null;
        // A two-step upgrade (UPI) needs time for step 2: none starts within an hour of the cutoff
        if (quote.amountRupees() > 0 && !inPlace && !now.isBefore(r.accessUntil()
                .minus(PlanRules.CHANGE_CLOSES_BEFORE).minus(PlanRules.TWO_STEPS_NEED))) {
            throw refused("PLAN_CHANGE_TOO_CLOSE", r);
        }
        UUID id = UUID.randomUUID();
        changes.open(id, shopId, paid == null ? null : paid.name(), to.name(), quote.amountPaise(), quote.daysLeft(),
                quote.cycleDays(), r.accessUntil(), inPlace ? "CARD" : "MANDATE", now);
        Change c = changes.find(id).orElseThrow();
        Step step = step(c);
        return new Decided(c, step, true, now, r.subscriptionId());
    }

    /** The step a waiting change is at. */
    private Step step(Change c) {
        boolean diffDue = "OPEN".equals(c.status()) && c.amountPaise() > 0;
        if (c.card()) {
            return diffDue ? Step.PAY_DIFFERENCE : Step.DONE;
        }
        return diffDue ? Step.PAY_DIFFERENCE : Step.APPROVE_AUTOPAY;
    }

    private static boolean needsCreate(Change c, Step step) {
        return switch (step) {
            case PAY_DIFFERENCE -> c.orderId() == null;
            case APPROVE_AUTOPAY -> c.subscriptionId() == null;
            case DONE -> true;   // a card's update still to make
        };
    }

    /** Saving what Razorpay made failed (something changed meanwhile): a subscription is cancelled, never offered. */
    private void saved(boolean ok, String subscriptionId) {
        if (!ok) {
            if (subscriptionId != null) {
                cancelNow(subscriptionId);
            }
            throw new ApiException(HttpStatus.CONFLICT, "SUBSCRIPTION_CHANGED",
                    "Your salon's subscription changed just now. Check the page again.");
        }
    }

    private PlanCheckout checkout(UUID userId, String keyId, Change c, Step step, Plan to) {
        SubscriptionService.Prefill prefill = store.contact(userId)
                .map(x -> new SubscriptionService.Prefill(nz(x.name()), nz(x.email()), nz(x.phone())))
                .orElse(new SubscriptionService.Prefill("", "", ""));
        Plan paid = Plan.of(c.fromPlan()).orElse(null);
        int diff = paid == null ? 0 : to.priceRupees() - paid.priceRupees();
        // From the quote kept with the change (never worked out again: past midnight it would differ)
        String exact = c.amountPaise() == 0 ? "0.00" : PlanQuote.exact(diff, c.daysLeft(), c.cycleDays());
        String kind = paid == null ? "TRIAL" : diff > 0 ? "UPGRADE" : diff < 0 ? "DOWNGRADE" : "SAME";
        Step shown = "DONE".equals(c.status()) ? Step.DONE : step;
        int amount = (int) (c.amountPaise() / 100);
        OrderCheckout order = shown == Step.PAY_DIFFERENCE ? new OrderCheckout(keyId, c.orderId(), c.amountPaise(),
                "Clozest", "Upgrade to " + label(to) + ": ₹" + amount + " for the rest of this month", logoUrl,
                SubscriptionService.THEME_COLOR, prefill, razorpay.testMode()) : null;
        SubscriptionService.Checkout autoPay = shown == Step.APPROVE_AUTOPAY ? new SubscriptionService.Checkout(keyId,
                c.subscriptionId(), "Clozest", label(to) + ": ₹" + to.priceRupees() + " a month, first payment on "
                + SubscriptionService.day(c.periodEnd()), logoUrl, SubscriptionService.THEME_COLOR, prefill,
                c.periodEnd(), razorpay.testMode()) : null;
        return new PlanCheckout(c.id(), to.name(), kind, shown, amount, diff, c.daysLeft(), c.cycleDays(), exact,
                c.periodEnd(), to.priceRupees(), c.periodEnd().minus(PlanRules.CHANGE_CLOSES_BEFORE), order, autoPay);
    }

    /**
     * POST /shops/me/subscription/plan/difference (owner): the order checkout's signed answer. The difference is
     * applied at once (its webhook then changes nothing). 400 PAYMENT_NOT_CONFIRMED when it doesn't check out.
     */
    public void differencePaid(UUID userId, UUID changeId, String orderId, String paymentId, String signature) {
        ShopMember owner = owner(userId);
        if (!razorpay.orderSigned(orderId, paymentId, signature)) {
            throw notConfirmed();
        }
        Change asked = changes.find(changeId).filter(x -> x.shopId().equals(owner.getShopId()))
                .filter(x -> orderId.equals(x.orderId())).orElseThrow(PlanChanges::notConfirmed);
        // The payment itself, as Razorpay has it: this order's, for the amount quoted, and captured (an authorized
        // one is captured now, as an account that doesn't capture on its own leaves it)
        RazorpayGateway.Payment payment = razorpay.payment(paymentId);
        if (!orderId.equals(payment.orderId()) || payment.amountPaise() != asked.amountPaise()) {
            throw notConfirmed();
        }
        if ("authorized".equals(payment.status())) {
            razorpay.capture(paymentId, payment.amountPaise());
            // Applied only once Razorpay says it is captured (asked again)
            if (!"captured".equals(razorpay.payment(paymentId).status())) {
                throw notConfirmed();
            }
        } else if (!"captured".equals(payment.status())) {
            throw notConfirmed();
        }
        Instant now = now();
        transactions.executeWithoutResult(s -> {
            Row r = store.lock(owner.getShopId()).orElseThrow(PlanChanges::notStarted);
            Change c = changes.find(changeId).orElseThrow(PlanChanges::notConfirmed);
            applyDifference(c, r, paymentId, payment.amountPaise(), payment.feePaise(), payment.createdAt(), now);
        });
    }

    /**
     * payment.authorized for a plan change's order (outside any transaction): captured at Razorpay (its captured
     * event then applies it). Null when the order isn't a plan change's.
     */
    public String captureIfOurs(String orderId, JsonNode payment) {
        if (changes.byOrder(orderId).isEmpty()) {
            return null;
        }
        String paymentId = payment.path("id").asString("");
        long amount = payment.path("amount").asLong(0);
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}") || amount <= 0 || !razorpay.keysSet()) {
            return "IGNORED";
        }
        // Tanvi's P8: kept (payment_follow_ups) and asked in the background, so the webhook answers at once; the job
        // asks again until Razorpay has it captured
        Instant now = now();
        transactions.executeWithoutResult(s -> {
            queue.add(PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE, paymentId, null, orderId, null, amount, now);
            afterCommit(() -> ownTransaction.execute(t ->
                    queue.claimOne(PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE, paymentId, now())).ifPresent(this::captureNow));
        });
        return "CAPTURE_ASKED";
    }

    /**
     * Asks Razorpay to capture a claimed payment_follow_ups row; never throws (the job tries again). Siddharth's G5:
     * only while its change is still OPEN (waiting for this difference). A change replaced, dropped or paid meanwhile
     * (or none) would only be refunded once captured, so it is not captured: Razorpay refunds a payment left
     * authorised to the owner by itself, once the account's capture timeout has passed (3 days by default, set in
     * Razorpay's Dashboard, Payment Capture Settings: razorpay.com/docs/payments/refunds/auto-refunds). The row is
     * done. A paid change was captured already, by the payment that paid it.
     */
    boolean captureNow(PaymentFollowUpStore.Due c) {
        Optional<Change> change = c.razorpayOrderId() == null ? Optional.empty() : changes.byOrder(c.razorpayOrderId());
        if (change.isEmpty() || !"OPEN".equals(change.get().status())) {
            ownTransaction.executeWithoutResult(s -> queue.done(c, now()));
            log.info("Not capturing payment {}: its plan change is {} (Razorpay refunds it uncaptured)", c.refId(),
                    change.map(Change::status).orElse("not found"));
            return true;
        }
        try {
            // Nikhil's F3: "already captured" is done, never a "capture it by hand" ERROR
            razorpay.captureOrConfirm(c.refId(), c.amountPaise());
            ownTransaction.executeWithoutResult(s -> queue.done(c, now()));
            return true;
        } catch (RuntimeException e) {
            Boolean failed = ownTransaction.execute(s -> queue.notDone(c, now()));
            if (Boolean.TRUE.equals(failed)) {
                log.error("Couldn't capture plan-change payment {} after {} tries: capture it by hand in Razorpay, or "
                        + "it is refunded to the owner by Razorpay", c.refId(), c.attempts());
            } else {
                log.warn("Couldn't capture payment {} now; will try again", c.refId());
            }
            // Imran's F6: Razorpay not answering (a connection error, 5xx or 429: ApiException) stops the round;
            // a refusal of this one payment (UnknownToRazorpay) doesn't
            return !(e instanceof ApiException);
        }
    }

    /** The captures still to ask (the job's round, every minute); returns how many it asked. */
    public int retryCaptures(int limit) {
        if (!razorpay.keysSet()) {
            return 0;
        }
        // G2: a claim gone stale after its last try is given up (done by hand), never taken again
        List<PaymentFollowUpStore.Due> failed = ownTransaction.execute(s ->
                queue.failStale(PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE, now()));
        for (PaymentFollowUpStore.Due f : failed == null ? List.<PaymentFollowUpStore.Due>of() : failed) {
            log.error("Couldn't capture plan-change payment {} after {} tries (its server stopped each time): capture "
                    + "it by hand in Razorpay, or it is refunded to the owner by Razorpay", f.refId(), f.attempts());
        }
        List<PaymentFollowUpStore.Due> due = ownTransaction.execute(s ->
                queue.claim(PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE, now(), limit));
        if (due == null) {
            return 0;
        }
        for (int i = 0; i < due.size(); i++) {
            if (!captureNow(due.get(i))) {
                // Imran's F6: Razorpay isn't answering: the rest go back untried (their try not counted), as recheck
                List<PaymentFollowUpStore.Due> rest = due.subList(i + 1, due.size());
                ownTransaction.executeWithoutResult(s -> rest.forEach(queue::release));
                log.warn("Razorpay isn't answering: {} captures wait for the next round", rest.size());
                return i + 1;
            }
        }
        return due.size();
    }

    /** The refunds still due (the job's round, every minute), each claimed before it is sent. */
    public int retryRefunds(int limit) {
        if (!razorpay.keysSet()) {
            return 0;
        }
        List<PlanChangeStore.RefundDue> due = changes.refundsDue(now().minus(REFUND_RETRY), limit);
        for (int i = 0; i < due.size(); i++) {
            if (!refundNow(due.get(i).paymentId(), due.get(i).amountPaise())) {
                // Imran's re-check 3: Razorpay isn't answering: the rest wait for the next round. Each is claimed
                // only as it is sent (claimRefund), so those untried are untouched: their try isn't counted
                log.warn("Razorpay isn't answering: {} refunds wait for the next round", due.size() - i - 1);
                return i + 1;
            }
        }
        return due.size();
    }

    /**
     * POST /shops/me/subscription/plan/confirm (owner): the new AutoPay's signed answer. Approved, not yet the salon's:
     * Razorpay's webhook (subscription.authenticated) makes it so, and only then is the old one cancelled. 400
     * PAYMENT_NOT_CONFIRMED when it doesn't check out.
     */
    public void approved(UUID userId, UUID changeId, String paymentId, String subscriptionId, String signature) {
        ShopMember owner = owner(userId);
        if (!razorpay.checkoutSigned(paymentId, subscriptionId, signature)) {
            throw notConfirmed();
        }
        Instant now = now();
        transactions.executeWithoutResult(s -> {
            Row r = store.lock(owner.getShopId()).orElseThrow(PlanChanges::notStarted);
            Change c = changes.find(changeId).filter(x -> x.shopId().equals(r.shopId()))
                    .filter(x -> subscriptionId.equals(x.subscriptionId())).orElseThrow(PlanChanges::notConfirmed);
            if (!c.waiting()) {
                return;   // done already (the webhook came first), or replaced: nothing more
            }
            changes.approved(c.id(), now);
        });
    }

    /**
     * The difference was paid (the order's signed answer or webhook), the salon's row locked. Applied once per
     * payment. Only while the change still waits for it, for the amount quoted and the month quoted for; otherwise the
     * payment is refunded in full (a payment finished after the change was replaced, or after that month's charge).
     */
    String applyDifference(Change c, Row r, String paymentId, long amountPaise, Long feePaise, Instant at,
                           Instant now) {
        if (paymentId.equals(c.paymentId())) {
            return "DUPLICATE";
        }
        Plan to = Plan.of(c.toPlan()).orElseThrow();
        PaymentLedger.Source source = r.subscriptionId() == null ? PaymentLedger.Source.WEBSITE
                : ledger.razorpaySource(r.shopId(), r.subscriptionId());
        boolean added = ledger.charge(new PaymentLedger.Charge(r.shopId(), source, paymentId, amountPaise, feePaise,
                at, c.periodEnd(), razorpay.testMode(), false, to.name(), PaymentLedger.DIFFERENCE,
                r.subscriptionId()), now);
        boolean ok = c.paymentId() == null && "OPEN".equals(c.status()) && amountPaise == c.amountPaise()
                && c.periodEnd().equals(r.paidUntil()) && now.isBefore(c.periodEnd());
        if (!ok) {
            if (added || c.paymentId() != null) {
                refundAndAlert(r.shopId(), paymentId, amountPaise, "LATE_DIFFERENCE", now);
            }
            changes.notePayment(c.id(), paymentId, at);   // so the Subscription screen can say it goes back
            return "REFUNDING";
        }
        changes.paid(c.id(), paymentId, at, now);
        store.upgradePaidMonth(r.shopId(), to.name(), c.periodEnd(), now);
        Optional<String> appToken = changes.appToken(c.id());
        if (appToken.isPresent()) {
            // Paid inside the Play Store app (user choice billing): a new purchase at Google, with this change's token
            reports.recordChangeFromApp(r.shopId(), r.subscriptionId(), appToken.get(), paymentId, amountPaise, at,
                    now);
        } else if (r.subscriptionId() != null) {
            // A Play Store app's Razorpay (user choice billing): this payment is reported to Google too
            reports.recordFromApp(r.shopId(), r.subscriptionId(), paymentId, amountPaise, at, now);
        }
        if (c.card()) {
            Change paidChange = changes.find(c.id()).orElseThrow();
            String live = r.subscriptionId();
            afterCommit(() -> updateCardQuietly(paidChange, live));
        }
        return "DIFFERENCE_PAID";
    }

    /**
     * A Razorpay event about a subscription that isn't the salon's (in the webhook's transaction, after its id was
     * seen once): a waiting change's new subscription. Returns PROMOTED when it is the salon's now (by this event, or
     * another server's a moment before: the caller goes on with it as the salon's own), another result when it was
     * handled here, or null when it isn't a waiting change's (the caller treats it as a subscription the salon no
     * longer has).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String onSubscriptionEvent(String event, String subscriptionId, String status, Instant at, Instant now) {
        Optional<Change> found = changes.bySubscription(subscriptionId);
        if (found.isEmpty()) {
            return null;
        }
        Optional<Row> locked = store.lock(found.get().shopId());
        if (locked.isEmpty()) {
            return null;
        }
        Row r = locked.get();
        Change c = changes.find(found.get().id()).orElseThrow();
        if ("DONE".equals(c.status())) {
            return subscriptionId.equals(r.subscriptionId()) ? "PROMOTED" : null;
        }
        if (!c.waiting()) {
            return null;   // replaced or dropped: cancelled (if still live) and its money credited by the caller
        }
        boolean charged = "subscription.charged".equals(event);
        boolean approved = charged || "subscription.authenticated".equals(event)
                || "subscription.activated".equals(event);
        if (!approved) {
            if (OVER.contains(status)) {
                changes.end(c.id(), "DROPPED", now);
                tellDropped(r.shopId(), c, now);
                return "CHANGE_DROPPED";
            }
            return "CHANGE_WAITING";
        }
        if (!charged && r.playRenewing(now)) {
            // Google Play renews the salon's subscription: a Razorpay one would charge twice (as the webhook does)
            changes.end(c.id(), "DROPPED", now);
            cancelAfterCommit(subscriptionId, r.shopId(), now);
            tellDroppedForPlay(r.shopId(), c, now);
            return "CHANGE_DROPPED";
        }
        if (!charged && !now.isBefore(c.periodEnd().minus(PlanRules.CHANGE_CLOSES_BEFORE))) {
            // Approved too late: the old AutoPay's notice for that charge has gone. Never two for the same month
            changes.end(c.id(), "DROPPED", now);
            cancelAfterCommit(subscriptionId, r.shopId(), now);
            tellDropped(r.shopId(), c, now);
            log.info("Salon {}'s plan change was approved within 25 hours of its next charge: cancelled",
                    r.shopId());
            return "CHANGE_TOO_LATE";
        }
        promote(c, r, STATUSES.contains(status) ? status : "AUTHENTICATED", at, now);
        return "PROMOTED";
    }

    /** The change's subscription becomes the salon's; the old one is cancelled after the commit (row locked). */
    private void promote(Change c, Row r, String status, Instant at, Instant now) {
        String old = r.subscriptionId();
        boolean oldLive = old != null && !old.equals(c.subscriptionId()) && !OVER.contains(r.razorpayStatus());
        boolean app = old != null && store.openedInApp(r.shopId(), old);
        // Made in the Play Store app with its own token: the new subscription's charges are reported with it
        Optional<String> token = changes.appToken(c.id());
        store.promote(r.shopId(), c.subscriptionId(), c.toPlan(), c.subscriptionMadeAt(), status, at, app,
                token.orElse(null), now);
        // Tanvi's P6: made through Google's choice screen: reported to Google now, as a ₹0 first transaction
        token.ifPresent(t -> reports.recordChangeStart(r.shopId(), c.id(), c.subscriptionId(), t, now));
        changes.end(c.id(), "DONE", now);
        if (oldLive) {
            cancelAfterCommit(old, r.shopId(), now);
        }
    }

    /**
     * A Razorpay payment or order event (in the webhook's transaction, after its id was seen once): a plan change's
     * difference. Returns what happened, or null when the order isn't a plan change's (kirana's, say).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String onOrderEvent(String event, String orderId, JsonNode payment, Instant at, Instant now) {
        Optional<Change> found = changes.byOrder(orderId);
        if (found.isEmpty()) {
            return null;
        }
        if (!"order.paid".equals(event) && !"payment.captured".equals(event)) {
            return "IGNORED";
        }
        String paymentId = payment.path("id").asString("");
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            return "IGNORED";
        }
        Row r = store.lock(found.get().shopId()).orElse(null);
        if (r == null) {
            return "IGNORED";
        }
        Change c = changes.find(found.get().id()).orElseThrow();
        JsonNode fee = payment.path("fee");
        Instant paidAt = payment.has("created_at") ? Instant.ofEpochSecond(payment.path("created_at").asLong()) : at;
        return applyDifference(c, r, paymentId, payment.path("amount").asLong(0), fee.isNumber() ? fee.asLong() : null,
                paidAt, now);
    }

    /**
     * A payment to give back in full (two charges for the same month, a difference paid too late), in the caller's
     * transaction: kept once, refunded right after the commit (the job tries again until Razorpay takes it), and
     * logged as an ERROR so a person looks at how it happened.
     */
    void refundAndAlert(UUID shopId, String paymentId, long amountPaise, String reason, Instant now) {
        if (amountPaise <= 0 || !changes.refundDue(paymentId, shopId, amountPaise, reason, now)) {
            return;
        }
        log.error("Salon {} paid {} paise it shouldn't have ({}): payment {} is refunded in full; check how it "
                + "happened", shopId, amountPaise, reason, paymentId);
        afterCommit(() -> refundNow(paymentId, amountPaise));
    }

    /**
     * Sends a refund still due, once at a time: taken first (claimRefund; another server's or this job's try within
     * {@link #REFUND_RETRY} is left alone), then Razorpay (which checks the payment before and after, and takes the
     * payment id as its receipt). Refused or not answered: due again after {@link #REFUND_RETRY}.
     */
    /** Siddharth's J4: how far back the nightly backstop looks at refunds taken as done. */
    static final Duration BACKSTOP_WINDOW = Duration.ofDays(14);
    /**
     * Razorpay's refund states that mean the money went back or is going back. Its refund entity has only pending,
     * processed and failed (razorpay.com/docs/api/refunds/entity): there is no "created".
     */
    private static final java.util.Set<String> AT_RAZORPAY = java.util.Set.of("processed", "pending");

    /**
     * Siddharth's J4, the nightly backstop (PaymentFollowUpJob): a refund we made is taken as done when Razorpay
     * takes it, and only its refund.failed webhook makes it due again. If that webhook is lost (we were down past
     * Razorpay's 24 hours of retries), a refund that then failed would stay "done". So each night the refunds taken
     * as done in the last 14 days (not settled by hand) are read at Razorpay, {@code batch} at a time, and one is due
     * again (as refund.failed makes it), with an ERROR, by {@link #stillRefunded}. A payment Razorpay doesn't know is
     * left as it is (a WARN). Stops at Razorpay's first silence (the rest next night). Returns how many were made due
     * again.
     */
    public int recheckRefunded(int batch) {
        if (!razorpay.keysSet()) {
            return 0;
        }
        Instant since = now().minus(BACKSTOP_WINDOW);
        int reopened = 0;
        String after = "";
        while (true) {
            String from = after;
            List<PlanChangeStore.Refunded> page = ownTransaction.execute(s -> changes.refundedSince(since, from, batch));
            if (page == null || page.isEmpty()) {
                return reopened;
            }
            for (PlanChangeStore.Refunded r : page) {
                List<RazorpayGateway.Refund> there;
                try {
                    there = razorpay.refunds(r.paymentId());
                } catch (RazorpayGateway.UnknownToRazorpay e) {
                    log.warn("Refund backstop: Razorpay doesn't know payment {}; left as it is", r.paymentId());
                    continue;
                } catch (ApiException e) {
                    log.warn("Razorpay isn't answering: the refund backstop stops; the rest are looked at next night");
                    return reopened;
                }
                if (!stillRefunded(r, there)
                        && Boolean.TRUE.equals(ownTransaction.execute(s -> changes.reopenRefunded(r.paymentId())))) {
                    reopened++;
                    log.error("Refund of payment {} was taken as done but Razorpay has no processed or pending refund "
                            + "of ours for it (its refund.failed lost?): it is tried again; see Admin > Payments > "
                            + "Refunds failing", r.paymentId());
                }
            }
            if (page.size() < batch) {
                return reopened;
            }
            after = page.get(page.size() - 1).paymentId();
        }
    }

    /**
     * Nikhil's backstop precision: whether a refund taken as done still is. Our refund is the one with our last
     * receipt (paymentId-N, PlanChangeStore.receipt): when Razorpay has it, only its own state counts (processed or
     * pending), so a part refund made by hand in the dashboard never hides ours having failed. When Razorpay has none
     * with that receipt, the row was done by refunds made elsewhere (the dashboard, Deepak's 4): it still is while
     * Razorpay's processed and pending refunds of the payment cover the amount.
     */
    static boolean stillRefunded(PlanChangeStore.Refunded r, List<RazorpayGateway.Refund> there) {
        String ours = PlanChangeStore.receipt(r.paymentId(), r.failures());
        List<RazorpayGateway.Refund> mine = there.stream().filter(x -> ours.equals(x.receipt())).toList();
        if (!mine.isEmpty()) {
            return mine.stream().anyMatch(x -> AT_RAZORPAY.contains(x.status()));
        }
        long covered = there.stream().filter(x -> AT_RAZORPAY.contains(x.status()))
                .mapToLong(RazorpayGateway.Refund::amountPaise).sum();
        return r.amountPaise() > 0 && covered >= r.amountPaise();
    }

    /**
     * Claims and sends one refund. Returns false only when Razorpay didn't answer (503: the job's round stops there);
     * a refusal, a part-paid or a waiting one, or one not claimed (another server has it) is true.
     */
    private boolean refundNow(String paymentId, long amountPaise) {
        Instant now = now();
        Optional<Integer> failures = ownTransaction.execute(s -> changes.claimRefund(paymentId, now,
                now.minus(REFUND_RETRY)));
        if (failures == null || failures.isEmpty()) {
            return true;
        }
        String receipt = PlanChangeStore.receipt(paymentId, failures.get());
        try {
            String reason = ownTransaction.execute(s -> changes.refundReason(paymentId).orElse(null));
            RazorpayGateway.RefundAnswer answer = razorpay.refund(paymentId, amountPaise, receipt, reason);
            RazorpayGateway.RefundResult result = answer.result();
            if (result == RazorpayGateway.RefundResult.PART_PAID) {
                // Part of it refunded at Razorpay already (its dashboard): never asked again in full (Razorpay would
                // refuse, or it would pay twice); on the failing list as part-paid, the rest refunded there by hand.
                // J2: the figure is the one refund() read; the ERROR only when it changes (not every 10 minutes)
                long going = answer.atRazorpayPaise();
                Boolean changed = ownTransaction.execute(s -> changes.paidElsewhere(paymentId, going));
                if (Boolean.TRUE.equals(changed)) {
                    log.error("Refund of payment {} is part-paid at Razorpay ({} of {} paise): refund the rest in "
                            + "Razorpay's dashboard; see Admin > Payments > Refunds failing", paymentId, going,
                            amountPaise);
                }
                return true;
            }
            if (result == RazorpayGateway.RefundResult.DONE) {
                ownTransaction.executeWithoutResult(s -> {
                    changes.refunded(paymentId, now());
                    // Tanvi's P2: an in-app payment's refund is reported to Google too (whatever its reason)
                    reports.recordRefund(paymentId, null, amountPaise, now(), now());
                });
            }
        } catch (ApiException | RazorpayGateway.UnknownToRazorpay e) {
            // The alert: from its 3rd try on, an ERROR each time, and it is on the admin website's failing list
            Integer tries = ownTransaction.execute(st -> changes.attempts(paymentId));
            if (failures.get() > 0 || tries != null && tries >= REFUND_ALERT_TRIES) {
                log.error("Refund of payment {} still isn't going through; see Admin > Payments > Refunds failing",
                        paymentId);
            } else {
                log.warn("Couldn't refund payment {} now; will try again", paymentId);
            }
            return !(e instanceof ApiException);
        }
        return true;
    }

    /** The payments of this salon kept to refund in full (refunded or not): "check payment again" compares them. */
    java.util.Set<String> refundsOf(UUID shopId) {
        return changes.refundsOf(shopId);
    }

    /** Why this payment is kept to refund (SAME_MONTH, LATE_DIFFERENCE, SHOP_CLOSED, AFTER_STOP), if it is. */
    java.util.Optional<String> refundReason(String paymentId) {
        return changes.refundReason(paymentId);
    }

    /** Whether this payment is one we refund in full (two charges for one month, a late difference). */
    boolean refunding(String paymentId) {
        return changes.refundKept(paymentId);
    }

    /**
     * refund.failed for one of our refunds (in the webhook's transaction): due again at once, and an ERROR. Null when
     * the payment isn't one we refund (kirana's, say).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String onRefundFailed(String paymentId) {
        if (!changes.refundFailed(paymentId)) {
            if (changes.settledByHand(paymentId)) {
                // Paid back by hand meanwhile: never tried again (that would pay twice)
                log.warn("Razorpay's refund of payment {} failed after a super admin settled it by hand: not tried "
                        + "again", paymentId);
                return "SETTLED_BY_HAND";
            }
            return null;
        }
        log.error("Razorpay's refund of payment {} failed: it is tried again; check it in the dashboard", paymentId);
        return "REFUND_FAILED";
    }

    /**
     * A waiting change is dropped and its new subscription cancelled (the row locked): the salon closes or changes
     * hands (no message), or Google Play renews it now ({@code tellOwner}: "your plan didn't change").
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void dropWaiting(UUID shopId, Instant now, boolean tellOwner) {
        changes.waiting(shopId).ifPresent(c -> {
            changes.end(c.id(), "DROPPED", now);
            if (c.subscriptionId() != null) {
                cancelAfterCommit(c.subscriptionId(), shopId, now);
            }
            if (tellOwner) {
                tellDroppedForPlay(shopId, c, now);
            }
        });
    }

    /**
     * A first AutoPay is being set up (SubscriptionService.checkout, the row locked): a change in progress refuses it
     * (409 PLAN_CHANGE_WAITING); one nothing happened on is replaced.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeCheckout(UUID shopId, Instant now) {
        Optional<Change> w = changes.waiting(shopId);
        if (w.isPresent()) {
            if (w.get().startedAt() != null) {
                throw inProgress(w.get());
            }
            replace(w.get(), now);
        }
    }

    /** The salon's waiting change, for its view (null when none). */
    /**
     * A plan change that was dropped with money on it, for this month's Subscription screen.
     * @param plan       the plan it was a change to
     * @param paidRupees what was paid (the difference)
     * @param money      KEPT: paid in time, so the higher plan runs to {@code until} and nothing is refunded (the
     *                   new AutoPay wasn't approved in time, so the old plan goes on from then); REFUNDING: paid after
     *                   the change was over, so it goes back in full (LATE_DIFFERENCE); REFUNDED: it went back
     * @param until      the end of the month it was for
     */
    public record Dropped(String plan, int paidRupees, Instant paidAt, String money, Instant until) {
    }

    /** See {@link Dropped}; null when there is none this month. */
    public Dropped dropped(UUID shopId, Instant now) {
        return changes.droppedWithMoney(shopId, now).map(c -> {
            Optional<PlanChangeStore.Refund> refund = changes.refund(c.paymentId());
            long paise = refund.map(PlanChangeStore.Refund::amountPaise).orElse(c.amountPaise());
            String money = refund.isEmpty() ? "KEPT" : refund.get().refundedAt() == null ? "REFUNDING" : "REFUNDED";
            return new Dropped(c.toPlan(), (int) (paise / 100), c.paidAt(), money, c.periodEnd());
        }).orElse(null);
    }

    public Waiting waiting(UUID shopId) {
        return changes.waiting(shopId).map(c -> new Waiting(c.id(), c.toPlan(), c.status(),
                (int) (c.amountPaise() / 100), c.daysLeft(), c.cycleDays(), c.periodEnd(),
                c.periodEnd().minus(PlanRules.CHANGE_CLOSES_BEFORE), c.startedAt(), c.card())).orElse(null);
    }

    private void replace(Change w, Instant now) {
        changes.end(w.id(), "REPLACED", now);
        if (w.subscriptionId() != null) {
            cancelAfterCommit(w.subscriptionId(), w.shopId(), now);
        }
    }

    // ---------- cards ----------

    /**
     * A card's AutoPay moves to the change's plan from its next charge, then the change is done ({@code tx}: its own
     * transaction when run right after another's commit).
     */
    private void updateCard(Change c, String liveSubscription, TransactionTemplate tx) {
        Plan to = Plan.of(c.toPlan()).orElseThrow();
        try {
            razorpay.changePlanAtCycleEnd(liveSubscription, catalog.razorpayPlan(to));
        } catch (RazorpayGateway.UnknownToRazorpay e) {
            if (!cantUpdate(e.description())) {
                // A refusal that may pass (another operation in progress, say): tried again, the change kept
                log.warn("Razorpay didn't change a card subscription now ({}); will try again", e.description());
                throw unavailable();
            }
            // Razorpay won't change this one in place: a new AutoPay instead, as for UPI
            log.warn("Razorpay can't change a card subscription in place ({}): a new AutoPay instead",
                    e.description());
            tx.executeWithoutResult(s -> {
                store.lock(c.shopId());
                changes.mandate(c.id(), now());
            });
            throw new ApiException(HttpStatus.CONFLICT, "SUBSCRIPTION_CHANGED",
                    "Your salon's subscription changed just now. Check the page again.");
        }
        tx.executeWithoutResult(s -> {
            Row r = store.lock(c.shopId()).orElseThrow();
            Change fresh = changes.find(c.id()).orElseThrow();
            if (fresh.waiting() && liveSubscription.equals(r.subscriptionId())) {
                store.setAutoPayPlan(r.shopId(), to.name(), liveSubscription, now());
                // Made in the Play Store app: the card's AutoPay is the app's from now on, with this change's token,
                // so its later charges are reported naming the change's report (as a promoted one's are)
                changes.appToken(c.id()).ifPresent(t -> {
                    store.saveAppBillingToken(r.shopId(), liveSubscription, t, now());
                    reports.recordChangeStart(r.shopId(), c.id(), liveSubscription, t, now());   // Tanvi's P6
                });
                changes.end(c.id(), "DONE", now());
                tellAutoPay(r.shopId(), to);
            }
        });
    }

    /**
     * Razorpay's refusal says this subscription can't be updated at all (its method or state), not that it can't be
     * now. Not proven against Razorpay's real wording: any other refusal is tried again.
     */
    static boolean cantUpdate(String description) {
        String d = description.toLowerCase(java.util.Locale.ROOT);
        return d.contains("cannot be updated") || d.contains("can not be updated") || d.contains("not supported")
                || d.contains("not allowed") || d.contains("update is not") || d.contains("only for card");
    }

    private void updateCardQuietly(Change c, String liveSubscription) {
        try {
            updateCard(c, liveSubscription, ownTransaction);
        } catch (ApiException e) {
            log.warn("A card's plan change wasn't made at Razorpay now; will try again");
        }
    }

    // ---------- the job ----------

    /** Every 5 minutes, also with the plans switched off (changes and refunds left waiting still finish). */
    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000)
    public void scheduled() {
        if (jobs && razorpay.keysSet()) {
            leases.runExclusively("plan-changes", Duration.ofMinutes(4), this::runOnce);
        }
    }

    /**
     * One round (called by the tests too): changes too close to their next charge are dropped and their new
     * subscriptions cancelled; approvals Razorpay hasn't confirmed for 5 minutes are asked about; card updates and
     * refunds not made yet are tried again. Returns how many changes it moved.
     */
    public int runOnce() {
        Instant now = now();
        long stopAt = System.nanoTime() + ROUND.toNanos();
        int moved = 0;
        List<Change> due = changes.dueBefore(now.plus(PlanRules.CHANGE_CLOSES_BEFORE), BATCH);
        for (Change c : due) {
            if (System.nanoTime() - stopAt > 0) {
                return moved;
            }
            Boolean dropped = transactions.execute(s -> {
                store.lock(c.shopId());
                Change fresh = changes.find(c.id()).orElseThrow();
                if (!fresh.waiting() || !changes.end(c.id(), "DROPPED", now)) {
                    return false;
                }
                if (fresh.subscriptionId() != null) {
                    cancelAfterCommit(fresh.subscriptionId(), c.shopId(), now);
                }
                tellDropped(c.shopId(), fresh, now);
                return true;
            });
            moved += Boolean.TRUE.equals(dropped) ? 1 : 0;
        }
        // About 48 hours before a change closes, one reminder to finish it
        for (Change c : changes.remindersDue(now.plus(PlanRules.CHANGE_CLOSES_BEFORE).plus(REMIND_BEFORE), BATCH)) {
            if (System.nanoTime() - stopAt > 0) {
                return moved;
            }
            if (c.card()) {
                continue;
            }
            transactions.executeWithoutResult(s -> {
                Optional<Row> row = store.lock(c.shopId());
                if (row.isPresent() && changes.reminded(c.id(), now)) {
                    Plan to = Plan.of(c.toPlan()).orElseThrow();
                    Instant by = c.periodEnd().minus(PlanRules.CHANGE_CLOSES_BEFORE);
                    // With AutoPay on, what happens if not: it goes on as before; without, only the deadline
                    boolean autoPay = row.get().autoPaySetUp();
                    tell(c.shopId(), "PLAN_CHANGE_REMIND", "Finish changing your plan",
                            "Finish changing to " + label(to) + " in Clozest by " + SubscriptionService.day(by)
                                    + (autoPay ? ". If you don't, your old AutoPay goes on as before."
                                    : ", before your next payment is due."), now,
                            Notifications.Text.of(autoPay ? "PLAN_CHANGE_REMIND" : "PLAN_CHANGE_REMIND_NOAUTOPAY",
                                    Map.of("plan", label(to), "day", SubscriptionService.dayValue(by))));
                }
            });
        }
        for (Change c : changes.approvedBefore(now.minus(ASK_AFTER), BATCH)) {
            if (System.nanoTime() - stopAt > 0) {
                return moved;
            }
            String status;
            try {
                status = razorpay.subscription(c.subscriptionId()).status();
            } catch (ApiException | RazorpayGateway.UnknownToRazorpay e) {
                log.warn("Razorpay didn't say about a plan change's approval now; will ask again");
                break;
            }
            if (!"AUTHENTICATED".equals(status) && !"ACTIVE".equals(status)) {
                continue;
            }
            String result = transactions.execute(s -> onSubscriptionEvent("subscription.authenticated",
                    c.subscriptionId(), status, now(), now()));
            if ("PROMOTED".equals(result)) {
                moved++;
                Plan to = Plan.of(c.toPlan()).orElseThrow();
                transactions.executeWithoutResult(s -> tellAutoPay(c.shopId(), to));
            }
        }
        for (Change c : changes.cardsToUpdate(BATCH)) {
            if (System.nanoTime() - stopAt > 0) {
                return moved;
            }
            store.find(c.shopId()).map(Row::subscriptionId).ifPresent(live -> updateCardQuietly(c, live));
        }
        for (PlanChangeStore.RefundDue r : changes.refundsDue(now.minus(REFUND_RETRY), BATCH)) {
            if (System.nanoTime() - stopAt > 0) {
                return moved;
            }
            if (!refundNow(r.paymentId(), r.amountPaise())) {
                break;   // Razorpay isn't answering: the rest wait for the next round (Imran's re-check 3)
            }
        }
        // Cancels still waiting (a replaced or dropped change's new AutoPay): every 5 minutes, not hourly
        for (String id : store.cancellationsDue(BATCH)) {
            if (System.nanoTime() - stopAt > 0) {
                return moved;
            }
            if (!cancelNow(id)) {
                break;
            }
        }
        return moved;
    }

    /**
     * "Your plan didn't change" to the owner: an unfinished change was dropped (not approved in time, approved too
     * late, or cancelled at Razorpay), with or without AutoPay on (a salon that paid a month and stopped AutoPay can
     * change too): neutral words that hold for each. Google Play renewing has its own (tellDroppedForPlay).
     */
    /** As {@link #tellDropped}, when Google Play now renews the salon (its plan is changed in the Play Store). */
    private void tellDroppedForPlay(UUID shopId, Change c, Instant now) {
        Plan to = Plan.of(c.toPlan()).orElseThrow();
        tell(shopId, "PLAN_CHANGE_DROPPED", "Your plan didn't change",
                "Your change to " + label(to) + " was cancelled because your plan is now paid through Google Play. "
                        + "To change your plan, use the Play Store.", now,
                Notifications.Text.of("PLAN_CHANGE_DROPPED_PLAY", Map.of("plan", label(to))));
    }

    private void tellDropped(UUID shopId, Change c, Instant now) {
        Plan to = Plan.of(c.toPlan()).orElseThrow();
        tell(shopId, "PLAN_CHANGE_DROPPED", "Your plan didn't change",
                "Your change to " + label(to) + " wasn't finished. Your plan and payments go on as before; you can "
                        + "change your plan again after your next payment.", now,
                Notifications.Text.of("PLAN_CHANGE_DROPPED", Map.of("plan", label(to))));
    }

    // ---------- helpers ----------

    private void cancelAfterCommit(String subscriptionId, UUID shopId, Instant now) {
        store.wantCancelled(subscriptionId, shopId, now);
        afterCommit(() -> cancelNow(subscriptionId));
    }

    /** Returns false only when Razorpay didn't answer (ApiException): a round stops there. */
    private boolean cancelNow(String subscriptionId) {
        try {
            if (razorpay.cancelSubscription(subscriptionId)) {
                ownTransaction.executeWithoutResult(s -> store.cancelled(subscriptionId));
            }
        } catch (RuntimeException e) {
            SubscriptionService.cancelNotDone(store, ownTransaction, subscriptionId, now());
            return !(e instanceof ApiException);
        }
        return true;
    }

    /** Tanvi's P8: after the commit, in the background (each of these is kept in its own queue until done). */
    private void afterCommit(Runnable r) {
        followUps.afterCommit(r);
    }

    /** "AutoPay is on: Clozest Pro, ₹1999 a month" to the owner (the plan named, as every plan message). */
    private void tellAutoPay(UUID shopId, Plan plan) {
        String price = in.apnidukan.common.notify.IndianRupees.format(plan.priceRupees());
        tell(shopId, "SUBSCRIPTION_AUTOPAY", "AutoPay is on", label(plan) + ": ₹" + price
                        + " will be paid each month by itself, until you stop it.", now(),
                SubscriptionService.text("SUBSCRIPTION_AUTOPAY", plan, Map.of("price", price)));
    }

    private void tell(UUID shopId, String type, String title, String body, Instant now, Notifications.Text text) {
        for (UUID owner : store.owners(shopId)) {
            notifications.queue(new Notice(owner, type, shopId, now, title, body, SubscriptionService.PAY_URL,
                    Map.of()).in(text.key(), text.values()));
        }
    }

    private ShopMember owner(UUID userId) {
        ShopMember member = members.findByUserId(userId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "NO_SHOP", "You haven't registered a shop yet."));
        if (member.getRole() != ShopRole.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can pay.");
        }
        return member;
    }

    private static ApiException refused(String code, Row r) {
        Map<String, Object> details = new LinkedHashMap<>();
        String message = switch (code) {
            case "PLAN_CHANGE_TOO_CLOSE" -> {
                details.put("chargeOn", r.accessUntil().toString());
                details.put("changesFrom", PlanRules.changesFrom(r).toString());
                yield "Your next payment is too close. You can change your plan after it, from "
                        + SubscriptionService.day(PlanRules.changesFrom(r)) + ".";
            }
            case "PLAN_CHANGE_UNPAID" -> "Please pay this month first; then you can change your plan.";
            case "PLAN_CHANGE_IN_GOOGLE_PLAY" -> "Your AutoPay is through Google Play: change your plan there.";
            case "PLAN_CHANGE_NEEDS_PAYMENT" -> "Google Play couldn't take this month's payment. Pay for this month "
                    + "another way first; then you can change your plan.";
            default -> "Set up AutoPay with the plan you pick.";
        };
        return new ApiException(HttpStatus.CONFLICT, code, message, details);
    }

    private static ApiException inProgress(Change w) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("plan", w.toPlan());
        // PAID: step 1 done, step 2 (the new AutoPay) can be finished here with the same pick; APPROVED: confirming
        details.put("status", w.status());
        details.put("startedAt", (w.startedAt() == null ? w.createdAt() : w.startedAt()).toString());
        details.put("approveBy", w.periodEnd().minus(PlanRules.CHANGE_CLOSES_BEFORE).toString());
        return new ApiException(HttpStatus.CONFLICT, "PLAN_CHANGE_WAITING",
                "A change to your plan was made on another phone and is still being confirmed. Wait a few minutes, "
                        + "then try again.", details);
    }

    private static ApiException notStarted() {
        return new ApiException(HttpStatus.CONFLICT, "SUBSCRIPTION_NOT_STARTED",
                "Your salon's free trial starts when our field team approves it. Nothing to pay until then.");
    }

    private static ApiException notConfirmed() {
        return new ApiException(HttpStatus.BAD_REQUEST, "PAYMENT_NOT_CONFIRMED",
                "We couldn't confirm that payment. If money was taken, it will show here within a few minutes.");
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENTS_UNAVAILABLE",
                "Couldn't reach the payment service. Please try again in a minute.").retryAfter(30);
    }

    static String label(Plan p) {
        return switch (p) {
            case START -> "Clozest Start";
            case GROW -> "Clozest Grow";
            case PRO -> "Clozest Pro";
        };
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
