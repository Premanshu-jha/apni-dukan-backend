package in.apnidukan.shops.service;

import in.apnidukan.common.context.OnlineBookings;
import in.apnidukan.common.context.RazorpayEvents;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.IndianRupees;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.domain.ShopMember;
import in.apnidukan.shops.domain.ShopRole;
import in.apnidukan.shops.domain.ShopType;
import in.apnidukan.shops.repo.FreeDaysStore;
import in.apnidukan.shops.repo.PaymentLedger;
import in.apnidukan.shops.repo.ShopMemberRepository;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The salons' subscription, through Razorpay Subscriptions (UPI AutoPay, card or netbanking): Clozest Start, Grow or
 * Pro (PlanCatalog; a plan change is PlanChanges'). Customers pay Clozest nothing; helpers and barbers pay nothing.
 * <ul>
 *   <li>The salon's first approval starts a {@value #TRIAL_DAYS}-day free trial ({@link #startTrial}).</li>
 *   <li>The owner opens the payment screen ({@link #checkout}): a Razorpay subscription is made for the salon, its
 *       first charge on the trial's last day (or at once when the trial is over), and the app opens Razorpay's checkout
 *       with it; approving AutoPay once with the UPI PIN is all. The checkout's signed answer ({@link #confirm}) shows
 *       "AutoPay on" at once.</li>
 *   <li>Razorpay's webhooks ({@link #webhook}) are the truth: each charge moves paid_until to the month's end (even
 *       one on a subscription the salon has since replaced: money taken always counts), and a failed, stopped or
 *       cancelled AutoPay is told to the owner.</li>
 *   <li>Without a payment, until midnight (India time) ending the third day after the trial or the paid month ends, the
 *       salon is then hidden from customers' search and takes no new online bookings (bookings already made stay and
 *       may move), until it pays. The first time a server
 *       with hiding starts, every salon's trial is counted from then ({@link #beginEnforcement}).
 *       SubscriptionNoticeJob tells the owner before and after.</li>
 *   <li>A salon never has two live subscriptions: a new checkout cancels the old one at Razorpay first, and closing
 *       the salon or handing it over cancels the owner's AutoPay ({@link #stopAutoPay}).</li>
 * </ul>
 */
@Service
public class SubscriptionService implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);
    public static final int TRIAL_DAYS = 30;
    static final Duration TRIAL = Duration.ofDays(TRIAL_DAYS);
    /** Another tap while a server asks Razorpay for the subscription waits this long before it may try itself. */
    static final Duration CREATING_FOR = Duration.ofSeconds(30);
    /** A subscription the owner didn't finish approving is offered again for this long, then a new one is made. */
    static final Duration REUSE_FOR = Duration.ofHours(1);
    /**
     * Tanvi's P9: a new subscription's AutoPay can be approved for this long (Razorpay's expire_by): the hour it is
     * offered again, and a little more for an approval started at its last minute.
     */
    static final Duration AUTHORISE_FOR = REUSE_FOR.plus(Duration.ofMinutes(10));
    /** A first charge closer than this is made at once instead (Razorpay wants start_at well in the future). */
    static final Duration MIN_START_AHEAD = Duration.ofMinutes(15);
    /** The app's theme for Razorpay's checkout (the partner app's navy). */
    public static final String THEME_COLOR = "#0A1F44";
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final String DAY_PATTERN = "d MMM yyyy";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern(DAY_PATTERN, Locale.ENGLISH);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> STATUSES = Set.of("CREATED", "AUTHENTICATED", "ACTIVE", "PENDING", "HALTED",
            "CANCELLED", "COMPLETED", "EXPIRED", "PAUSED");
    /** Statuses after which Razorpay charges nothing more: nothing to cancel. */
    private static final Set<String> OVER = Set.of("CANCELLED", "COMPLETED", "EXPIRED");
    static final String PAY_URL = "/subscription";

    /**
     * What the partner app shows.
     * @param state         NONE (not approved yet), AUTOPAY (AutoPay on: Razorpay charges by itself), TRIAL, PAID
     *                      (paid up, AutoPay off), GRACE (ended: still visible, pay by the day before hiddenFrom),
     *                      HIDDEN (customers can't find it)
     * @param accessUntil   the trial's or the paid month's end
     * @param hiddenFrom    when customers stop finding the salon without a payment: midnight (India time) ending the
     *                      third day after accessUntil
     * @param autoPayFailed the last AutoPay charge failed or is overdue (the app says so, and the owner may pay)
     * @param testSalon     admin view: its owner is an OTP test account (its trial may be ended for Razorpay's review)
     * @param enforced      whether the salon is really hidden then: while payments are set up (paymentsReady)
     * @param canPay        the caller is the owner and payments are set up
     * @param paymentsReady Razorpay's keys and plan are set (else the Pay button says "not available yet")
     * @param testMode      Razorpay test keys: nothing real is charged
     * @param inAppProductId the Play Store app may take the payment itself (user choice billing: Google's choice
     *                       screen, then Razorpay or Google Play), buying this Google Play product; null while Google
     *                       Play isn't set up on the server (the app then shows the subscription without paying)
     * @param googlePlay    AutoPay runs through Google Play (bought in the app): changed or stopped in the Play Store
     * @param inAppPayFrom  from when the Play Store app offers paying (the free or paid time is then over: Google Play,
     *                      and Razorpay from the app, charge at once); null when the app can't take payments
     * @param plans         the plans
     */
    public record View(String state, Instant trialEndsAt, Instant paidUntil, Instant accessUntil, Instant hiddenFrom,
                       String razorpayStatus, int pricePerMonth, boolean enforced, boolean canPay,
                       boolean paymentsReady, boolean testMode, boolean autoPayFailed, boolean testSalon,
                       String inAppProductId, boolean googlePlay, Instant inAppPayFrom, PlansView plans,
                       boolean autoPayStopPending, boolean googlePlayStopPending, boolean playRetrying) {
    }

    /** A cancel not confirmed by Razorpay after this many tries, or this long, is an ERROR and on the admin's alert. */
    static final int CANCEL_ALERT_TRIES = 3;
    static final Duration CANCEL_ALERT_AFTER = Duration.ofHours(1);

    /**
     * The plans, for the partner app's Subscription screen (never sent to customers).
     * @param plan          the plan in effect now (its features)
     * @param trialPlan     the free trial's plan (PRO: everything in Pro, with Grow's WhatsApp cap; 18 Dec 2026)
     * @param prices        the plans on sale on the website and their monthly prices (a plan without its Razorpay plan
     *                      isn't listed)
     * @param autoPayPlan   the plan the next AutoPay charge is on (Razorpay's or Google Play's); null without AutoPay
     * @param scheduledPlan a lower plan the salon moves to at the next payment (a downgrade, or a trial with AutoPay
     *                      set up for another plan), from {@code scheduledFrom}; null when none
     * @param inAppProducts the plans' Google Play products for the Play Store app (only those set up)
     * @param change        a change waiting (being paid, approved or confirmed); null when none
     * @param changeBlocked why no change can start now (PLAN_CHANGE_TOO_CLOSE, PLAN_CHANGE_UNPAID,
     *                      PLAN_CHANGE_NEEDS_AUTOPAY, PLAN_CHANGE_IN_GOOGLE_PLAY), or null
     * @param changesFrom   with PLAN_CHANGE_TOO_CLOSE: from when a change may start (after that payment)
     * @param autoPayCard   the Razorpay AutoPay pays by card (a plan change is one step: changed in place, no new
     *                      approval): true; another way (UPI, netbanking: two steps): false; null when there is no
     *                      Razorpay AutoPay or Razorpay hasn't said yet (then the change finds out at the first tap)
     * @param dropped       a change dropped this month with money on it (PlanChanges.Dropped); null when none
     * @param upgradeBlocked why an upgrade can't start now: as changeBlocked, or PLAN_CHANGE_TOO_CLOSE also in the
     *                      hour before the cutoff when the AutoPay isn't a card's (a two-step upgrade needs that hour
     *                      for step 2; a downgrade may still start then); null when an upgrade can start
     * @param upgradesUntil until when an upgrade can start (the cutoff, an hour earlier unless the AutoPay is a
     *                      card's); null when there is nothing above the paid plan, in the trial (no difference to
     *                      pay) or when no change can start
     * @param originalExternalTransactionId only with ?app=play, for a Razorpay AutoPay the Play Store app opened (it
     *                      carries Google's token): the external transaction id its payments name at Google (the
     *                      first one reported: its own "s-", or for a promoted one or a card changed in place in the
     *                      app the change's first, PlayReports.initialFor), which the app passes to Google when the
     *                      owner changes plan there; null otherwise, or before its first payment was reported
     * @param whatsAppCaps  0 for every plan since 21 Dec 2026: WhatsApp has no monthly count (one thank-you to each new
     *                      walk-in, on every plan). Kept for older apps
     * @param trialWhatsAppCap 0, as whatsAppCaps
     * @param whatsAppCap   0, as whatsAppCaps
     */
    public record PlansView(String plan, String trialPlan, Map<String, Integer> prices, String autoPayPlan,
                            String scheduledPlan, Instant scheduledFrom, Map<String, String> inAppProducts,
                            PlanChanges.Waiting change, String changeBlocked, Instant changesFrom,
                            Boolean autoPayCard, PlanChanges.Dropped dropped, String upgradeBlocked,
                            Instant upgradesUntil, String originalExternalTransactionId,
                            Map<String, Integer> whatsAppCaps, int trialWhatsAppCap, int whatsAppCap) {

        public PlansView {
            prices = prices == null ? Map.of() : Map.copyOf(prices);
            whatsAppCaps = whatsAppCaps == null ? Map.of() : Map.copyOf(whatsAppCaps);
            inAppProducts = inAppProducts == null ? Map.of() : Map.copyOf(inAppProducts);
        }
    }

    /** The owner's details, filled in on Razorpay's checkout. */
    public record Prefill(String name, String email, String contact) {
    }

    /** What the app opens Razorpay's checkout with (all of it public: it is in the checkout page itself). */
    public record Checkout(String keyId, String subscriptionId, String name, String description, String image,
                           String themeColor, Prefill prefill, Instant firstChargeAt, boolean testMode) {
    }

    private final SubscriptionStore store;
    /** Handlers of Razorpay events that aren't about subscriptions (kirana online orders). */
    private final java.util.List<RazorpayEvents> otherEvents;
    private final PaymentLedger ledger;
    private final ShopMemberRepository members;
    private final RazorpayGateway razorpay;
    private final GooglePlay googlePlay;
    private final PlayReports reports;
    private final Notifications notifications;
    private final TransactionTemplate transactions;
    /** Its own transaction always: also usable right after another committed (afterCommit), where REQUIRED isn't. */
    private final TransactionTemplate ownTransaction;
    private final Clock clock;
    private final String logoUrl;
    private final PlanCatalog catalog;
    private final PlanChanges planChanges;
    private final PlanCheck planCheck;

    public SubscriptionService(SubscriptionStore store, ShopMemberRepository members, RazorpayGateway razorpay,
                               GooglePlay googlePlay, PlayReports reports, Notifications notifications,
                               PlatformTransactionManager transactions, Clock clock,
                               @Value("${app.subscriptions.logo-url:https://partner.clozest.in/icon-512.png}")
                               String logoUrl, java.util.List<RazorpayEvents> otherEvents, PaymentLedger ledger,
                               PlanCatalog catalog, PlanChanges planChanges, PlanCheck planCheck,
                               PaymentFollowUps followUps, OnlineBookings onlineBookings, FreeDaysStore freeDays,
                               SecurityAlerts alerts) {
        this.freeDays = freeDays;
        this.alerts = alerts;
        this.onlineBookings = onlineBookings;
        this.planCheck = planCheck;
        this.followUps = followUps;
        this.catalog = catalog;
        this.planChanges = planChanges;
        this.otherEvents = java.util.List.copyOf(otherEvents);
        this.ledger = ledger;
        this.store = store;
        this.members = members;
        this.razorpay = razorpay;
        this.googlePlay = googlePlay;
        this.reports = reports;
        this.notifications = notifications;
        this.transactions = new TransactionTemplate(transactions);
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.logoUrl = logoUrl;
    }

    private final OnlineBookings onlineBookings;
    private final FreeDaysStore freeDays;
    private final SecurityAlerts alerts;

    /** Tanvi's P8: where the calls to Razorpay and Google after a commit go (in the background). */
    private final PaymentFollowUps followUps;

    /**
     * The salon's first approval: its free trial starts now (a salon approved again later keeps the row it has). In
     * the approval's transaction. Kiranas have no subscription.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Instant> startTrial(Shop shop) {
        if (shop.getType() != ShopType.SALON) {
            return Optional.empty();
        }
        Instant now = now();
        Instant ends = now.plus(TRIAL);
        return store.startTrial(shop.getId(), ends, now) ? Optional.of(ends) : Optional.empty();
    }

    /**
     * Hiding unpaid salons starts on the first start of a server that hides them (no switch since 17 Dec 2026; only
     * where payments are set up, PaymentsReady): every salon's free trial is counted from now if that is later than
     * its own, so none is hidden without its reminders first. Once only (subscription_enforcement), whichever server
     * starts first.
     */
    @Override
    public void afterSingletonsInstantiated() {
        beginEnforcement();   // before the web server takes requests: no salon is hidden for a moment by mistake
    }

    /** See {@link #afterSingletonsInstantiated}; also called by the tests. */
    public void beginEnforcement() {
        if (!paymentsReady()) {
            return;   // nothing is hidden on this server: the trials are counted once a server with payments starts
        }
        Instant now = now();
        Integer changed = transactions.execute(s -> store.enforcementStarts(now) ? store.trialsFrom(now, TRIAL) : null);
        if (changed != null) {
            log.info("Hiding unpaid salons starts now: {} salons' free trials counted from today", changed);
        }
    }

    /** GET /shops/me/subscription: anyone in the salon sees it; only the owner can pay. */
    @Transactional(readOnly = true)
    public View mine(UUID userId) {
        return mine(membership(userId), false);
    }

    private View mine(ShopMember member, boolean inPlayApp) {
        return view(store.find(member.getShopId()).orElse(null), member.getRole() == ShopRole.OWNER, now(), inPlayApp);
    }

    /**
     * As {@link #mine}, from the Play Store app ({@code ?app=play}) when {@code inPlayApp}: the owner's salon is
     * remembered as paying there (it keeps Grow, Plan.DEFAULT, through the 3-day grace, as that app can pay only once
     * the trial is over).
     */
    public View mine(UUID userId, boolean inPlayApp) {
        ShopMember member = membership(userId);
        if (inPlayApp && member.getRole() == ShopRole.OWNER) {
            Instant now = now();
            transactions.executeWithoutResult(s -> store.playAppSeen(member.getShopId(), now));
        }
        return transactions.execute(s -> mine(member, inPlayApp));
    }

    /**
     * POST /shops/me/subscription/checkout (owner): the Razorpay subscription the app's checkout opens. A double tap,
     * or the owner coming back within the hour, gets the same one. Any other one still live at Razorpay (not approved
     * for an hour, a failed AutoPay being retried, an overdue one) is cancelled there first, so a salon is never
     * charged twice. Razorpay is asked outside any database transaction (the row only marks "asking" meanwhile).
     *
     * @param appBillingToken from the Play Store app after the owner picked Razorpay on Google's choice screen (user
     *                        choice billing): Google's externalTransactionToken, kept with the subscription offered,
     *                        so its payments are reported to Google. Null from the website (and the subscription
     *                        offered then is the website's: none of its payments are reported).
     */
    public Checkout checkout(UUID userId, String appBillingToken) {
        return checkout(userId, appBillingToken, null);
    }

    /**
     * The plan a checkout that names none is for (Pooja's M6): the one the owner picked before (the salon's last
     * checkout), or, while Google Play is retrying a renewal, the Play purchase's plan (Grow if Google gave none).
     * Empty otherwise: the checkout is refused with 409 PLAN_NEEDED, never sold on Grow by default.
     */
    static Optional<Plan> checkoutPlan(Row r) {
        Optional<Plan> picked = Plan.of(r.plan());
        if (picked.isPresent() || !r.playRetrying()) {
            return picked;
        }
        return Optional.of(Plan.of(r.playPlan()).orElse(Plan.DEFAULT));
    }

    /**
     * As above, for {@code planName} (START, GROW or PRO; null: the plan picked before, see {@link #checkoutPlan};
     * none: 409 PLAN_NEEDED "Update the app to pick your plan"). 409 PLAN_NOT_OFFERED for a plan whose Razorpay
     * plan isn't set up; 409 PLAN_CHANGE_WAITING while a plan change is in progress (PlanChanges). The same pick again
     * within the hour reopens the same checkout; a different pick makes a new one.
     */
    public Checkout checkout(UUID userId, String appBillingToken, String planName) {
        ShopMember owner = owner(userId);
        UUID shopId = owner.getShopId();
        if (!paymentsReady()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SUBSCRIPTIONS_OFF",
                    "Payments aren't set up yet. Please try again later.");
        }
        String keyId = razorpay.keyId();   // 503 SUBSCRIPTIONS_OFF before anything else
        Plan asked = planName != null ? Plan.of(planName).orElseThrow(() -> new ApiException(
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of("plan", "is not START, GROW or PRO"))) : null;
        // Its Razorpay plan checked (monthly, at its price) before anything is sold on it; asked outside any lock.
        // Pooja's M6: no plan asked and none picked before: 409 PLAN_NEEDED below, never Grow by default
        Plan known = asked != null ? asked : store.find(shopId).flatMap(SubscriptionService::checkoutPlan).orElse(null);
        if (known != null) {
            planCheck.require(known);
        }
        if (appBillingToken != null && !googlePlay.configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "IN_APP_PAYMENTS_OFF",
                    "Paying in the app isn't available yet.");
        }
        if (appBillingToken != null && !GooglePlay.externalToken(appBillingToken)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("externalTransactionToken", "is not Google's token"));
        }
        Instant now = now();
        Picked picked = transactions.execute(s -> {
            Row r = store.lock(shopId).orElseThrow(SubscriptionService::notStarted);
            if (r.autoPayOn(now)) {
                throw new ApiException(HttpStatus.CONFLICT, "ALREADY_SUBSCRIBED",
                        "AutoPay is already on for your salon. Nothing more to do.");
            }
            // Google Play renews the salon's subscription: nothing to pay here (a second subscription would charge
            // twice). Not while Google is retrying a failed renewal (N1): the owner may pay another way, and Google's
            // purchase stops once that AutoPay is approved (dropRetryingPlay)
            if (r.playExpiresAt() != null && r.playExpiresAt().isAfter(now) && r.playAutoRenewing()
                    && !r.playRetrying()) {
                throw new ApiException(HttpStatus.CONFLICT, "ALREADY_SUBSCRIBED",
                        "AutoPay is already on for your salon. Nothing more to do.");
            }
            boolean fromApp = appBillingToken != null;
            // The Play Store app offers paying only once the free or paid time is over (Google Play charges at once,
            // so a Razorpay payment from the app does too: the same first payment whichever the owner picks)
            if (fromApp && firstCharge(r, now) != null) {
                throw new ApiException(HttpStatus.CONFLICT, "PAY_IN_APP_LATER",
                        "You can pay here from " + day(r.accessUntil().minus(MIN_START_AHEAD)) + ".");
            }
            Plan plan = asked != null ? asked : known == null ? null : checkoutPlan(r).orElse(null);
            if (plan == null) {
                throw new ApiException(HttpStatus.CONFLICT, "PLAN_NEEDED", "Update the app to pick your plan.");
            }
            if (!catalog.offered(plan)) {
                throw new ApiException(HttpStatus.CONFLICT, "PLAN_NOT_OFFERED", "This plan isn't available yet.");
            }
            planChanges.beforeCheckout(shopId, now);   // one in progress refuses; an untouched one is replaced
            if (reusable(r, now) && store.openedInApp(shopId, r.subscriptionId()) == fromApp
                    && Objects.equals(r.plan(), plan.name())) {
                if (fromApp) {
                    store.saveAppBillingToken(shopId, r.subscriptionId(), appBillingToken, now);
                }
                return new Picked(r, true, plan);
            }
            if (r.creatingSince() != null && r.creatingSince().isAfter(now.minus(CREATING_FOR))) {
                throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_STARTING",
                        "The payment screen is opening. Please wait a moment.").retryAfter(5);
            }
            if (live(r)) {
                store.wantCancelled(r.subscriptionId(), shopId, now);
            }
            store.markCreating(shopId, now);
            return new Picked(r, false, plan);
        });
        Row row = picked.row();
        Plan plan = picked.plan();
        Instant firstCharge = firstCharge(row, now);
        String subscriptionId;
        if (picked.reuse()) {
            subscriptionId = row.subscriptionId();   // the same one again (the token, for the app's, saved above)
        } else {
            RazorpayGateway.Created created;
            try {
                if (live(row) && !cancelNow(row.subscriptionId())) {
                    throw unavailable();   // never a second live subscription: the old one goes first
                }
                created = razorpay.createSubscription(shopId, firstCharge, catalog.razorpayPlan(plan), null,
                        now.plus(AUTHORISE_FOR));
            } catch (RuntimeException e) {
                transactions.executeWithoutResult(s -> store.clearCreating(shopId, now, now()));
                throw e;
            }
            String status = STATUSES.contains(created.status()) ? created.status() : "CREATED";
            Boolean saved = transactions.execute(s -> {
                store.lock(shopId);
                if (store.saveCreated(shopId, created.id(), plan.name(), status, now,
                        row.paidUntil(), now())) {
                    // Whose it is: the app's (its payments are reported to Google) or the website's
                    if (appBillingToken != null) {
                        store.saveAppBillingToken(shopId, created.id(), appBillingToken, now);
                    }
                    return true;
                }
                // Something changed meanwhile (a payment arrived, a later tap, the salon closed or changed owner): the
                // new one is never offered, and is cancelled so it can't be approved later
                store.wantCancelled(created.id(), shopId, now());
                store.clearCreating(shopId, now, now());   // its own mark only (a later tap's stays)
                return false;
            });
            if (!Boolean.TRUE.equals(saved)) {
                cancelNow(created.id());
                throw new ApiException(HttpStatus.CONFLICT, "SUBSCRIPTION_CHANGED",
                        "Your salon's subscription changed just now. Check the page again.");
            }
            subscriptionId = created.id();
        }
        Prefill prefill = store.contact(userId)
                .map(c -> new Prefill(nz(c.name()), nz(c.email()), nz(c.phone())))
                .orElse(new Prefill("", "", ""));
        String when = firstCharge == null ? "today" : "on " + day(firstCharge);
        String what = PlanChanges.label(plan);
        return new Checkout(keyId, subscriptionId, "Clozest",
                what + ": ₹" + catalog.price(plan) + " a month, first payment " + when,
                logoUrl, THEME_COLOR, prefill, firstCharge, razorpay.testMode());
    }

    /**
     * POST /shops/me/subscription/confirm (owner): the checkout's answer. Its signature proves Razorpay authorised
     * AutoPay for this subscription, so the app shows "AutoPay on" at once; the webhooks bring the payments.
     */
    @Transactional
    public View confirm(UUID userId, String paymentId, String subscriptionId, String signature) {
        ShopMember owner = owner(userId);
        Instant now = now();
        Row row = store.lock(owner.getShopId()).orElseThrow(SubscriptionService::notStarted);
        if (row.subscriptionId() == null || !row.subscriptionId().equals(subscriptionId)
                || !razorpay.checkoutSigned(paymentId, subscriptionId, signature)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PAYMENT_NOT_CONFIRMED",
                    "We couldn't confirm that payment. If money was taken, it will show here within a few minutes.");
        }
        // No status time: Razorpay's own events about it (a failed first charge, say) still count after this
        store.confirmAuthenticated(row.shopId(), now);
        dropRetryingPlay(row, now);
        return view(store.find(row.shopId()).orElseThrow(), true, now);
    }

    /**
     * POST /payments/razorpay/webhook: Razorpay tells us about a subscription. Checked by its signature (403
     * BAD_SIGNATURE), handled once per event id. Returns what happened (for the log and the tests).
     */
    public String webhook(byte[] body, String signature, String eventId) {
        if (!razorpay.webhookSigned(body, signature)) {
            log.warn("A Razorpay webhook with a wrong or missing signature was refused");
            throw new ApiException(HttpStatus.FORBIDDEN, "BAD_SIGNATURE", "Not signed by Razorpay.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JacksonException e) {
            throw ApiException.badRequest("NOT_JSON", "That isn't a webhook.");
        }
        return apply(root, body, eventId);
    }

    /**
     * A Razorpay event, signed already (the webhook), or read back from Razorpay itself (a super admin's "check the
     * payment again": {@link #checkPayments}): applied once per event id.
     */
    private String apply(JsonNode root, byte[] body, String eventId) {
        String event = root.path("event").asString("");
        JsonNode sub = root.path("payload").path("subscription").path("entity");
        String subscriptionId = sub.path("id").asString("");
        if ("refund.processed".equals(event) && refunded(root)) {
            return "REFUND_RECORDED";
        }
        if ("refund.failed".equals(event)) {
            // One of our own refunds (two charges for one month, a late difference): due again
            String refundedPayment = root.path("payload").path("refund").path("entity").path("payment_id")
                    .asString("");
            String result = refundedPayment.startsWith("pay_")
                    ? transactions.execute(s -> planChanges.onRefundFailed(refundedPayment)) : null;
            if (result != null) {
                return result;
            }
        }
        // A plan change's own order (an upgrade's difference), before kirana's orders
        if (event.startsWith("order.") || event.startsWith("payment.")) {
            JsonNode payment = root.path("payload").path("payment").path("entity");
            String orderId = payment.path("order_id").asString(root.path("payload").path("order").path("entity")
                    .path("id").asString(""));
            Instant at = Instant.ofEpochSecond(root.path("created_at").asLong(clock.instant().getEpochSecond()));
            if (orderId.startsWith("order_")) {
                if ("payment.authorized".equals(event)) {
                    String captured = planChanges.captureIfOurs(orderId, payment);   // outside any transaction
                    if (captured != null) {
                        return captured;
                    }
                } else {
                    Instant now = now();
                    // Applied once per payment (a replayed event, or the app's signed answer first, changes nothing)
                    String result = transactions.execute(s -> planChanges.onOrderEvent(event, orderId, payment, at,
                            now));
                    if (result != null) {
                        return result;
                    }
                }
            }
        }
        if (!event.startsWith("subscription.") || subscriptionId.isEmpty()) {
            // Payments, orders and refunds of other modules (kirana online orders): theirs to handle
            for (RazorpayEvents handler : otherEvents) {
                String result = handler.handle(event, body, eventId);
                if (result != null) {
                    return result;
                }
            }
            return "IGNORED";
        }
        String status = sub.path("status").asString("").toUpperCase(Locale.ROOT);
        Instant at = Instant.ofEpochSecond(root.path("created_at").asLong(clock.instant().getEpochSecond()));
        long currentEnd = sub.path("current_end").asLong(0);
        String noteShop = sub.path("notes").path("shop_id").asString("");
        Instant now = now();
        return transactions.execute(s -> {
            if (eventId != null && !eventId.isBlank() && !store.firstTime(eventId.strip(), now)) {
                return "DUPLICATE";
            }
            Optional<Row> found = store.lockBySubscription(subscriptionId);
            if (found.isEmpty()) {
                // A plan change's new subscription, waiting next to the salon's: promoted once authenticated
                String change = planChanges.onSubscriptionEvent(event, subscriptionId, status, at, now);
                if (change != null && !"PROMOTED".equals(change)) {
                    return change;
                }
                if (change != null) {
                    found = store.lockBySubscription(subscriptionId);   // the salon's now: handled as its own below
                }
            }
            if (found.isEmpty()) {
                // A subscription the salon no longer has (replaced, or dropped for a closing or a new owner): money it
                // took still counts for the salon named in its notes, and if it is still live it is cancelled, so it
                // can't keep charging
                Optional<UUID> shop = shopOf(noteShop);
                if (shop.isPresent() && !OVER.contains(status) && STATUSES.contains(status)) {
                    cancelAfterCommit(subscriptionId, shop.get(), now);
                }
                if ("subscription.charged".equals(event) && currentEnd > 0) {
                    Optional<Row> salon = shop.flatMap(store::lock);
                    if (salon.isPresent()) {
                        Recorded rec = record(salon.get(), subscriptionId, root, Instant.ofEpochSecond(currentEnd), at,
                                now);
                        if (rec == Recorded.REFUND_THIS) {
                            return "REFUNDING";   // a second charge for a month already paid: going back
                        }
                        if (rec == Recorded.REFUNDING_CLOSED || rec == Recorded.REFUNDING_AFTER_STOP) {
                            return rec.name();
                        }
                        if (refundIfClosed(salon.get().shopId(), root, now)) {
                            return "REFUNDING_CLOSED";
                        }
                        if (refundIfAfterStop(salon.get().shopId(), subscriptionId, root, now)) {
                            return "REFUNDING_AFTER_STOP";
                        }
                        paidForFreeDays(salon.get().shopId(), root, at, now);
                        credit(salon.get(), rec, Instant.ofEpochSecond(currentEnd), planOf(sub), paidRupees(root, sub),
                                now);
                        return "CREDITED";
                    }
                    log.error("Razorpay charged subscription {} that no salon has: see Admin > Payments > By hand",
                            subscriptionId);
                    String paid = root.path("payload").path("payment").path("entity").path("id").asString("");
                    store.needsAttention("CHARGE_NO_SALON", paid.matches("pay_[A-Za-z0-9]{1,36}") ? paid
                            : subscriptionId, null, "subscription " + subscriptionId, now);
                }
                return "UNKNOWN";
            }
            Row row = found.get();
            // How it pays (card: a plan change is one step), for the Subscription screen before the first tap
            String method = sub.path("payment_method").asString("").strip().toLowerCase(Locale.ROOT);
            if (!method.isEmpty() && method.length() <= 20 && method.matches("[a-z_]+")) {
                store.saveMethod(subscriptionId, method, now);
            }
            boolean kept = STATUSES.contains(status) && store.saveStatus(row.shopId(), status, at, now);
            Recorded recorded = Recorded.PAID;
            // Opened from the Play Store app after Razorpay was picked on Google's choice screen: every charge is
            // reported to Google (queued here, in this transaction; sent by PlayReports)
            if ("subscription.charged".equals(event)) {
                JsonNode payment = root.path("payload").path("payment").path("entity");
                reports.recordFromApp(row.shopId(), subscriptionId, payment.path("id").asString(""),
                        payment.path("amount").asLong(catalog.price(Plan.of(planOf(sub)).orElse(null)) * 100L), at,
                        now);
                recorded = record(row, subscriptionId, root, currentEnd > 0 ? Instant.ofEpochSecond(currentEnd) : null,
                        at, now);
            }
            // Google Play renews the salon's subscription already: a Razorpay one approved meanwhile (a checkout left
            // open in another tab, say) would charge twice, so it is cancelled, and nothing is said about it
            boolean play = row.playRenewing(now);
            if (play && kept && ("subscription.authenticated".equals(event) || "subscription.activated".equals(event))) {
                cancelAfterCommit(subscriptionId, row.shopId(), now);
            } else if (kept && subscriptionId.equals(row.subscriptionId()) && ("subscription.authenticated".equals(event)
                    || "subscription.activated".equals(event))) {
                dropRetryingPlay(row, now);
            }
            switch (event) {
                case "subscription.charged" -> {
                    if (recorded == Recorded.REFUNDING_CLOSED || recorded == Recorded.REFUNDING_AFTER_STOP) {
                        return recorded.name();   // decided when it was recorded (N2)
                    }
                    if (recorded != Recorded.REFUND_THIS && refundIfClosed(row.shopId(), root, now)) {
                        return "REFUNDING_CLOSED";
                    }
                    if (recorded != Recorded.REFUND_THIS && refundIfAfterStop(row.shopId(), subscriptionId, root, now)) {
                        return "REFUNDING_AFTER_STOP";
                    }
                    if (recorded != Recorded.REFUND_THIS) {
                        paidForFreeDays(row.shopId(), root, at, now);
                    }
                    if (currentEnd > 0 && recorded != Recorded.REFUND_THIS) {
                        credit(row, recorded, Instant.ofEpochSecond(currentEnd), planOf(sub), paidRupees(root, sub),
                                now);
                    }
                }
                case "subscription.authenticated" -> {
                    if (kept && !play) {
                        Plan plan = planFor(sub, row);
                        int price = catalog.price(plan);
                        tell(row.shopId(), "SUBSCRIPTION_AUTOPAY", "AutoPay is on",
                                named(plan, ": ") + "₹" + IndianRupees.format(price) + " will be paid each month by "
                                        + "itself, until you stop it.", now,
                                text("SUBSCRIPTION_AUTOPAY", plan, Map.of("price", IndianRupees.format(price))));
                    }
                }
                case "subscription.pending" -> {
                    if (kept && !play) {
                        Plan plan = planFor(sub, row);
                        int price = catalog.price(plan);
                        tell(row.shopId(), "SUBSCRIPTION_FAILED", "Payment didn't go through",
                                "This month's ₹" + IndianRupees.format(price) + " AutoPay for " + PlanChanges.label(plan)
                                        + " failed. It will be tried again; check "
                                        + "your UPI app or bank has money and the AutoPay is on.", now,
                                text("SUBSCRIPTION_FAILED", plan, Map.of("price", IndianRupees.format(price))));
                    }
                }
                case "subscription.halted", "subscription.cancelled" -> {
                    if (kept && !play) {
                        Row after = store.find(row.shopId()).orElseThrow();
                        tellStopped(after, "SUBSCRIPTION_STOPPED", "AutoPay stopped", "AutoPay for your salon has stopped. ",
                                "pay and keep taking online bookings.", now);
                    }
                }
                default -> {
                    // activated, paused, resumed, completed...: the status above is all
                }
            }
            return recorded == Recorded.REFUND_THIS ? "REFUNDING" : kept ? "UPDATED" : "OLD";
        });
    }

    /**
     * Returns REFUND_THIS when this charge is (or already was) one to refund in full (it then pays for nothing), and
     * REFUNDED_OTHER when the other charge of its month is refunded instead. The charge in the payments ledger (analytics): Razorpay's payment, its amount and fee (with GST), the time it
     * paid for, website or app. In the webhook's transaction; a charge without a payment id is only logged.
     */
    /** What a charge came to: it pays (as usual), it is refunded, or it pays and the other charge of its month is. */
    /**
     * What recording a charge did: it pays (PAID), it goes back as the second charge of its month (REFUND_THIS), the
     * other charge of its month goes back and this one pays (REFUNDED_OTHER), or it goes back anyway, for a closed
     * shop (REFUNDING_CLOSED) or as made after its subscription's stop (REFUNDING_AFTER_STOP): then the other charge
     * of its month is kept and keeps its month (Neha's N2: never both refunded; decided before the other is refunded).
     */
    enum Recorded { PAID, REFUND_THIS, REFUNDED_OTHER, REFUNDING_CLOSED, REFUNDING_AFTER_STOP }

    /** N2: whether this charge goes back anyway (closed shop, made after the stop), decided before the month's. */
    private Recorded refundAnyway(UUID shopId, String subscriptionId, JsonNode root, Instant now) {
        if (refundIfClosed(shopId, root, now)) {
            return Recorded.REFUNDING_CLOSED;
        }
        return refundIfAfterStop(shopId, subscriptionId, root, now) ? Recorded.REFUNDING_AFTER_STOP : null;
    }

    /**
     * Deepak's 5: a charge for a shop that is closed, or whose owner deleted their account, is never kept: given back
     * in full (SHOP_CLOSED, an ERROR to look into how it still charged), and it pays for nothing. In the webhook's
     * transaction, the charge recorded already. Returns whether it is going back.
     */
    private boolean refundIfClosed(UUID shopId, JsonNode root, Instant now) {
        Optional<SubscriptionStore.Gone> gone = store.goneSince(shopId);
        if (gone.isEmpty()) {
            return false;
        }
        JsonNode payment = root.path("payload").path("payment").path("entity");
        String paymentId = payment.path("id").asString("");
        long amount = payment.path("amount").asLong(0);
        Instant made = payment.has("created_at") ? Instant.ofEpochSecond(payment.path("created_at").asLong()) : null;
        // B1: only a payment MADE after the closing or the owner's deletion; one made before and reported late (a
        // webhook delayed, or "check payment again") paid for time the shop had, and is kept
        if (made == null || gone.get().since() == null || !made.isAfter(gone.get().since())) {
            if (made == null || gone.get().since() == null) {
                log.error("Razorpay charged gone shop {} and when it was made, or when the shop went, isn't known: "
                        + "kept; see Admin > Payments > By hand", shopId);
                store.needsAttention("CHARGE_GONE_SHOP_UNKNOWN", paymentId.isEmpty() ? "shop:" + shopId : paymentId,
                        shopId, null, now);
            }
            return false;
        }
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}") || amount <= 0) {
            log.error("Razorpay charged closed shop {} without a usable payment: see Admin > Payments > By hand",
                    shopId);
            store.needsAttention("CHARGE_CLOSED_NO_PAYMENT", "shop:" + shopId + ":" + root.path("created_at").asLong(0),
                    shopId, paymentId.isEmpty() ? null : "payment " + paymentId, now);
            return true;
        }
        planChanges.refundAndAlert(shopId, paymentId, amount, "SHOP_CLOSED", now);
        return true;
    }

    /**
     * Neha's B2: a charge Razorpay made after its subscription's cancel was asked (a super admin's stop, a closing, a
     * dropped plan change's AutoPay) is given back in full (AFTER_STOP, an ERROR) and pays for nothing, so "nothing
     * more is charged" stays true. By when the payment was MADE, never when its webhook came. Returns whether it is
     * going back.
     */
    private boolean refundIfAfterStop(UUID shopId, String subscriptionId, JsonNode root, Instant now) {
        Optional<Instant> asked = store.cancelAskedAt(subscriptionId);
        JsonNode payment = root.path("payload").path("payment").path("entity");
        if (asked.isEmpty() || !payment.has("created_at")) {
            return false;
        }
        Instant made = Instant.ofEpochSecond(payment.path("created_at").asLong());
        String paymentId = payment.path("id").asString("");
        long amount = payment.path("amount").asLong(0);
        if (!made.isAfter(asked.get()) || !paymentId.matches("pay_[A-Za-z0-9]{1,36}") || amount <= 0) {
            return false;
        }
        planChanges.refundAndAlert(shopId, paymentId, amount, "AFTER_STOP", now);
        return true;
    }

    /** A charge that pays: as usual, or (the other charge of its month refunded) the month is exactly this one's. */
    private void credit(Row row, Recorded recorded, Instant paidUntil, String plan, int rupees, Instant now) {
        if (recorded == Recorded.REFUNDED_OTHER) {
            store.paidByInstead(row, paidUntil, plan, now);
            tellPaid(row, paidUntil, plan, rupees, now);
        } else {
            paid(row, paidUntil, plan, rupees, now);
        }
    }

    private Recorded record(Row salon, String subscriptionId, JsonNode root, Instant periodEnd, Instant at,
                            Instant now) {
        UUID shopId = salon.shopId();
        String salonSubscription = salon.subscriptionId();
        JsonNode sub = root.path("payload").path("subscription").path("entity");
        String plan = planOf(sub);
        JsonNode payment = root.path("payload").path("payment").path("entity");
        String paymentId = payment.path("id").asString("");
        if (!paymentId.startsWith("pay_") || paymentId.length() > 100) {
            log.warn("Razorpay charged subscription {} without a usable payment id: not in the payments list",
                    subscriptionId);
            return Recorded.PAID;
        }
        JsonNode fee = payment.path("fee");
        Instant paidAt = payment.has("created_at") ? Instant.ofEpochSecond(payment.path("created_at").asLong()) : at;
        long amount = payment.path("amount").asLong(catalog.price(Plan.of(plan).orElse(null)) * 100L);
        boolean added = ledger.charge(new PaymentLedger.Charge(shopId, ledger.razorpaySource(shopId, subscriptionId),
                paymentId, amount, fee.isNumber() ? fee.asLong() : null, paidAt, periodEnd, razorpay.testMode(), false,
                plan, PaymentLedger.CYCLE, subscriptionId), now);
        // Never two charges for the same month (a plan change's two AutoPays, say): one goes back at once. The one
        // that isn't the salon's subscription's, if known; else this, the later one (then it pays for nothing here)
        if (!added) {
            // The same charge again (another event): still going back if it was one to refund
            return planChanges.refunding(paymentId) ? Recorded.REFUND_THIS : Recorded.PAID;
        }
        // Neha's R1: a cycle charge for time Google Play has paid for already (its paid end after this payment, or
        // Play renewing by itself at it): the owner approved Razorpay in Google's grace and Google's retry went
        // through first, so the cancel was asked only after Razorpay charged. Never credited; given back in full
        // (SAME_MONTH), Google's month kept. otherChargeForMonth leaves Google's charges out, so this is the check.
        if (paidByPlay(salon, paidAt)) {
            Recorded anyway = refundAnyway(shopId, subscriptionId, root, now);
            if (anyway != null) {
                return anyway;
            }
            planChanges.refundAndAlert(shopId, paymentId, amount, "SAME_MONTH", now);
            return Recorded.REFUND_THIS;
        }
        if (periodEnd == null) {
            return Recorded.PAID;
        }
        Optional<PaymentLedger.OtherCharge> other = ledger.otherChargeForMonth(shopId, paymentId, periodEnd);
        if (other.isEmpty()) {
            return Recorded.PAID;
        }
        PaymentLedger.OtherCharge o = other.get();
        if (subscriptionId.equals(salonSubscription) && o.subscriptionId() != null
                && !o.subscriptionId().equals(salonSubscription)) {
            // N2: this charge going back anyway (a closed shop, made after its stop) is decided first: then the
            // other is kept, with the month it paid for, and only this one goes back (never both)
            Recorded anyway = refundAnyway(shopId, subscriptionId, root, now);
            if (anyway != null) {
                return anyway;
            }
            planChanges.refundAndAlert(shopId, o.paymentId(), o.amountPaise(), "SAME_MONTH", now);
            return Recorded.REFUNDED_OTHER;
        }
        planChanges.refundAndAlert(shopId, paymentId, amount, "SAME_MONTH", now);
        return Recorded.REFUND_THIS;
    }

    /** R1: Google Play has paid the salon's time at {@code paidAt} (its paid end after it, or renewing at it). */
    static boolean paidByPlay(Row salon, Instant paidAt) {
        return salon.playToken() != null && (salon.playPaidUntil() != null && salon.playPaidUntil().isAfter(paidAt)
                || salon.playRenewing(paidAt));
    }

    /** The plan of a webhook's subscription entity (its Razorpay plan_id), or null (a plan id that isn't ours). */
    private String planOf(JsonNode sub) {
        return catalog.planOfRazorpay(sub.path("plan_id").asString("")).map(Plan::name).orElse(null);
    }

    /** The plan a webhook's subscription is on (its plan_id), else the salon's own (messagePlan). */
    private Plan planFor(JsonNode sub, Row row) {
        return Plan.of(planOf(sub)).orElseGet(() -> messagePlan(row));
    }

    /**
     * The salon's own plan, for its messages and price: the one its AutoPay charges next (Razorpay's or Google Play's),
     * else Grow (Plan.DEFAULT, preselected).
     */
    Plan messagePlan(Row row) {
        if (row.playToken() != null) {
            return Plan.of(row.playNextPlan()).or(() -> Plan.of(row.playPlan())).orElse(Plan.DEFAULT);
        }
        return Plan.of(row.plan()).orElse(Plan.DEFAULT);
    }

    /** "Clozest Grow" + {@code after} (the English of a message). */
    static String named(Plan plan, String after) {
        return PlanChanges.label(plan) + after;
    }

    /** A message's text for other languages: {@code key}'s _PLAN form, which names the plan ("Clozest Grow"). */
    static Notifications.Text text(String key, Plan plan, Map<String, ?> values) {
        Map<String, Object> withPlan = new java.util.HashMap<>(values);
        withPlan.put("plan", PlanChanges.label(plan));
        return Notifications.Text.of(key + "_PLAN", withPlan);
    }

    /** What a charge took, in whole rupees (its payment's amount; else its plan's price). */
    private int paidRupees(JsonNode root, JsonNode sub) {
        long paise = root.path("payload").path("payment").path("entity").path("amount").asLong(0);
        return paise > 0 ? (int) (paise / 100) : catalog.price(Plan.of(planOf(sub)).orElse(null));
    }

    /**
     * refund.processed for a salon subscription's payment: a minus row in the payments ledger. False when the
     * payment isn't a recorded subscription charge (a kirana order's, say: theirs to handle).
     */
    private boolean refunded(JsonNode root) {
        JsonNode refund = root.path("payload").path("refund").path("entity");
        String refundId = refund.path("id").asString("");
        String paymentId = refund.path("payment_id").asString("");
        if (!refundId.startsWith("rfnd_") || !paymentId.startsWith("pay_")) {
            return false;
        }
        Instant at = Instant.ofEpochSecond(refund.path("created_at").asLong(clock.instant().getEpochSecond()));
        Instant now = now();
        return Boolean.TRUE.equals(transactions.execute(s -> {
            ledger.lockPayment(paymentId);
            if (ledger.chargeAmount(paymentId).isEmpty()) {
                // Its charge may not be recorded yet (its webhook still being retried): kept, and recorded with it.
                // Not ours to answer: the rest (kirana) handles it too
                ledger.waitForCharge(paymentId, refundId, refund.path("amount").asLong(0), at, now);
                return false;
            }
            ledger.refund(paymentId, refundId, refund.path("amount").asLong(0), at, false, now);
            // Tanvi's P2: a refunded payment made from the Play Store app is reported to Google as refunded too
            reports.recordRefund(paymentId, refundId, refund.path("amount").asLong(0), at, now);
            return true;
        }));
    }

    /**
     * A charge moved paid-until (never back), the month paid on {@code plan} (null: the salon's own, messagePlan): the owner is
     * told what was received, once (a replayed webhook changes nothing).
     */
    void paid(Row row, Instant paidUntil, String plan, int rupees, Instant now) {
        if (store.paid(row, paidUntil, plan, now)) {
            tellPaid(row, paidUntil, plan, rupees, now);
        }
    }

    /**
     * "₹999 received… (Clozest Grow). Paid up to …" to the owner, and what customers can do now: a salon that takes no online bookings for
     * another reason than money isn't opened by paying, so the receipt says what is missing, never that it can be booked.
     */
    private void tellPaid(Row row, Instant paidUntil, String planName, int rupees, Instant now) {
        Plan plan = Plan.of(planName).orElseGet(() -> messagePlan(row));
        OnlineBookings.State bookings = onlineBookings.of(row.shopId());
        String next = switch (bookings) {
            case ON -> "Customers can find and book it.";
            case NO_NUMBER -> "Choose a number customers can call, then they can find and book you.";
            case OUR_CALL -> "Our team calls your landline once, then customers can find and book you.";
            case PAUSED -> "Your online bookings are paused. Start them again, then customers can book you.";
            case NOT_LIVE -> "Customers can't book it online yet. Your app shows what is missing.";
        };
        tell(row.shopId(), "SUBSCRIPTION_PAID", bookings == OnlineBookings.State.NO_NUMBER ? "/setup/number" : PAY_URL, "Payment received",
                "₹" + IndianRupees.format(rupees) + " received for your salon (" + PlanChanges.label(plan)
                        + "). Paid up to " + day(paidUntil) + ". " + next, now,
                text(bookings == OnlineBookings.State.ON ? "SUBSCRIPTION_PAID" : "SUBSCRIPTION_PAID_" + bookings.name(), plan, Map.of("price", IndianRupees.format(rupees), "day",
                        dayValue(paidUntil))));
    }

    /** Google Play paid the salon up to {@code paidUntil}: as {@link #paid}, noted as Google Play's (the row locked). */
    void paidByPlay(Row row, Instant paidUntil, Instant now) {
        paidByPlay(row, paidUntil, null, catalog.price(null), now);
    }

    /** As above, the month on {@code plan} (null: the salon's own, messagePlan), {@code rupees} taken. */
    void paidByPlay(Row row, Instant paidUntil, String plan, int rupees, Instant now) {
        if (store.paidByPlay(row, paidUntil, plan, now)) {
            tellPaid(row, paidUntil, plan, rupees, now);
        }
    }

    /** The monthly price the salon pays next, or would (its AutoPay's plan, else the trial's), for the notices. */
    int priceFor(Row row) {
        return catalog.price(messagePlan(row));
    }

    /**
     * The plan a newly approved salon's message names as following its Pro trial: Grow (Plan.DEFAULT), the plan a
     * checkout takes when none is picked.
     */
    public Plan approvalPlan() {
        return Plan.DEFAULT;
    }

    /** The monthly price of {@code plan} (null: Grow, Plan.DEFAULT). */
    public int priceOf(Plan plan) {
        return catalog.price(plan);
    }

    /**
     * The salon's Google Play subscription renews by itself (the row locked): its Razorpay subscription, if still
     * live at Razorpay (set up, being retried, or a checkout that could still be approved), is cancelled after the
     * commit, so the salon is never charged twice.
     */
    void stopRazorpayForPlay(Row row, Instant now) {
        planChanges.dropWaiting(row.shopId(), now, true);   // a plan change's new AutoPay too
        if (live(row)) {
            cancelAfterCommit(row.subscriptionId(), row.shopId(), now);
        }
    }

    /**
     * N1: the owner paid another way (Razorpay's AutoPay approved) while Google Play is still retrying the
     * salon's failed renewal (its grace period or account hold): Google's purchase is dropped and stopped at Google
     * right after the commit (tried again until done, as when a salon closes), so it can't charge the same month too.
     * The row locked.
     */
    private void dropRetryingPlay(Row row, Instant now) {
        if (row.playToken() != null && row.playRetrying()) {
            store.dropPlay(row.shopId(), row.playToken(), row.playProduct(),
                    SubscriptionStore.DropReason.SWITCHED_TO_RAZORPAY, now);
            cancelPlayAfterCommit(row.playToken(), row.playProduct());
        }
    }

    private static Optional<UUID> shopOf(String id) {
        try {
            return id.isEmpty() ? Optional.empty() : Optional.of(UUID.fromString(id));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * M13 (Neha's L1): the stop of the salon's AutoPay still waits for Razorpay's confirmation (its current
     * subscription's cancel, or any when it has none now: SubscriptionStore.autoPayStopPending).
     */
    public boolean autoPayCancelWaiting(UUID shopId) {
        return store.autoPayStopPending(shopId);
    }

    /**
     * Deepak's 1: the salon's plan and payments for support on a ticket (ShopPlanSummaries): read only, the plan's
     * price and nothing else of money, no ids. Empty for a shop that isn't a salon.
     */
    @Transactional(readOnly = true)
    public Optional<in.apnidukan.common.context.ShopPlanSummaries.PlanSummary> supportSummary(UUID shopId) {
        if (!store.shopType(shopId).map("SALON"::equals).orElse(false)) {
            return Optional.empty();
        }
        Instant now = now();
        Row row = store.find(shopId).orElse(null);
        View v = view(row, false, now);
        Plan plan = row == null ? store.ownPlan(shopId).flatMap(Plan::of).orElse(Plan.START)
                : PlanRules.inEffect(row, now);
        boolean play = row != null && row.playRenewing(now);
        boolean razorpay = row != null && row.autoPaySetUp() && row.autoPayOn(now);
        // B3: ON whenever the method in use renews; STOP_PENDING only when none does and a stop waits, naming the
        // method whose stop waits
        String autoPay;
        String paysWith;
        if (play || razorpay) {
            autoPay = "ON";
            paysWith = play ? "GOOGLE_PLAY" : "RAZORPAY";
        } else if (v.autoPayStopPending()) {
            autoPay = "STOP_PENDING";
            paysWith = "RAZORPAY";
        } else if (v.googlePlayStopPending()) {
            autoPay = "STOP_PENDING";
            paysWith = "GOOGLE_PLAY";
        } else {
            autoPay = "OFF";
            paysWith = null;
        }
        // Deepak: how it is paid, from what is stored (no call to Razorpay or Google): Google Play, else the method
        // Razorpay's webhooks reported for the current subscription
        String method = "GOOGLE_PLAY".equals(paysWith) ? "GOOGLE_PLAY" : "RAZORPAY".equals(paysWith) && row != null
                ? store.method(row.subscriptionId()).map(SubscriptionService::methodName).orElse(null) : null;
        in.apnidukan.common.context.ShopPlanSummaries.PlanChange change = null;
        if (v.plans() != null && v.plans().change() != null && v.plans().change().plan() != null) {
            change = new in.apnidukan.common.context.ShopPlanSummaries.PlanChange(v.plans().change().plan(),
                    v.plans().change().from());
        } else if (v.plans() != null && v.plans().scheduledPlan() != null) {
            change = new in.apnidukan.common.context.ShopPlanSummaries.PlanChange(v.plans().scheduledPlan(),
                    v.plans().scheduledFrom());
        }
        in.apnidukan.common.context.ShopPlanSummaries.LastPayment last = ledger.lastCharge(shopId)
                .map(c -> new in.apnidukan.common.context.ShopPlanSummaries.LastPayment(c.paidAt(),
                        c.refunded() ? "REFUNDED" : c.refunding() ? "REFUNDING" : "PAID", c.test()))
                .orElse(null);
        // Neha's 1c: in the free trial nothing is charged at Pro's price: the price its AutoPay will charge when one is
        // on, else 0 (the free trial; state TRIAL says so)
        int price = row != null && PlanRules.trialInEffect(row, now) ? ("ON".equals(autoPay) ? priceFor(row) : 0)
                : catalog.price(plan);
        // What failed (support's "Extra", 18 Dec): Google retrying, else the Razorpay method stored for the subscription
        String failedWith = !v.autoPayFailed() || row == null ? null : row.playRetrying() ? "GOOGLE_PLAY"
                : row.subscriptionId() == null ? null
                : store.method(row.subscriptionId()).map(SubscriptionService::methodName).map(m -> "RAZORPAY_" + m)
                        .orElse(null);
        return Optional.of(new in.apnidukan.common.context.ShopPlanSummaries.PlanSummary(plan.name(),
                price, v.state(), v.trialEndsAt(), v.paidUntil(), autoPay, paysWith, method, change,
                last, v.autoPayFailed(), failedWith));
    }

    /** Razorpay's payment method as support's summary names it: CARD, UPI, NETBANKING (an e-mandate too), else null. */
    static String methodName(String razorpayMethod) {
        return switch (razorpayMethod == null ? "" : razorpayMethod) {
            case "card" -> "CARD";
            case "upi" -> "UPI";
            case "netbanking", "emandate", "nach" -> "NETBANKING";
            default -> null;
        };
    }

    /** Neha's A2: the stop of the salon's Google Play subscription still waits for Google's confirmation. */
    public boolean googlePlayStopWaiting(UUID shopId) {
        return store.googlePlayStopPending(shopId);
    }

    /** M13: whether the salon's Razorpay AutoPay is on, and its Google Play subscription renews, now. */
    public boolean[] renewing(UUID shopId) {
        Instant now = now();
        return store.find(shopId).map(r -> new boolean[] {r.autoPayOn(now), r.playRenewing(now)})
                .orElse(new boolean[] {false, false});
    }

    /**
     * Pooja's M2: POST /shops/me/subscription/stop-autopay, the owner stops the salon's Razorpay AutoPay (UPI, card or
     * netbanking) in the app, with the same effects as a stop through support ({@link #stopAutoPay(UUID)}): the
     * subscription is cancelled at Razorpay right after the commit (razorpay_cancellations, retried until Razorpay
     * confirms), a plan change waiting is dropped, the month already paid is kept, and a charge Razorpay still makes
     * after the stop is refunded in full (AFTER_STOP). Idempotent: under the salon's row lock (FOR UPDATE), so a
     * double tap or two servers stop it once, and a stop with nothing (left) to stop answers the same view. 403
     * OWNER_ONLY; 409 SUBSCRIPTION_NOT_STARTED; 409 STOP_IN_GOOGLE_PLAY for a salon whose renewal is Google Play's
     * (nothing changed: the app opens Play's subscriptions page). Answers the subscription after.
     */
    public View stopMyAutoPay(UUID userId) {
        ShopMember member = membership(userId);
        if (member.getRole() != ShopRole.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can stop AutoPay.");
        }
        UUID shopId = member.getShopId();
        transactions.executeWithoutResult(s -> {
            Instant now = now();
            Row r = store.lock(shopId).orElseThrow(SubscriptionService::notStarted);
            if (r.playToken() != null && (r.playRenewing(now) || r.playRetrying())) {
                throw new ApiException(HttpStatus.CONFLICT, "STOP_IN_GOOGLE_PLAY",
                        "Your AutoPay is through Google Play: stop it in Google Play, under Payments & subscriptions.");
            }
            planChanges.dropWaiting(shopId, now, false);   // a plan change waiting: its new AutoPay is cancelled too
            if (stopRazorpay(r, now)) {
                log.info("Salon {}: AutoPay stopped by its owner in the app", shopId);
                store.ownerStoppedAutoPay(shopId, userId, now);   // Deepak's 3: on the salon's timeline
            }
        });
        return mine(userId, false);
    }

    /**
     * The salon closes or gets a new owner: the owner's AutoPay is cancelled at Razorpay, so he is charged no more
     * (what was paid stays with the salon; a new owner sets up his own). In the caller's transaction, the salon's row
     * locked; Razorpay is asked right after the commit, and SubscriptionNoticeJob tries again until it is done (the
     * view says autoPayStopPending meanwhile). Returns whether there was a subscription to stop.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean stopAutoPay(UUID shopId) {
        Instant now = now();
        Optional<Row> row = store.lock(shopId);
        if (row.isEmpty()) {
            return false;
        }
        planChanges.dropWaiting(shopId, now, false);   // a plan change waiting: its new AutoPay is cancelled too
        // Bought through Google Play in the app: it stops renewing (asked right after the commit)
        boolean play = row.get().playRenewing(now);
        String token = row.get().playToken();
        if (token != null) {
            String product = row.get().playProduct();
            store.dropPlay(shopId, token, product, SubscriptionStore.DropReason.CLOSED, now);
            cancelPlayAfterCommit(token, product);
        }
        return stopRazorpay(row.get(), now) || play;
    }

    /**
     * The salon's Razorpay subscription, if any, is cancelled right after the commit (a live one) and forgotten; the
     * time paid stays. The row is locked by the caller. Returns whether an approved AutoPay was stopped.
     */
    private boolean stopRazorpay(Row row, Instant now) {
        if (row.subscriptionId() == null) {
            return false;
        }
        boolean live = live(row);
        if (live) {
            cancelAfterCommit(row.subscriptionId(), row.shopId(), now);
        }
        store.forgetSubscription(row.shopId(), now);
        return autoPayApproved(row);   // also one whose last charge failed: Razorpay would try again
    }

    /**
     * Right after the commit, Google Play is asked to stop the dropped purchase renewing; if Google doesn't answer,
     * PlaySubscriptions.recheck tries again until it is done (play_dropped_purchases).
     */
    private void cancelPlayAfterCommit(String purchaseToken, String product) {
        // Tanvi's P8: in the background (play_dropped_purchases keeps it until Google takes it)
        followUps.afterCommit(() -> {
            if (googlePlay.cancel(purchaseToken, product)) {
                ownTransaction.executeWithoutResult(s -> store.dropCancelled(purchaseToken));
            }
        });
    }

    /**
     * Queues a Razorpay subscription for cancelling (razorpay_cancellations, in the current transaction) and tries it
     * right after the commit; SubscriptionNoticeJob tries again until Razorpay confirms.
     */
    void cancelAfterCommit(String subscriptionId, UUID shopId, Instant now) {
        store.wantCancelled(subscriptionId, shopId, now);
        followUps.afterCommit(() -> cancelNow(subscriptionId));   // Tanvi's P8: in the background
    }

    /**
     * Cancels at Razorpay a subscription waiting in razorpay_cancellations; true once done (then it is forgotten).
     * Never throws: false when Razorpay can't be reached (tried again by SubscriptionNoticeJob).
     */
    boolean cancelNow(String subscriptionId) {
        return cancelTry(subscriptionId) == CancelTry.DONE;
    }

    /** How one cancel went: UNANSWERED is Razorpay's 503 (or a refusal it gives as one): a round stops there. */
    enum CancelTry { DONE, NOT_DONE, UNANSWERED }

    CancelTry cancelTry(String subscriptionId) {
        try {
            if (razorpay.cancelSubscription(subscriptionId)) {
                ownTransaction.executeWithoutResult(s -> store.cancelled(subscriptionId));
                return CancelTry.DONE;
            }
        } catch (RuntimeException e) {
            cancelNotDone(store, ownTransaction, subscriptionId, now());
            return e instanceof ApiException ? CancelTry.UNANSWERED : CancelTry.NOT_DONE;
        }
        return CancelTry.NOT_DONE;
    }

    /**
     * A cancel that didn't go through now: counted; after CANCEL_ALERT_TRIES tries or CANCEL_ALERT_AFTER an ERROR
     * each time (and the admin's alert counts it), before that a warning. Also PlanChanges' cancels.
     */
    static void cancelNotDone(SubscriptionStore store, TransactionTemplate tx, String subscriptionId, Instant now) {
        Optional<SubscriptionStore.CancelWaiting> w = tx.execute(s -> store.cancelFailed(subscriptionId, now));
        if (w != null && w.isPresent() && (w.get().tries() >= CANCEL_ALERT_TRIES
                || w.get().wantedAt().isBefore(now.minus(CANCEL_ALERT_AFTER)))) {
            log.error("Razorpay subscription {} still isn't cancelled after {} tries; see Admin > Payments: it may "
                    + "still charge", subscriptionId, w.get().tries());
        } else {
            log.warn("Couldn't cancel Razorpay subscription {} now; will try again", subscriptionId);
        }
    }

    /** SubscriptionNoticeJob: the cancellations still to make; returns how many were done. */
    public int retryCancellations(int limit) {
        if (!razorpay.keysSet()) {
            return 0;
        }
        List<String> due = store.cancellationsDue(limit);
        int done = 0;
        for (int i = 0; i < due.size(); i++) {
            CancelTry t = cancelTry(due.get(i));
            if (t == CancelTry.DONE) {
                done++;
            } else if (t == CancelTry.UNANSWERED) {
                // Imran's re-check 3: Razorpay isn't answering: the rest wait for the next round, their try not
                // counted (nothing is claimed up front). The one tried goes to the back of the list (last_tried_at),
                // so one Razorpay keeps refusing never holds up the rest
                log.warn("Razorpay isn't answering: {} cancels wait for the next round", due.size() - i - 1);
                break;
            }
        }
        return done;
    }

    /** One paid invoice read back from Razorpay, and what applying it did (as the webhook's answer: CREDITED...). */
    public record Applied(String paymentId, Instant periodEnd, String result) {
    }

    /** What a charge found by "check payment again" did (Applied.result). */
    public static final String APPLIED_CREDITED = "CREDITED";
    public static final String APPLIED_REFUNDING_DOUBLE = "REFUNDING_DOUBLE";
    public static final String APPLIED_NOTHING = "NOTHING";
    public static final String APPLIED_REFUNDING_CLOSED = "REFUNDING_CLOSED";
    public static final String APPLIED_REFUNDING_AFTER_STOP = "REFUNDING_AFTER_STOP";

    /**
     * "Check the payment again": the paid invoices read, those applied, and the subscription after.
     * @param notAtRazorpay the salon's subscriptions Razorpay doesn't know (made with other keys, the test ones say)
     */
    public record PaymentCheck(int paidInvoices, List<Applied> applied, View subscription, List<String> notAtRazorpay) {

        public PaymentCheck {
            notAtRazorpay = List.copyOf(notAtRazorpay);
            applied = List.copyOf(applied);
        }
    }

    /**
     * A super admin's "check the payment again" (the admin website, for a salon that paid but shows unpaid: a webhook
     * lost): the paid invoices (the newest 100) of the salon's Razorpay subscription, and of those stopped before (Neha's R1: a payment
     * made just before a stop is the salon's all the same), are read from Razorpay, and each one
     * not in the ledger is applied exactly as its subscription.charged webhook would be
     * (the same code, once per payment: event id "check:<payment>"), oldest first. Outside any transaction (Razorpay
     * is read first). 409 SUBSCRIPTION_NOT_STARTED, 409 NO_AUTOPAY (never a Razorpay subscription), 503
     * PAYMENTS_UNAVAILABLE.
     */
    public PaymentCheck checkPayments(UUID shopId) {
        Row row = store.find(shopId).orElseThrow(SubscriptionService::notStarted);
        Set<String> asked = new java.util.LinkedHashSet<>();
        if (row.subscriptionId() != null) {
            asked.add(row.subscriptionId());
        }
        store.stopped(shopId, STOPPED_ASKED).forEach(s -> asked.add(s.subscriptionId()));
        if (asked.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_AUTOPAY", "This salon has no Razorpay AutoPay to check.");
        }
        RazorpayGateway.Together together = razorpay.within(ASK_FOR);
        List<String> unknown = new java.util.ArrayList<>();
        // By payment: which subscription took it
        Map<String, Missed> found = new java.util.LinkedHashMap<>();
        int paidInvoices = 0;
        for (String subscriptionId : asked) {
            try {
                List<RazorpayGateway.PaidInvoice> invoices = together.paidInvoices(subscriptionId);
                paidInvoices += invoices.size();
                // M2: every paid invoice whose payment isn't in the ledger, whatever month it paid for, so a lost second
                // charge for a month already paid is found too (and refunded in full, as its webhook would have)
                invoices.stream().filter(i -> i.periodEnd() != null && ledger.chargeAmount(i.paymentId()).isEmpty())
                        .forEach(i -> found.putIfAbsent(i.paymentId(), new Missed(subscriptionId, i)));
            } catch (RazorpayGateway.UnknownToRazorpay e) {
                unknown.add(subscriptionId);
            }
        }
        List<Missed> missed = found.values().stream().sorted(java.util.Comparator.comparing(m -> m.invoice().periodEnd())).toList();
        List<Applied> applied = new java.util.ArrayList<>();
        if (!missed.isEmpty()) {
            Map<String, JsonNode> subs = new java.util.HashMap<>();
            for (Missed m : missed) {
                RazorpayGateway.PaidInvoice i = m.invoice();
                JsonNode sub = subs.computeIfAbsent(m.subscriptionId(), razorpay::subscriptionEntity);
                JsonNode payment = razorpay.paymentEntity(i.paymentId());
                tools.jackson.databind.node.ObjectNode subAtInvoice = (tools.jackson.databind.node.ObjectNode) sub.deepCopy();
                subAtInvoice.put("id", m.subscriptionId());
                subAtInvoice.put("current_end", i.periodEnd().getEpochSecond());
                // A stopped one is no salon's row any more: its notes say whose it is, and here we know
                subAtInvoice.putObject("notes").put("shop_id", shopId.toString());
                // L2: the plan this payment paid for, by its amount, never the subscription's plan of now (it may
                // have changed since); none matching: no plan (credited as the salon's own)
                Optional<Plan> paidFor = planOfAmount(payment.path("amount").asLong(-1));
                if (paidFor.isPresent()) {
                    subAtInvoice.put("plan_id", catalog.razorpayPlan(paidFor.get()));
                } else {
                    subAtInvoice.remove("plan_id");
                }
                tools.jackson.databind.node.ObjectNode root = JSON.createObjectNode();
                root.put("event", "subscription.charged");
                root.put("created_at", payment.path("created_at").asLong(now().getEpochSecond()));
                tools.jackson.databind.node.ObjectNode payload = root.putObject("payload");
                payload.putObject("subscription").set("entity", subAtInvoice);
                payload.putObject("payment").set("entity", payment);
                byte[] body = root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                // A1: answered from what the charge did, not the webhook's word (its event is older than the
                // subscription's last status, so the webhook would say OLD even when it credited the month)
                Instant paidBefore = store.find(shopId).map(Row::paidUntil).orElse(null);
                java.util.Set<String> refundsBefore = planChanges.refundsOf(shopId);
                apply(root, body, "check:" + i.paymentId());
                Instant paidAfter = store.find(shopId).map(Row::paidUntil).orElse(null);
                java.util.Set<String> refundsNew = new java.util.HashSet<>(planChanges.refundsOf(shopId));
                refundsNew.removeAll(refundsBefore);
                String did;
                if (refundsNew.contains(i.paymentId())) {
                    // going back in full: the shop is closed (Deepak's 5), else a second charge for a month paid
                    String why = planChanges.refundReason(i.paymentId()).orElse("SAME_MONTH");
                    did = "SHOP_CLOSED".equals(why) ? APPLIED_REFUNDING_CLOSED
                            : "AFTER_STOP".equals(why) ? APPLIED_REFUNDING_AFTER_STOP : APPLIED_REFUNDING_DOUBLE;
                } else if (!refundsNew.isEmpty() || paidAfter != null
                        && (paidBefore == null || paidAfter.isAfter(paidBefore))) {
                    did = APPLIED_CREDITED;   // it pays the month (another charge of it going back, if any)
                } else {
                    did = APPLIED_NOTHING;
                }
                applied.add(new Applied(i.paymentId(), i.periodEnd(), did));
            }
        }
        return new PaymentCheck(paidInvoices, applied, forAdmin(shopId), unknown);
    }

    /** A paid invoice whose payment we haven't counted, and the subscription it is of. */
    private record Missed(String subscriptionId, RazorpayGateway.PaidInvoice invoice) {
    }

    /** The stopped subscriptions Razorpay is asked about, the newest first. */
    static final int STOPPED_ASKED = 20;
    /** All the questions of one tap together: a person waits for them. */
    static final Duration ASK_FOR = Duration.ofSeconds(10);

    /** The plan whose monthly price is exactly this many paise (a month's charge), if one is. */
    static Optional<Plan> planOfAmount(long paise) {
        for (Plan p : Plan.values()) {
            if (p.priceRupees() * 100L == paise) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    /** The salon's subscription for the admin website (anyone on the team who can see the salon). */
    @Transactional(readOnly = true)
    public View forAdmin(UUID shopId) {
        View v = view(store.find(shopId).orElse(null), false, now());
        return v.state().equals("NONE") ? v : withTestSalon(v, store.ownedByTestAccount(shopId));
    }

    private static View withTestSalon(View v, boolean test) {
        return new View(v.state(), v.trialEndsAt(), v.paidUntil(), v.accessUntil(), v.hiddenFrom(), v.razorpayStatus(),
                v.pricePerMonth(), v.enforced(), v.canPay(), v.paymentsReady(), v.testMode(), v.autoPayFailed(), test,
                v.inAppProductId(), v.googlePlay(), v.inAppPayFrom(), v.plans(), v.autoPayStopPending(), v.googlePlayStopPending(),
                v.playRetrying());
    }

    /**
     * A test salon (its owner a test account) set up for Razorpay's reviewer: its trial ends now, so the partner app
     * shows the payment screen. 409 NOT_A_TEST_SALON for a real salon, 409 SUBSCRIPTION_NOT_STARTED before approval.
     */
    @Transactional
    public View endTrialNow(UUID shopId) {
        Instant now = now();
        Row row = store.lock(shopId).orElseThrow(SubscriptionService::notStarted);
        if (!store.ownedByTestAccount(shopId)) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_A_TEST_SALON",
                    "Only a test salon (its owner signed in with an OTP test number) can have its trial ended.");
        }
        // A checkout opened before (first charge: the old trial's end) is dropped, and cancelled so it can't be approved
        if (row.subscriptionId() != null && "CREATED".equals(row.razorpayStatus())) {
            cancelAfterCommit(row.subscriptionId(), shopId, now);
        }
        store.setTrialEnd(row, now, now);
        return withTestSalon(view(store.find(shopId).orElseThrow(), false, now), true);
    }

    View view(Row row, boolean owner, Instant now) {
        return view(row, owner, now, false);
    }

    /** As above; {@code inPlayApp}: asked from the Play Store app (?app=play). */
    View view(Row row, boolean owner, Instant now, boolean inPlayApp) {
        boolean ready = paymentsReady();
        boolean test = ready && razorpay.testMode();
        String inApp = !googlePlay.configured() ? null
                : catalog.playProducts().getOrDefault(Plan.DEFAULT.name(), null);
        if (row == null) {
            PlansView plans = new PlansView(Plan.START.name(), Plan.TRIAL.name(), catalog.prices(), null, null, null,
                    catalog.playProducts(), null, "PLAN_CHANGE_NEEDS_AUTOPAY", null, null, null,
                    "PLAN_CHANGE_NEEDS_AUTOPAY", null, null, whatsAppCaps(), 0, 0);
            return new View("NONE", null, null, null, null, null, catalog.cheapest().priceRupees(), ready, false,
                    ready, test, false, false, inApp, false, null, plans, false, false, false);
        }
        String state;
        boolean autoPay = row.autoPayOn(now);
        if (autoPay) {
            state = "AUTOPAY";
        } else if (now.isBefore(row.accessUntil())) {
            state = row.paidUntil() == null || !row.paidUntil().isAfter(row.trialEndsAt()) ? "TRIAL" : "PAID";
        } else if (now.isBefore(row.bookableUntil())) {
            state = "GRACE";
        } else {
            state = "HIDDEN";
        }
        return new View(state, row.trialEndsAt(), row.paidUntil(), row.accessUntil(), row.bookableUntil(),
                row.razorpayStatus(), priceFor(row), ready, owner && ready && !autoPay, ready, test,
                row.autoPayFailed(now), false, inApp, row.playRenewing(now),
                inApp == null ? null : row.accessUntil().minus(MIN_START_AHEAD), plansView(row, now, inPlayApp),
                store.autoPayStopPending(row.shopId()),
                // B3: a Google Play stop is pending only while no Play purchase of the salon still renews
                !row.playRenewing(now) && store.googlePlayStopPending(row.shopId()),
                // Google Play is retrying a failed renewal (grace or hold): so the app never blames Google for a
                // Razorpay failure
                row.playRetrying());
    }

    /** The plans part of the view. */
    private PlansView plansView(Row row, Instant now, boolean inPlayApp) {
        Plan inEffect = PlanRules.inEffect(row, now);
        Plan autoPayPlan = null;
        if (row.playRenewing(now)) {
            autoPayPlan = Plan.of(row.playNextPlan()).or(() -> Plan.of(row.playPlan())).orElse(Plan.DEFAULT);
        } else if (row.autoPaySetUp()) {
            autoPayPlan = PlanRules.autoPayPlan(row);
        }
        boolean later = autoPayPlan != null && autoPayPlan != inEffect && now.isBefore(row.accessUntil());
        String blocked = PlanRules.blocked(row, now);
        // Card or not, as Razorpay's webhooks said for the salon's Razorpay AutoPay (unknown: null)
        Boolean card = row.subscriptionId() == null || !row.autoPaySetUp() || row.playRenewing(now) ? null
                : store.method(row.subscriptionId()).map("card"::equals).orElse(null);
        // An upgrade has a difference to pay (not in the trial, not from Pro); two steps (not a card's) need an hour
        // more before the cutoff (PlanChanges.decide)
        Instant upgradesUntil = blocked != null || PlanRules.inTrial(row) || PlanRules.paidPlan(row) == Plan.PRO
                ? null : row.accessUntil().minus(PlanRules.CHANGE_CLOSES_BEFORE)
                        .minus(Boolean.TRUE.equals(card) ? Duration.ZERO : PlanRules.TWO_STEPS_NEED);
        String upgradeBlocked = blocked != null ? blocked
                : upgradesUntil != null && !now.isBefore(upgradesUntil) ? "PLAN_CHANGE_TOO_CLOSE" : null;
        return new PlansView(inEffect.name(), Plan.TRIAL.name(), catalog.prices(),
                autoPayPlan == null ? null : autoPayPlan.name(), later ? autoPayPlan.name() : null,
                later ? row.accessUntil() : null, catalog.playProducts(), planChanges.waiting(row.shopId()), blocked,
                "PLAN_CHANGE_TOO_CLOSE".equals(blocked) ? PlanRules.changesFrom(row) : null, card,
                planChanges.dropped(row.shopId(), now), upgradeBlocked, upgradesUntil,
                inPlayApp ? originalExternalTransactionId(row) : null, whatsAppCaps(), 0, 0);
    }

    /** See PlansView.whatsAppCaps: 0 for every plan since 21 Dec 2026 (no monthly count). */
    private static Map<String, Integer> whatsAppCaps() {
        Map<String, Integer> caps = new java.util.LinkedHashMap<>();
        for (Plan p : Plan.values()) {
            caps.put(p.name(), 0);
        }
        return caps;
    }

    /** See PlansView: for the salon's Razorpay AutoPay opened in the Play Store app, the id its payments name. */
    private String originalExternalTransactionId(Row row) {
        if (row.subscriptionId() == null || !store.openedInApp(row.shopId(), row.subscriptionId())) {
            return null;
        }
        return reports.initialFor(row.shopId(), row.subscriptionId()).orElse(null);
    }

    /**
     * The plan in effect now for a salon: what its Dashboard shows and every plan feature follows. Empty before
     * approval (the salon module then uses its own default).
     */
    @Transactional(readOnly = true)
    public Optional<Plan> planInEffect(UUID shopId) {
        return store.find(shopId).map(r -> PlanRules.inEffect(r, now()));
    }

    /**
     * When the salon's plan in effect stopped being Pro, as its subscription row shows it (PlanRules.proEndedAt), for
     * loyalty's 30 days; empty when it can't say (the caller takes the moment it noticed) or Pro is in effect.
     */
    @Transactional(readOnly = true)
    public Optional<Instant> proEndedAt(UUID shopId) {
        Instant now = now();
        return store.find(shopId).map(r -> PlanRules.proEndedAt(r, now));
    }

    /** See SalonPlanSource. */
    @Transactional(readOnly = true)
    public Optional<Instant> hiddenUnlessPaid(UUID shopId) {
        // Without payments set up nothing is ever hidden, and nobody could pay
        return paymentsReady() ? store.find(shopId).filter(PlanRules::inTrial).map(Row::bookableUntil) : Optional.empty();
    }

    /** The plans in effect of several salons, in one read (those without a subscription row are left out). */
    public java.util.Map<UUID, Plan> plansInEffect(java.util.Collection<UUID> shopIds) {
        Instant now = now();
        java.util.Map<UUID, Plan> out = new java.util.HashMap<>();
        for (Row r : store.findAll(shopIds)) {
            Plan plan = PlanRules.inEffect(r, now);
            if (plan != null) {
                out.put(r.shopId(), plan);
            }
        }
        return out;
    }

    /** The salon's row as checkout found it (locked), whether its open checkout is offered again, and its plan. */
    private record Picked(Row row, boolean reuse, Plan plan) {
    }

    /** Payments can be taken: Razorpay's keys and any of the three plans' Razorpay plans are set. */
    boolean paymentsReady() {
        return razorpay.keysSet() && catalog.anyOffered();
    }

    /** The first charge: the trial's or paid month's end, or null (at once) when that is (nearly) here. */
    static Instant firstCharge(Row row, Instant now) {
        return row.accessUntil().isAfter(now.plus(MIN_START_AHEAD)) ? row.accessUntil() : null;
    }

    /** The row's subscription may still charge at Razorpay (so it must be cancelled before another is made). */
    static boolean live(Row r) {
        return r.subscriptionId() != null && !OVER.contains(r.razorpayStatus());
    }

    /** Approved by the owner and not over, whatever became of its charges: Razorpay may take money by itself. */
    static boolean autoPayApproved(Row r) {
        return live(r) && !"CREATED".equals(r.razorpayStatus());
    }

    /** Razorpay's own word for a subscription: it charges nothing more. */
    static boolean overAtRazorpay(String status) {
        return OVER.contains(status);
    }

    static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENTS_UNAVAILABLE",
                "Couldn't reach the payment service. Please try again in a minute.").retryAfter(30);
    }

    private static boolean reusable(Row r, Instant now) {
        if (r.subscriptionId() == null || !"CREATED".equals(r.razorpayStatus()) || r.subscriptionMadeAt() == null
                || !r.subscriptionMadeAt().isAfter(now.minus(REUSE_FOR))) {
            return false;
        }
        // Tanvi's P9: one made with a start_at (the first charge's day, firstCharge then) is never offered again once
        // that day is passed or too close (Razorpay wants start_at in the future): a new one charges at once instead.
        // The row's accessUntil is still the one it was made for (saveCreated: nothing paid since)
        Instant startAt = r.accessUntil().isAfter(r.subscriptionMadeAt().plus(MIN_START_AHEAD)) ? r.accessUntil()
                : null;
        return startAt == null || startAt.isAfter(now.plus(MIN_START_AHEAD));
    }

    /**
     * The free trial ends at {@code until} (FreeDays, the row held; no AutoPay is approved): what was started for the old end and could
     * still be approved is cancelled. The messages before the end start again for the new one.
     */
    void extendTrial(Row row, Instant until, Instant now) {
        planChanges.dropWaiting(row.shopId(), now, false);
        if (live(row)) {
            cancelAfterCommit(row.subscriptionId(), row.shopId(), now);   // setTrialEnd drops it
        }
        store.setTrialEnd(row, until, now);
    }

    /** A payment made this close to the end of the free days is for the time after them (a month's length varies by 3 days). */
    static final Duration FREE_DAYS_SLACK = Duration.ofDays(3);

    /**
     * A payment that pays, for a salon that has these days free (it was made before they were given and told late, or on Google Play's own
     * screen, which we can't close): it counts as always, and our team is told at once what to give back. Never given back by itself. Once
     * a payment; in the caller's transaction.
     */
    void paidForFreeDays(UUID shopId, String paymentId, long paise, Instant made, boolean googlePlay, Instant now) {
        FreeDaysStore.Given free = freeDays.of(shopId).orElse(null);
        if (free == null || paymentId.isEmpty() || paise <= 0 || !made.isBefore(free.until().minus(FREE_DAYS_SLACK))) {
            return;
        }
        String what = SubscriptionAdmin.rupees(paise) + " paid on " + day(made) + (googlePlay ? " in Google Play" : " with Razorpay")
                + ", free until " + day(free.until());
        if (store.needsAttention("PAID_FOR_FREE_DAYS", paymentId, shopId, what, now)) {
            log.error("Salon {} paid for days it has free ({}): payment {}, see Admin > Payments > By hand", shopId, what, paymentId);
            alerts.send(SecurityAlerts.Kind.PAID_FOR_FREE_DAYS, "give a salon its money back", "A salon paid for days we gave it free: "
                    + what + ".\n\nPayment: " + paymentId + "\n\n" + SubscriptionAdmin.todo("PAID_FOR_FREE_DAYS", "OPEN")
                    + "\n\nThe salon is on More \u2192 Payments \u2192 By hand.");
        }
    }

    /** {@link #paidForFreeDays} of a Razorpay charge, as its event tells it at {@code at}. */
    private void paidForFreeDays(UUID shopId, JsonNode root, Instant at, Instant now) {
        JsonNode payment = root.path("payload").path("payment").path("entity");
        paidForFreeDays(shopId, payment.path("id").asString(""), payment.path("amount").asLong(0), payment.has("created_at")
                ? Instant.ofEpochSecond(payment.path("created_at").asLong()) : at, false, now);
    }

    /**
     * Deepak's 4: a super admin stopped the salon's AutoPay (SubscriptionAdmin.stopAutoPay, in its transaction): the
     * owners are told in the app who stopped it, that nothing more is charged, and until when the salon stays on.
     */
    void tellStoppedByClozest(UUID shopId, Instant now) {
        store.find(shopId).ifPresent(after -> tellStopped(after, "SUBSCRIPTION_STOPPED_CLOZEST", "AutoPay stopped by Clozest",
                "Clozest support stopped your salon's AutoPay, so nothing more is charged. ", "set up AutoPay again.", now));
    }

    /**
     * AutoPay stopped: {@code what}, then the last day customers still find the salon (Neha's R3: never the end of the trial or the month,
     * which may be over), or that they don't any more ({@code type}_HIDDEN).
     */
    private void tellStopped(Row after, String type, String title, String what, String then, Instant now) {
        if (now.isBefore(after.bookableUntil())) {
            Instant lastDay = after.bookableUntil().minusSeconds(1);   // the midnight that closes it
            tell(after.shopId(), type, title, what + "Your salon stays on Clozest until " + day(lastDay) + "; open Clozest to " + then, now,
                    Notifications.Text.of(type, Map.of("day", dayValue(lastDay))));
        } else {
            tell(after.shopId(), type, title, what + "Your salon is hidden on Clozest and takes no new online bookings; open Clozest to pay and "
                    + "show it again.", now, Notifications.Text.of(type + "_HIDDEN", Map.of()));
        }
    }

    /** To the salon's owner, in English here and as {@code text} for an owner who reads another language. */
    void tell(UUID shopId, String type, String title, String body, Instant now, Notifications.Text text) {
        tell(shopId, type, PAY_URL, title, body, now, text);
    }

    /** tell() opening another page of the app ({@code url}). */
    void tell(UUID shopId, String type, String url, String title, String body, Instant now,
              Notifications.Text text) {
        for (UUID owner : store.owners(shopId)) {
            notifications.queue(new Notice(owner, type, shopId, now, title, body, url, Map.of())
                    .in(text.key(), text.values()));
        }
    }

    static String day(Instant at) {
        return LocalDate.ofInstant(at, INDIA).format(DAY);
    }

    /** day() as a text's value: "20 Nov 2026" with the month's name in the reader's language. */
    static Notifications.Day dayValue(Instant at) {
        return new Notifications.Day(LocalDate.ofInstant(at, INDIA), DAY_PATTERN);
    }

    private ShopMember membership(UUID userId) {
        return members.findByUserId(userId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_SHOP",
                "You haven't registered a shop yet."));
    }

    ShopMember owner(UUID userId) {
        ShopMember member = membership(userId);
        if (member.getRole() != ShopRole.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can pay.");
        }
        return member;
    }

    static ApiException notStarted() {
        return new ApiException(HttpStatus.CONFLICT, "SUBSCRIPTION_NOT_STARTED",
                "Your salon's free trial starts when our team approves it. Nothing to pay until then.");
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
