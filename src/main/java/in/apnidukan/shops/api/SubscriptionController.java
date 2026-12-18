package in.apnidukan.shops.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import in.apnidukan.shops.service.PlanChanges;
import in.apnidukan.shops.service.PlaySubscriptions;
import in.apnidukan.shops.service.SubscriptionService;
import in.apnidukan.shops.service.SubscriptionService.Checkout;
import in.apnidukan.shops.service.SubscriptionService.View;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Duration;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The salon's subscription in the partner app (see {@link SubscriptionService}): its state, the payment screen's
 * Razorpay checkout, and the checkout's signed answer.
 */
@RestController
@RequestMapping("/api/v1/shops/me/subscription")
public class SubscriptionController {

    /** The checkout's answer, as Razorpay gives it to the app. */
    public record Confirm(@NotBlank @Size(max = 40) String razorpayPaymentId,
                          @NotBlank @Size(max = 40) String razorpaySubscriptionId,
                          @NotBlank @Size(max = 128) String razorpaySignature) {
    }

    /**
     * The Play Store app's checkout after the owner picked Razorpay on Google's choice screen: Google's token (none from
     * the website, which sends no body).
     */
    public record CheckoutRequest(@Size(max = 1000) String externalTransactionToken, @Size(max = 5) String plan) {
    }

    /**
     * A plan change: START, GROW or PRO. From the Play Store app after Razorpay was picked on Google's choice screen,
     * with the externalTransactionToken Google gave the app for this change (none from the website).
     */
    public record PlanRequest(@NotBlank @Size(max = 5) String plan, @Size(max = 1000) String externalTransactionToken) {
    }

    /** The difference's order checkout answer, as Razorpay gives it to the app. */
    public record DifferencePaid(@NotNull UUID changeId, @NotBlank @Size(max = 40) String razorpayPaymentId,
                                 @NotBlank @Size(max = 40) String razorpayOrderId,
                                 @NotBlank @Size(max = 128) String razorpaySignature) {
    }

    /** The new AutoPay's checkout answer for a plan change. */
    public record PlanConfirm(@NotNull UUID changeId, @NotBlank @Size(max = 40) String razorpayPaymentId,
                              @NotBlank @Size(max = 40) String razorpaySubscriptionId,
                              @NotBlank @Size(max = 128) String razorpaySignature) {
    }

    /** The Play Store app's Google Play purchase (the owner picked Google Play on Google's choice screen). */
    public record PlayPurchase(@NotBlank @Size(max = 1000) String purchaseToken) {
    }

    private final SubscriptionService subscriptions;
    private final PlaySubscriptions play;
    private final CurrentUserProvider currentUser;
    private final PlanChanges planChanges;
    private final RateLimiter limits;
    /** Plan picks (a change, or a checkout for a plan) one owner may start in an hour. */
    static final int PLAN_PICKS_PER_HOUR = 10;
    /**
     * Checkout answers for a plan change (the difference paid, the new AutoPay approved) one owner may send in an
     * hour: each asks Razorpay about the payment (and may capture it), so a script can't use the salon's account to
     * flood Razorpay. The app sends one per payment; a few retries fit easily.
     */
    static final int PLAN_ANSWERS_PER_HOUR = 20;
    /**
     * Nikhil's F1, Neha's R2: checkouts one owner (the salon's one owner: so one salon) may start in an hour. Each
     * asks Razorpay for a subscription, so a script looping checkout, stop, checkout can't spend Clozest's
     * account-wide Razorpay quota: a stop can only cancel what a checkout made, so this bounds the loop. A reply
     * 409 PAYMENT_STARTING (a second tap while the first is opening it) isn't counted. Stopping AutoPay has its own,
     * much higher limit ({@link #STOPS_PER_HOUR}).
     */
    static final int CHECKOUTS_PER_HOUR = 10;
    /**
     * Imran's F8: AutoPay stops one owner may ask in an hour, on their own counter: far above any real use (a stop is
     * idempotent: the second finds nothing), so an owner can always stop, but a script can't keep the salon's row lock
     * busy. 429 TOO_MANY_REQUESTS with Retry-After past it.
     */
    static final int STOPS_PER_HOUR = 60;

    public SubscriptionController(SubscriptionService subscriptions, PlaySubscriptions play,
                                  CurrentUserProvider currentUser, PlanChanges planChanges, RateLimiter limits) {
        this.planChanges = planChanges;
        this.limits = limits;
        this.subscriptions = subscriptions;
        this.play = play;
        this.currentUser = currentUser;
    }

    /**
     * Anyone in the salon: its trial, AutoPay and until when customers can find it (and its plans).
     * The Play Store app adds ?app=play. 404 NO_SHOP.
     */
    @GetMapping
    public View mine(@RequestParam(name = "app", required = false) String app) {
        return subscriptions.mine(currentUser.get().userId(), "play".equals(app));
    }

    /**
     * Owner: stops the salon's Razorpay AutoPay (Pooja's M2); the month paid is kept. 200 the subscription after (also
     * when there was nothing to stop: a second tap). 403 OWNER_ONLY, 409 SUBSCRIPTION_NOT_STARTED, 409
     * STOP_IN_GOOGLE_PLAY (Google Play renews it: stopped in Play's subscriptions page, not here). Its own limit,
     * never the checkouts' ({@link #STOPS_PER_HOUR}; R2, F8): 429 TOO_MANY_REQUESTS with Retry-After past it.
     */
    @PostMapping("/stop-autopay")
    public View stopAutoPay() {
        requireLeft("autopay-stops:" + currentUser.get().userId(), STOPS_PER_HOUR,
                "You've stopped AutoPay many times in the last hour. Please try again a little later.");
        return subscriptions.stopMyAutoPay(currentUser.get().userId());
    }

    /**
     * Owner: what to open Razorpay's checkout with. 403 OWNER_ONLY, 409 SUBSCRIPTION_NOT_STARTED (not approved yet),
     * 409 ALREADY_SUBSCRIBED, 409 PAYMENT_STARTING (another tap is opening it), 503 SUBSCRIPTIONS_OFF,
     * 503 PAYMENTS_UNAVAILABLE. From the Play Store app with {"externalTransactionToken"} (Razorpay picked on Google's
     * choice screen): 503 IN_APP_PAYMENTS_OFF while Google Play isn't set up on the server. 429 TOO_MANY_REQUESTS
     * with Retry-After ({@link #CHECKOUTS_PER_HOUR}; a 409 PAYMENT_STARTING reply isn't counted).
     */
    @PostMapping("/checkout")
    public Checkout checkout(@Valid @RequestBody(required = false) CheckoutRequest body) {
        UUID userId = currentUser.get().userId();
        String token = body == null || body.externalTransactionToken() == null
                || body.externalTransactionToken().isBlank() ? null : body.externalTransactionToken().strip();
        String plan = body == null || body.plan() == null || body.plan().isBlank() ? null : body.plan().strip();
        requireLeft(CHECKOUTS + userId, CHECKOUTS_PER_HOUR,
                "You've opened AutoPay many times in the last hour. Please try again a little later.");
        if (plan != null) {
            requirePlanPicksLeft(userId);
        }
        try {
            return subscriptions.checkout(userId, token, plan);
        } catch (ApiException e) {
            if ("PAYMENT_STARTING".equals(e.getCode())) {
                // R2: a second tap while the first opens it: answered, never counted
                giveBack(CHECKOUTS + userId);
                if (plan != null) {
                    giveBack("plan-picks:" + userId);
                }
            }
            throw e;
        }
    }

    private static final String CHECKOUTS = "checkouts:";

    private void giveBack(String key) {
        try {
            limits.giveBack(key);
        } catch (DataAccessException redisDown) {
            // Redis not answering: the hit stays (or was never counted)
        }
    }

    /**
     * Owner, from the Play Store app: the Google Play purchase just made; the salon shows as paid at once. 400
     * PLAY_PURCHASE_INVALID, 409 PLAY_PURCHASE_TAKEN, 409 SUBSCRIPTION_NOT_STARTED, 503 IN_APP_PAYMENTS_OFF,
     * 503 PAYMENTS_UNAVAILABLE.
     */
    @PostMapping("/google-play")
    public View googlePlay(@Valid @RequestBody PlayPurchase body) {
        return play.confirm(currentUser.get().userId(), body.purchaseToken());
    }

    /**
     * Owner: change plan (see PlanChanges.change for the answers): what to pay now and the checkout to open
     * (the difference's order, or the new AutoPay), or nothing (a card's AutoPay changed in place).
     */
    @PostMapping("/plan")
    public PlanChanges.PlanCheckout changePlan(@Valid @RequestBody PlanRequest body,
                                               @RequestParam(name = "app", required = false) String app) {
        requirePlanPicksLeft(currentUser.get().userId());
        String token = body.externalTransactionToken() == null || body.externalTransactionToken().isBlank() ? null
                : body.externalTransactionToken().strip();
        // Google's token comes only from the Play Store app (?app=play)
        return planChanges.change(currentUser.get().userId(), body.plan().strip(), "play".equals(app) ? token : null);
    }

    /**
     * At most {@link #PLAN_PICKS_PER_HOUR} plan picks an hour per owner (each can ask Razorpay for an order or a
     * subscription): one more is 429 TOO_MANY_REQUESTS with Retry-After. Redis not answering lets it through.
     */
    private void requirePlanPicksLeft(UUID userId) {
        requireLeft("plan-picks:" + userId, PLAN_PICKS_PER_HOUR,
                "You've picked a plan many times in the last hour. Please try again a little later.");
    }

    /** At most {@link #PLAN_ANSWERS_PER_HOUR} plan-change checkout answers an hour per owner, as above. */
    private void requirePlanAnswersLeft(UUID userId) {
        requireLeft("plan-answers:" + userId, PLAN_ANSWERS_PER_HOUR,
                "Too many payment answers in the last hour. Please try again a little later.");
    }

    private void requireLeft(String key, int perHour, String message) {
        try {
            if (!limits.tryHit(key, perHour, Duration.ofHours(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message)
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            // Redis not answering: let it through (Razorpay's own limits still hold)
        }
    }

    /**
     * Owner: the difference's checkout answer; the higher plan starts at once. 400 PAYMENT_NOT_CONFIRMED, 429
     * TOO_MANY_REQUESTS (more than {@link #PLAN_ANSWERS_PER_HOUR} answers in an hour).
     */
    @PostMapping("/plan/difference")
    public View differencePaid(@Valid @RequestBody DifferencePaid body,
                               @RequestParam(name = "app", required = false) String app) {
        requirePlanAnswersLeft(currentUser.get().userId());
        planChanges.differencePaid(currentUser.get().userId(), body.changeId(), body.razorpayOrderId(),
                body.razorpayPaymentId(), body.razorpaySignature());
        return subscriptions.mine(currentUser.get().userId(), "play".equals(app));   // the Play app's options too
    }

    /**
     * Owner: the new AutoPay's checkout answer. The change shows as approved (being confirmed) until Razorpay's webhook
     * makes the new AutoPay the salon's. 400 PAYMENT_NOT_CONFIRMED, 429 TOO_MANY_REQUESTS (as /plan/difference).
     */
    @PostMapping("/plan/confirm")
    public View planApproved(@Valid @RequestBody PlanConfirm body,
                             @RequestParam(name = "app", required = false) String app) {
        requirePlanAnswersLeft(currentUser.get().userId());
        planChanges.approved(currentUser.get().userId(), body.changeId(), body.razorpayPaymentId(),
                body.razorpaySubscriptionId(), body.razorpaySignature());
        return subscriptions.mine(currentUser.get().userId(), "play".equals(app));   // the Play app's options too
    }

    /** Owner: the checkout's answer; AutoPay shows as on at once. 400 PAYMENT_NOT_CONFIRMED if it doesn't check out. */
    @PostMapping("/confirm")
    public View confirm(@Valid @RequestBody Confirm body) {
        return subscriptions.confirm(currentUser.get().userId(), body.razorpayPaymentId(),
                body.razorpaySubscriptionId(), body.razorpaySignature());
    }
}
