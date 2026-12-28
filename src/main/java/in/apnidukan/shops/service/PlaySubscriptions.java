package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.domain.ShopMember;
import in.apnidukan.shops.repo.PaymentFollowUpStore;
import in.apnidukan.shops.repo.PaymentLedger;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The salon's subscription bought with Google Play in the Play Store app (the owner picked Google Play on Google's
 * choice screen). Google charges and renews it; we follow what Google says:
 * <ul>
 *   <li>{@link #confirm}: the app's purchase, checked with Google (the product, the salon it was bought for, paid
 *       until when), and the salon paid up to its end; then acknowledged (else Google refunds it after 3 days; if
 *       Google doesn't answer now, {@link #recheck} tries again every few minutes). Paying twice is never right: the
 *       salon's Razorpay subscription, if any is still live, is cancelled, and so is an older Google Play purchase of
 *       the salon (bought with another Google account, say).</li>
 *   <li>{@link #notification}: Google's Real-time developer notifications (Pub/Sub push) say a subscription renewed,
 *       failed, was cancelled, refunded or expired; Google is asked again and the salon follows. A refund or revoke
 *       takes back the paid time Google Play gave. Pub/Sub's push address carries a secret
 *       (GOOGLE_PLAY_NOTIFICATION_SECRET), checked here.</li>
 *   <li>{@link #recheck}, every hour on one server: purchases not yet acknowledged, and those near or past their end,
 *       are asked about again (a notification lost on the way changes nothing for long); purchases a salon dropped
 *       are cancelled at Google until that is done.</li>
 * </ul>
 * Only time Google was paid for counts as paid: not a free trial (the app offers none), not Google's grace period
 * while it retries a failed payment. Test purchases (licence testers) count only with
 * app.google-play.allow-test-purchases (GOOGLE_PLAY_ALLOW_TEST_PURCHASES, off in production). Google is asked outside
 * database transactions; the row is locked only to write what Google said, and an older answer never overwrites a
 * newer one.
 */
@Service
public class PlaySubscriptions {

    private static final Logger log = LoggerFactory.getLogger(PlaySubscriptions.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final int RECHECK_BATCH = 50;
    /** A round's time (its lease is longer), and a dropped purchase's wait between cancel tries. */
    static final Duration ROUND = Duration.ofMinutes(5);
    static final Duration CANCEL_RETRY = Duration.ofMinutes(30);
    /** An expired purchase without a refund or revoke notice takes its time back only this long after it ended. */
    static final Duration EXPIRED_WAIT = Duration.ofDays(1);

    private final SubscriptionService subscriptions;
    private final SubscriptionStore store;
    private final PaymentFollowUpStore queue;
    private final GooglePlay googlePlay;
    private final JobLeases leases;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final byte[] notificationSecret;
    private final boolean allowTests;
    private final boolean enabled;

    private final PaymentLedger ledger;
    private final PlanCatalog catalog;

    public PlaySubscriptions(SubscriptionService subscriptions, SubscriptionStore store, GooglePlay googlePlay,
                             JobLeases leases, PlatformTransactionManager transactions, Clock clock,
                             @Value("${app.google-play.notification-secret:}") String notificationSecret,
                             @Value("${app.google-play.allow-test-purchases:false}") boolean allowTests,
                             @Value("${app.jobs.enabled:true}") boolean enabled, PaymentLedger ledger,
                             PlanCatalog catalog, PaymentFollowUpStore queue) {
        this.catalog = catalog;
        this.queue = queue;
        this.subscriptions = subscriptions;
        this.ledger = ledger;
        this.store = store;
        this.googlePlay = googlePlay;
        this.leases = leases;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
        this.notificationSecret = notificationSecret.strip().getBytes(StandardCharsets.UTF_8);
        this.allowTests = allowTests;
        this.enabled = enabled;
    }

    /**
     * POST /shops/me/subscription/google-play (owner): the purchase the app just made (or one it found not yet
     * confirmed). 400 PLAY_PURCHASE_INVALID when Google doesn't know it, it is another product, a test purchase in
     * production, or it was bought for another salon; 409 PLAY_PURCHASE_TAKEN when another salon has it (a purchase
     * the salon dropped earlier, say); 503 IN_APP_PAYMENTS_OFF / PAYMENTS_UNAVAILABLE. Sending it again is fine.
     */
    public SubscriptionService.View confirm(UUID userId, String purchaseToken) {
        ShopMember owner = subscriptions.owner(userId);
        UUID shopId = owner.getShopId();
        Instant asked = now();
        GooglePlay.PlaySubscription play = googlePlay.subscription(purchaseToken)
                .filter(p -> p.hasAny(catalog.ourProducts()))
                .filter(p -> p.accountId().equals(shopId.toString()))
                .filter(p -> allowTests || !p.test())
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "PLAY_PURCHASE_INVALID",
                        "Google Play doesn't show this payment for your salon."));
        Long orderTotal = orderTotal(play);
        Boolean attached = transactions.execute(s -> {
            Row row = store.lock(shopId).orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,
                    "SUBSCRIPTION_NOT_STARTED", "Your salon's free trial starts once our team approves it."));
            Optional<Row> holder = store.lockByPlayToken(purchaseToken);
            if (holder.isPresent() && !holder.get().shopId().equals(shopId) || store.dropped(purchaseToken)) {
                throw new ApiException(HttpStatus.CONFLICT, "PLAY_PURCHASE_TAKEN",
                        "This Google Play payment no longer belongs to your salon.");
            }
            return apply(row, purchaseToken, play, orderTotal, false, asked, now());
        });
        // Only a purchase the salon has now (one it doesn't keep is left for Google to refund)
        if (Boolean.TRUE.equals(attached)) {
            acknowledge(purchaseToken, play);
        }
        return subscriptions.mine(userId);
    }

    /**
     * POST /payments/google-play/notifications?secret=...: one Pub/Sub push. 403 BAD_SECRET without the right secret.
     * Returns what happened; an answer other than 2xx makes Pub/Sub send it again (Google not answering: 503).
     */
    public String notification(String secret, byte[] body) {
        if (notificationSecret.length == 0 || secret == null
                || !MessageDigest.isEqual(notificationSecret, secret.strip().getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "BAD_SECRET", "Not from Google Play.");
        }
        return fromGoogle(body);
    }

    /**
     * Imran's F3: one Pub/Sub push whose OIDC token was checked (GooglePushTokens, by the controller): handled as
     * {@link #notification}.
     */
    public String fromGoogle(byte[] body) {
        String token;
        boolean revoked;
        try {
            JsonNode push = JSON.readTree(body);
            byte[] data = Base64.getDecoder().decode(push.path("message").path("data").asString(""));
            JsonNode note = JSON.readTree(data);
            if (note.has("testNotification")) {
                return "TEST";
            }
            // A subscription's news, or a voided (refunded) purchase: either way, Google is asked about it again
            token = note.has("voidedPurchaseNotification")
                    ? note.path("voidedPurchaseNotification").path("purchaseToken").asString("")
                    : note.path("subscriptionNotification").path("purchaseToken").asString("");
            // Refunded (voided) or revoked (SUBSCRIPTION_REVOKED, 12): only then is paid time taken back
            revoked = note.has("voidedPurchaseNotification")
                    || note.path("subscriptionNotification").path("notificationType").asInt(0) == 12;
        } catch (JacksonException | IllegalArgumentException e) {
            return "IGNORED";   // not ours to retry: a 2xx stops Pub/Sub sending it again
        }
        if (!GooglePlay.token(token)) {
            return "IGNORED";
        }
        return refresh(token, revoked);
    }

    /** Asks Google about one purchase and writes what it says (no refund or revoke signal: the recheck). */
    String refresh(String purchaseToken) {
        return refresh(purchaseToken, false);
    }

    /**
     * As above; {@code revoked}: Google said it refunded or revoked it, so time it took back is taken back here too.
     * An expired purchase without that takes it back only once it is still the salon's a day after it ended
     * ({@link #EXPIRED_WAIT}: by then a plan change's new purchase would have replaced it).
     */
    String refresh(String purchaseToken, boolean revoked) {
        Instant asked = now();
        Optional<GooglePlay.PlaySubscription> found = googlePlay.subscription(purchaseToken)
                .filter(p -> p.hasAny(catalog.ourProducts()))
                .filter(p -> allowTests || !p.test());
        if (found.isEmpty()) {
            transactions.executeWithoutResult(s -> store.playChecked(purchaseToken, now()));
            return "UNKNOWN";
        }
        GooglePlay.PlaySubscription play = found.get();
        Long orderTotal = orderTotal(play);
        Boolean known = transactions.execute(s -> {
            Optional<Row> row = store.lockByPlayToken(purchaseToken);
            if (row.isEmpty()) {
                if (store.dropped(purchaseToken)) {
                    // A purchase the salon dropped: never again. Tanvi's P4: unless Google charged it after all (its
                    // renewal went through in the moment the owner switched to Razorpay): that order is refunded
                    recoveredAfterDrop(purchaseToken, play, orderTotal, asked, now());
                    return false;
                }
                // A plan change on Google Play gave a new token naming the old one (linkedPurchaseToken), bought for
                // the same salon (or naming none)
                if (play.linkedPurchaseToken() != null) {
                    row = store.lockByPlayToken(play.linkedPurchaseToken()).filter(r -> play.accountId().isBlank()
                            || play.accountId().equals(r.shopId().toString()));
                }
            }
            if (row.isEmpty()) {
                // Bought, but the app never confirmed it (closed at the wrong moment): the salon it was bought for
                row = shopOf(play.accountId()).flatMap(store::lock);
            }
            return row.isPresent() && apply(row.get(), purchaseToken, play, orderTotal, revoked, asked, now());
        });
        if (Boolean.TRUE.equals(known)) {
            acknowledge(purchaseToken, play);
            return "UPDATED";
        }
        return "UNKNOWN";
    }

    /**
     * Google's word (asked at {@code asked}) on a purchase of the salon, the row locked. A purchase other than the
     * salon's own is taken only when it is paid for and the salon's isn't renewing any more (a new purchase after the
     * old one ended or was cancelled), or it renews too and runs later (a second one bought meanwhile, with another
     * Google account): the older one is then dropped and cancelled. An old, cancelled purchase found later never
     * replaces a renewing one. Paid time moves the
     * salon's paid-up end; a refund or revoke takes back what Google Play gave; a renewing purchase stops the salon's
     * Razorpay subscription. Returns whether the salon has this purchase now.
     */
    private boolean apply(Row row, String purchaseToken, GooglePlay.PlaySubscription play, Long orderTotal,
                          boolean revoked, Instant asked, Instant now) {
        Row salon = row;
        String own = row.playToken();
        boolean proration = false;
        if (own != null && !own.equals(purchaseToken)) {
            // Google replaced the salon's purchase with this one (a plan change: an upgrade gets a new token)
            boolean replaces = own.equals(play.linkedPurchaseToken());
            // ...charged at once for the rest of the same month (CHARGE_PRORATED_PRICE): a difference, not a month
            proration = replaces && play.expiresAt() != null && row.paidUntil() != null
                    && !play.expiresAt().isAfter(row.paidUntil());
            boolean newer = play.autoRenewing() && play.expiresAt() != null
                    && (row.playExpiresAt() == null || play.expiresAt().isAfter(row.playExpiresAt()));
            if (!replaces && (!play.paid() || row.playRenewing(now) && !newer)) {
                return false;   // the salon keeps the purchase it has
            }
            // A replaced one is retired, never cancelled at Google (that would undo the change), nor refunded (F2)
            store.dropPlay(row.shopId(), own, row.playProduct(), replaces ? SubscriptionStore.DropReason.REPLACED
                    : SubscriptionStore.DropReason.SUPERSEDED, now);
            salon = store.lock(row.shopId()).orElseThrow();
        }
        if (!store.savePlay(salon.shopId(), purchaseToken, play.state(), play.expiresAt(),
                play.autoRenewing() && play.entitled(), play.acknowledged(), asked, now)) {
            return true;   // a newer answer is there already
        }
        Plans plans = plans(play, asked);
        store.savePlayPlans(salon.shopId(), plans.now() == null ? null : plans.now().name(),
                plans.next() == null ? null : plans.next().name(), plans.product(), now);
        if (play.paid()) {
            String planName = plans.now() == null ? null : plans.now().name();
            // What Google took: the order's own total (an upgrade charged at once is Google's pro-rated amount)
            long paise = orderTotal != null ? orderTotal : play.pricePaise() != null ? play.pricePaise()
                    : catalog.price(plans.now()) * 100L;
            // A plan raised within the month only for a new order Google charged now (an upgrade's proration);
            // otherwise the month keeps the plan it was paid for until its end
            boolean newOrder = play.orderId() != null && ledger.chargeAmount(play.orderId()).isEmpty()
                    && orderTotal != null && orderTotal > 0;
            subscriptions.paidByPlay(salon, play.expiresAt(), planName, (int) (paise / 100), now);
            if (planName != null && newOrder) {
                store.playPaidPlan(salon.shopId(), planName, play.expiresAt(), now);
            }
            // The period's order in the payments ledger (analytics); each renewal is a new order
            if (play.orderId() != null) {
                if (ledger.chargeAmount(play.orderId()).isEmpty()) {
                    subscriptions.paidForFreeDays(salon.shopId(), play.orderId(), paise, paidAt(play.expiresAt(), asked), true, now);
                }
                ledger.charge(new PaymentLedger.Charge(salon.shopId(), PaymentLedger.Source.GOOGLE_PLAY,
                        play.orderId(), paise, null, paidAt(play.expiresAt(), asked), play.expiresAt(), play.test(),
                        false, planName, proration ? PaymentLedger.DIFFERENCE : PaymentLedger.CYCLE, null), now);
            }
        } else if (play.over() && play.expiresAt() != null && (revoked
                || !"SUBSCRIPTION_STATE_EXPIRED".equals(play.state()) || !play.replaced()
                || asked.isAfter(play.expiresAt().plus(EXPIRED_WAIT)))) {
            // Expired before the time it paid for, and not for a replacement: a refund or revoke whose notice was
            // lost, taken back (as the hourly recheck always did). Replaced (a plan change): its successor carries the
            // time, so wait; still the salon's a day after it ended (no successor came): taken back then
            if (store.takeBackPlay(salon, play.expiresAt(), now)) {
                log.info("Google Play took back salon {}'s payment: its paid time goes back", salon.shopId());
                // Refunded or revoked: the order's money goes back in the payments ledger (Google says no amount:
                // all of it)
                if (play.orderId() != null) {
                    ledger.chargeAmount(play.orderId()).ifPresent(amount -> ledger.refund(play.orderId(),
                            play.orderId() + ":refund", amount, asked, false, now));
                }
            }
        }
        // Paying twice is never right: Google Play renews by itself, so the salon's Razorpay subscription stops
        if (play.paid() && play.autoRenewing()) {
            subscriptions.stopRazorpayForPlay(salon, now);
        }
        return true;
    }

    /**
     * Tanvi's P4: Google says a purchase the salon dropped is paid (a renewal or a retry that went through after we
     * dropped it, the owner having paid with Razorpay meanwhile): the order, not seen before, is recorded in the
     * payments ledger (Google's money, the salon's) and queued to be refunded through Google's Orders API with revoke
     * (PaymentFollowUpJob), and the Razorpay payment is kept. Only an order new to the ledger whose paid time runs
     * past the drop: an order the salon was credited for before it dropped the purchase is never refunded. Once per
     * order (its ledger row and its queue row are keyed by it). In the caller's transaction.
     */
    void recoveredAfterDrop(String purchaseToken, GooglePlay.PlaySubscription play, Long orderTotal, Instant asked,
                            Instant now) {
        if (!play.paid() || play.orderId() == null || play.expiresAt() == null
                || ledger.chargeAmount(play.orderId()).isPresent()) {
            return;
        }
        Optional<SubscriptionStore.Dropped> dropped = store.droppedBy(purchaseToken);
        if (dropped.isEmpty() || !play.expiresAt().isAfter(dropped.get().at())) {
            return;
        }
        // Nikhil's F2: a purchase Google replaced (a plan change in Play) is never refunded with revoke: that could
        // stop the owner's new plan at Google. One dropped before its reason was kept: by hand, never on its own
        SubscriptionStore.DropReason reason = dropped.get().reason();
        if (reason == SubscriptionStore.DropReason.REPLACED || reason == null) {
            if (reason == null) {
                log.error("Google Play charged salon {}'s purchase dropped before V245 (reason unknown), order {}: "
                        + "see Admin > Payments > By hand", dropped.get().shopId(), play.orderId());
                store.needsAttention("PLAY_DROP_NO_REASON", play.orderId(), dropped.get().shopId(), null, now);
            } else {
                log.warn("Google Play charged a purchase it replaced for salon {} (order {}): not refunded",
                        dropped.get().shopId(), play.orderId());
            }
            return;
        }
        Plans plans = plans(play, asked);
        long paise = orderTotal != null ? orderTotal : play.pricePaise() != null ? play.pricePaise()
                : catalog.price(plans.now()) * 100L;
        UUID shopId = dropped.get().shopId();
        ledger.charge(new PaymentLedger.Charge(shopId, PaymentLedger.Source.GOOGLE_PLAY, play.orderId(), paise, null,
                paidAt(play.expiresAt(), asked), play.expiresAt(), play.test(), false,
                plans.now() == null ? null : plans.now().name(), PaymentLedger.CYCLE, null), now);
        if (queue.add(PaymentFollowUpStore.Kind.PLAY_ORDER_REFUND, play.orderId(), shopId, null, purchaseToken, paise,
                now)) {
            log.error("Google Play charged salon {}'s purchase after it was dropped (the owner pays with Razorpay "
                    + "now): order {} is refunded through Google", shopId, play.orderId());
        }
    }

    /**
     * Tanvi's P4: the Google orders of dropped purchases still to refund (PaymentFollowUpJob's round), each claimed
     * first; a refund Google took is written in the payments ledger once. Returns how many Google took.
     */
    public int retryOrderRefunds(int limit) {
        if (!googlePlay.configured()) {
            return 0;
        }
        // G2: a claim gone stale after its last try is given up (done by hand), never taken again
        List<PaymentFollowUpStore.Due> failed = transactions.execute(s ->
                queue.failStale(PaymentFollowUpStore.Kind.PLAY_ORDER_REFUND, now()));
        for (PaymentFollowUpStore.Due f : failed == null ? List.<PaymentFollowUpStore.Due>of() : failed) {
            log.error("Couldn't refund Google order {} (salon {}) after {} tries (its server stopped each time): "
                    + "refund it by hand in Play Console › Order management", f.refId(), f.shopId(), f.attempts());
        }
        List<PaymentFollowUpStore.Due> due = transactions.execute(s ->
                queue.claim(PaymentFollowUpStore.Kind.PLAY_ORDER_REFUND, now(), limit));
        int done = 0;
        List<PaymentFollowUpStore.Due> claimed = due == null ? List.of() : due;
        for (int i = 0; i < claimed.size(); i++) {
            PaymentFollowUpStore.Due o = claimed.get(i);
            GooglePlay.Refunded answer;
            try {
                answer = googlePlay.refundOrderAnswer(o.refId());
            } catch (RuntimeException e) {
                answer = GooglePlay.Refunded.UNAVAILABLE;
            }
            boolean refunded = answer == GooglePlay.Refunded.DONE;
            if (answer == GooglePlay.Refunded.UNAVAILABLE) {
                // Imran's F6: Google isn't answering (a connection error, 5xx or 429): this one tries again later,
                // the rest go back untried (their try not counted), as recheck stops at Google's first silence
                if (Boolean.TRUE.equals(transactions.execute(s -> queue.notDone(o, now())))) {
                    log.error("Google didn't take the refund of order {} (salon {}) after {} tries: refund it by hand "
                            + "in Play Console › Order management", o.refId(), o.shopId(), o.attempts());
                }
                List<PaymentFollowUpStore.Due> rest = claimed.subList(i + 1, claimed.size());
                transactions.executeWithoutResult(s -> rest.forEach(queue::release));
                log.warn("Google isn't answering: {} order refunds wait for the next round", rest.size() + 1);
                break;
            }
            if (refunded) {
                Instant at = now();
                transactions.executeWithoutResult(s -> {
                    if (queue.done(o, at)) {
                        ledger.refund(o.refId(), o.refId() + ":refund", o.amountPaise(), at, false, at);
                    }
                });
                done++;
            } else if (Boolean.TRUE.equals(transactions.execute(s -> queue.notDone(o, now())))) {
                log.error("Google didn't take the refund of order {} (salon {}) after {} tries: refund it by hand in "
                        + "Play Console › Order management", o.refId(), o.shopId(), o.attempts());
            }
        }
        return done;
    }

    /**
     * The plans of a purchase: the highest plan paid for now among its line items, the plan a deferred change moves to
     * at the renewal (deferredItemReplacement, or a second, lower item that renews), and the product paid for now.
     */
    record Plans(Plan now, Plan next, String product) {
    }

    Plans plans(GooglePlay.PlaySubscription play, Instant asked) {
        Plan current = null;
        String product = null;
        for (GooglePlay.LineItem item : play.items()) {
            Optional<Plan> p = catalog.planOfProduct(item.productId());
            boolean paidNow = item.expiresAt() != null && item.expiresAt().isAfter(asked);
            if (p.isPresent() && paidNow && (current == null || p.get().compareTo(current) > 0)) {
                current = p.get();
                product = item.productId();
            }
        }
        if (current == null) {
            current = catalog.planOfProduct(play.productId()).orElse(null);
            product = play.productId();
        }
        Plan next = null;
        for (GooglePlay.LineItem item : play.items()) {
            if (item.deferredProductId() != null) {
                next = catalog.planOfProduct(item.deferredProductId()).orElse(next);
            }
        }
        if (next == null && current != null) {
            for (GooglePlay.LineItem item : play.items()) {
                Optional<Plan> p = catalog.planOfProduct(item.productId());
                if (item.autoRenewing() && p.isPresent() && p.get().compareTo(current) < 0) {
                    next = p.get();
                }
            }
        }
        return new Plans(current, next == current ? null : next, product);
    }

    /** Google's total for the purchase's latest order (asked outside any transaction), or null. */
    private Long orderTotal(GooglePlay.PlaySubscription play) {
        if (!play.paid() || play.orderId() == null) {
            return null;
        }
        Optional<Long> total = googlePlay.orderTotalPaise(play.orderId());
        if (total.isEmpty()) {
            log.warn("Google Play didn't give an order's total: its list price is recorded");
        }
        return total.orElse(null);
    }

    /** Acknowledged at Google if not yet; a failure is only logged (recheck tries again in a few minutes). */
    private void acknowledge(String purchaseToken, GooglePlay.PlaySubscription play) {
        if (play.acknowledged() || !play.entitled()) {
            return;
        }
        try {
            googlePlay.acknowledge(purchaseToken, plans(play, now()).product());
            transactions.executeWithoutResult(s -> store.playAcknowledged(purchaseToken));
        } catch (ApiException e) {
            log.warn("Google Play didn't take the acknowledgement now; will try again");
        }
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void scheduled() {
        if (enabled && googlePlay.configured()) {
            leases.runExclusively("play-recheck", ROUND.multipliedBy(2), this::recheck);
        }
    }

    /** One round; returns how many purchases were asked about. Called by tests too. */
    public int recheck() {
        Instant now = now();
        long stopAt = System.nanoTime() + ROUND.toNanos();
        List<String> tokens = transactions.execute(s -> store.playTokensToCheck(now, RECHECK_BATCH));
        int asked = 0;
        for (String token : tokens == null ? List.<String>of() : tokens) {
            if (System.nanoTime() - stopAt > 0) {
                break;
            }
            try {
                refresh(token);
                asked++;
            } catch (ApiException e) {
                log.warn("Google Play didn't answer about a subscription; will ask again");
                break;   // Google is down: the rest wait for the next round
            }
        }
        List<String> drops = transactions.execute(s -> store.dropsDue(now, now.plus(CANCEL_RETRY), RECHECK_BATCH));
        for (String token : drops == null ? List.<String>of() : drops) {
            if (System.nanoTime() - stopAt > 0) {
                break;
            }
            String product = transactions.execute(s -> store.droppedProduct(token).orElse(null));
            if (googlePlay.cancel(token, product)) {
                transactions.executeWithoutResult(s -> store.dropCancelled(token));
            } else {
                log.warn("Couldn't stop a dropped Google Play purchase renewing; will try again");
            }
        }
        return asked;
    }

    private static Optional<UUID> shopOf(String id) {
        try {
            return id == null || id.isEmpty() ? Optional.empty() : Optional.of(UUID.fromString(id));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * When a Google Play period was paid: Google's answer names no time for its order, so the start of the monthly
     * period it pays for (a month before its end), never later than when we asked. A purchase seen for the first time
     * long after it was made (the first check after deploy, a late notice) counts in the month it was paid.
     */
    static Instant paidAt(Instant expiresAt, Instant asked) {
        if (expiresAt == null) {
            return asked;
        }
        Instant start = expiresAt.atZone(java.time.ZoneOffset.UTC).minusMonths(1).toInstant();
        return start.isBefore(asked) ? start : asked;
    }
}
