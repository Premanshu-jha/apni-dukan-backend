package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Razorpay, for the salons' subscription (the regular payment gateway, not RazorpayX):
 * <ul>
 *   <li>{@link #createSubscription}: POST https://api.razorpay.com/v1/subscriptions with the ₹500 monthly plan
 *       (RAZORPAY_PLAN_ID), signed in with the key id and secret (HTTP Basic);</li>
 *   <li>{@link #checkoutSigned}: the checkout's answer to the app is genuine (HMAC-SHA256 of
 *       "payment_id|subscription_id" with the key secret);</li>
 *   <li>{@link #webhookSigned}: a webhook is genuine (HMAC-SHA256 of the raw body with the webhook secret, in the
 *       X-Razorpay-Signature header).</li>
 * </ul>
 * Off (503 SUBSCRIPTIONS_OFF) until RAZORPAY_KEY_ID, RAZORPAY_KEY_SECRET and RAZORPAY_PLAN_ID are set; the test-mode
 * keys (rzp_test_...) work the same way, with nothing charged. Short timeouts (3 s to connect, 8 s for the answer) and
 * no retries: the owner is waiting on the payment screen and can tap again. The secrets are never logged: logs carry
 * Razorpay's HTTP status or the exception's class only.
 */
@Component
public class RazorpayGateway {

    private static final Logger log = LoggerFactory.getLogger(RazorpayGateway.class);
    public static final URI RAZORPAY = URI.create("https://api.razorpay.com");
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(8);
    /** Monthly charges a subscription runs for at most (10 years); the owner cancels long before that. */
    static final int TOTAL_COUNT = 120;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Razorpay's answer when it made a subscription: its id (sub_...) and status (CREATED). */
    public record Created(String id, String status) {
    }

    private final String keyId;
    private final String keySecret;
    private final String webhookSecret;
    private final String planId;
    private final URI endpoint;
    private final HttpClient http;

    public RazorpayGateway(@Value("${app.razorpay.key-id:}") String keyId,
                           @Value("${app.razorpay.key-secret:}") String keySecret,
                           @Value("${app.razorpay.webhook-secret:}") String webhookSecret,
                           @Value("${app.razorpay.plan-id:}") String planId,
                           @Value("${app.razorpay.endpoint:https://api.razorpay.com}") URI endpoint) {
        this.keyId = keyId.strip();
        this.keySecret = keySecret.strip();
        this.webhookSecret = webhookSecret.strip();
        this.planId = planId.strip();
        this.endpoint = endpoint;
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * The key id, its secret and RAZORPAY_PLAN_ID are set. Salons' subscriptions are sold only on the three plans
     * (PlanCatalog, with {@link #keysSet}); this is still what kirana's payments and the payments import
     * (PaymentImport, which lists that plan's old subscriptions) wait for.
     */
    public boolean configured() {
        return keysSet() && !planId.isBlank();
    }

    /** The key id and its secret are set (the three plans' Razorpay plans are PlanCatalog's). */
    public boolean keysSet() {
        return !keyId.isBlank() && !keySecret.isBlank();
    }

    /** Webhooks can be checked: the webhook secret is set. */
    public boolean webhooksConfigured() {
        return !webhookSecret.isBlank();
    }

    /** The key id the app's checkout opens with (public: it is in every checkout page). */
    public String keyId() {
        requireKeys();
        return keyId;
    }

    /** Test-mode keys (rzp_test_...): nothing real is charged. */
    public boolean testMode() {
        return keyId.startsWith("rzp_test_");
    }

    /**
     * A new subscription to Razorpay plan {@code razorpayPlanId} (one of the three plans') for this salon.
     * {@code startAt}: the first charge's day (the trial's end), or null to charge the first month as soon as the owner
     * approves AutoPay. The salon's id goes in its notes, so every webhook about it says which salon it is;
     * {@code changeId}: the plan change it is made for (in its notes too), or null.
     */
    public Created createSubscription(UUID shopId, Instant startAt, String razorpayPlanId, UUID changeId) {
        return createSubscription(shopId, startAt, razorpayPlanId, changeId, null);
    }

    /**
     * As above; {@code expireBy}: until when its AutoPay can be approved (Razorpay's expire_by; Tanvi's P9), or null
     * for Razorpay's default.
     */
    public Created createSubscription(UUID shopId, Instant startAt, String razorpayPlanId, UUID changeId,
                                      Instant expireBy) {
        requireKeys();
        if (razorpayPlanId == null || razorpayPlanId.isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SUBSCRIPTIONS_OFF",
                    "Payments aren't set up yet. Please try again later.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plan_id", razorpayPlanId);
        body.put("total_count", TOTAL_COUNT);
        body.put("quantity", 1);
        body.put("customer_notify", 0);   // the app opens the checkout itself; Razorpay sends no links of its own
        // Tanvi's P9: its approval is possible for about an hour only (as long as we offer it again), so a checkout
        // left open can't be approved days later
        if (expireBy != null) {
            body.put("expire_by", expireBy.getEpochSecond());
        }
        if (startAt != null) {
            body.put("start_at", startAt.getEpochSecond());
        }
        body.put("notes", changeId == null ? Map.of("shop_id", shopId.toString())
                : Map.of("shop_id", shopId.toString(), "plan_change_id", changeId.toString()));
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint.resolve("/v1/subscriptions"))
                    .timeout(ANSWER_TIMEOUT)
                    .header("Authorization", authorization())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                log.warn("Razorpay refused a new subscription: HTTP {}", response.statusCode());
                throw unavailable();
            }
            JsonNode answer = JSON.readTree(response.body());
            String id = answer.path("id").asString("");
            if (!id.startsWith("sub_") || id.length() > 40) {
                log.warn("Razorpay's answer to a new subscription had no usable id");
                throw unavailable();
            }
            return new Created(id, answer.path("status").asString("created").toUpperCase(java.util.Locale.ROOT));
        } catch (JacksonException e) {
            log.warn("Razorpay's answer to a new subscription wasn't readable");
            throw unavailable();
        } catch (IOException e) {
            log.warn("Razorpay didn't answer a new subscription: {}", e.getClass().getSimpleName());
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    /**
     * Cancels a subscription at once (no more charges, retries stopped). True once it is cancelled, or Razorpay says
     * it can't be because it is over already (400 "Subscription is not cancellable in cancelled status.", or expired,
     * completed). 503 PAYMENTS_UNAVAILABLE for any other answer or none; the caller tries again later.
     */
    public boolean cancelSubscription(String subscriptionId) {
        requireKeys();
        if (!subscriptionId.matches("sub_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay subscription id");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint.resolve("/v1/subscriptions/" + subscriptionId
                            + "/cancel"))
                    .timeout(ANSWER_TIMEOUT)
                    .header("Authorization", authorization())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"cancel_at_cycle_end\":0}"))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status / 100 == 2) {
                return true;
            }
            // Only Razorpay's own "it can't be cancelled any more" (already cancelled, expired or completed) counts as
            // done; any other refusal (another operation in progress, a bad request) is tried again
            String why = errorDescription(response.body());
            if (status == 400 && OVER_ALREADY.matcher(why).find()) {
                return true;
            }
            log.warn("Razorpay didn't cancel a subscription: HTTP {} {}", status, why);
            throw unavailable();
        } catch (IOException e) {
            log.warn("Razorpay didn't answer a cancel: {}", e.getClass().getSimpleName());
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    /**
     * A one-off order for {@code amountPaise} (an upgrade's difference), captured as soon as it is paid; the salon and
     * the plan change go in its notes (and the change's id as its receipt), so its webhooks say whose it is. Its id
     * (order_...). 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer.
     */
    public String createOrder(UUID shopId, UUID changeId, long amountPaise) {
        requireKeys();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountPaise);
        body.put("currency", "INR");
        body.put("receipt", changeId.toString());
        body.put("payment_capture", 1);
        body.put("notes", Map.of("shop_id", shopId.toString(), "plan_change_id", changeId.toString(),
                "purpose", "plan_difference"));
        JsonNode answer = post("/v1/orders", body, "a new order");
        String id = answer.path("id").asString("");
        if (!id.startsWith("order_") || id.length() > 40) {
            log.warn("Razorpay's answer to a new order had no usable id");
            throw unavailable();
        }
        return id;
    }

    /** The order checkout's answer (razorpay_signature) belongs to this order and payment. */
    public boolean orderSigned(String orderId, String paymentId, String signature) {
        requireKeys();
        return orderId != null && paymentId != null
                && matches(hmac(keySecret, (orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8)), signature);
    }

    /** What a refund came to: done (taken now, or the payment is refunded already), or refused (kept, and looked at). */
    /**
     * PART_PAID: Razorpay's refunds of it (made in its dashboard) cover only part of the amount; nothing asked.
     * WAITING (Siddharth's J2): refunds still on their way at Razorpay (pending, created) would cover it; nothing
     * asked, nothing changed, looked at again at the next try (one that then fails leaves it due).
     */
    public enum RefundResult { DONE, REFUSED, PART_PAID, WAITING }

    /** A refund's result, and (PART_PAID) what Razorpay's refunds of the payment add up to, processed or on the way. */
    public record RefundAnswer(RefundResult result, long atRazorpayPaise) {

        static RefundAnswer of(RefundResult result) {
            return new RefundAnswer(result, 0);
        }
    }

    /** What Razorpay's refunds of a payment add up to: processed (the money went back), and still on their way. */
    public record RefundsThere(long processedPaise, long onTheWayPaise) {

        public long total() {
            return processedPaise + onTheWayPaise;
        }
    }

    /**
     * Refunds {@code amountPaise} of a payment in full (normal speed), with {@code receipt} (Razorpay's idempotency
     * key: the same receipt again is "Duplicate receipt found", never a second refund; after a refund.failed the
     * caller sends a new one). Its refunds are read first ({@link #refundsThere}: processed ones covering it DONE,
     * pending or created ones covering it WAITING, less PART_PAID), then the payment, and again after a 400: DONE
     * only when Razorpay took the refund now, or the payment is refunded in full (amount_refunded at least its amount,
     * none on the way), or, on a duplicate
     * receipt, the payment's refunds show one with this receipt processed or still pending. Any other 400 (not enough
     * balance, a dispute, not captured, another operation in progress, a failed refund's receipt) is REFUSED: the
     * caller keeps it due and logs it. 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer.
     */
    public RefundAnswer refund(String paymentId, long amountPaise, String receipt) {
        return refund(paymentId, amountPaise, receipt, null);
    }

    /**
     * Tanvi's P12: the refund's note (notes.reason, shown in Razorpay's dashboard and to the payment's support) gives
     * the real reason for each kind kept in subscription_refunds_due.
     */
    static String refundNote(String reason) {
        return switch (reason == null ? "" : reason) {
            case "SAME_MONTH" -> "second charge for the same month";
            case "AFTER_STOP" -> "charged after AutoPay was stopped";
            case "SHOP_CLOSED" -> "charged after the salon closed";
            case "LATE_DIFFERENCE" -> "plan change paid after it was dropped or replaced";
            default -> "refund by Clozest";
        };
    }

    /** As above, with the reason it is given back ({@link #refundNote}). */
    public RefundAnswer refund(String paymentId, long amountPaise, String receipt, String reason) {
        // receipt doubles as the X-Refund-Idempotency key (at least 10 letters, digits, '-' or '_')
        requireKeys();
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay payment id");
        }
        // Siddharth's J2: Razorpay's refunds first, read once; only processed ones make it done. While pending or
        // created ones would cover it, nothing is asked and nothing changes (the payment's amount_refunded may count
        // them already, so it isn't trusted while one is on its way); one that then fails leaves it due
        RefundsThere there = refundsThere(paymentId);
        if (amountPaise > 0 && there.processedPaise() >= amountPaise) {
            return RefundAnswer.of(RefundResult.DONE);
        }
        if (there.onTheWayPaise() > 0 && (amountPaise <= 0 || there.total() >= amountPaise)) {
            return RefundAnswer.of(RefundResult.WAITING);
        }
        if (there.onTheWayPaise() == 0 && refundedInFull(paymentId)) {
            return RefundAnswer.of(RefundResult.DONE);
        }
        if (there.total() > 0) {
            // a part refunded in the dashboard: the rest is for a person there
            return new RefundAnswer(RefundResult.PART_PAID, there.total());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountPaise);
        body.put("speed", "normal");
        body.put("receipt", receipt);
        body.put("notes", Map.of("reason", refundNote(reason)));
        try {
            JsonNode answer = send("POST", "/v1/payments/" + paymentId + "/refund", body, "a refund",
                    Map.of("X-Refund-Idempotency", receipt));
            // Done only on a refund in the answer, or the payment shown refunded in full
            if (answer.path("id").asString("").startsWith("rfnd_") || refundedInFull(paymentId)) {
                return RefundAnswer.of(RefundResult.DONE);
            }
            log.error("Razorpay's answer to refunding payment {} had no refund", paymentId);
            return RefundAnswer.of(RefundResult.REFUSED);
        } catch (UnknownToRazorpay e) {
            if (refundedInFull(paymentId)) {
                return RefundAnswer.of(RefundResult.DONE);
            }
            if (e.description().toLowerCase(java.util.Locale.ROOT).contains("duplicate receipt")
                    && refunds(paymentId).stream().anyMatch(r -> receipt.equals(r.receipt())
                    && java.util.Set.of("processed", "pending", "created").contains(r.status()))) {
                return RefundAnswer.of(RefundResult.DONE);   // our refund with this receipt is on its way
            }
            log.error("Razorpay refused to refund payment {}: {}", paymentId, e.description());
            return RefundAnswer.of(RefundResult.REFUSED);
        }
    }

    /**
     * What Razorpay's refunds of this payment add up to, made from its dashboard or by us: processed, and still on
     * their way (pending, created); 0 and 0 when it knows none. 503 when Razorpay doesn't answer. Deepak's 4 and
     * Siddharth's J2: processed ones covering the amount make a refund we keep done (it leaves the failing list at its
     * next try, 10 minutes on); on-the-way ones covering it leave it waiting; less: PART_PAID.
     */
    public RefundsThere refundsThere(String paymentId) {
        List<Refund> there;
        try {
            there = refunds(paymentId);
        } catch (UnknownToRazorpay e) {
            return new RefundsThere(0, 0);   // none Razorpay knows of
        }
        long processed = there.stream().filter(r -> "processed".equals(r.status())).mapToLong(Refund::amountPaise)
                .sum();
        long onTheWay = there.stream().filter(r -> "pending".equals(r.status()) || "created".equals(r.status()))
                .mapToLong(Refund::amountPaise).sum();
        return new RefundsThere(processed, onTheWay);
    }

    private boolean refundedInFull(String paymentId) {
        Payment p = payment(paymentId);
        return p.amountPaise() > 0 && p.refundedPaise() >= p.amountPaise();
    }

    /** Captures an authorized payment (an account that doesn't capture on its own); captured already passes. */
    public void capture(String paymentId, long amountPaise) {
        requireKeys();
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay payment id");
        }
        try {
            post("/v1/payments/" + paymentId + "/capture", Map.of("amount", amountPaise, "currency", "INR"),
                    "a capture");
        } catch (UnknownToRazorpay e) {
            // Captured already (by Razorpay itself, or an earlier event): nothing to do
        }
    }

    private static final java.util.regex.Pattern CAPTURED_ALREADY =
            java.util.regex.Pattern.compile("(?i)already\\s+(been\\s+)?captured");

    /**
     * A plan change's capture from the payment_follow_ups queue (Nikhil's F3): done when Razorpay captures it, or
     * answers that it is captured already ("This payment has already been captured"), or refuses for another reason
     * while the payment is captured (asked again). Any other refusal throws {@link UnknownToRazorpay} (the queue tries
     * again, and gives up with an ERROR after its last try); 503 when Razorpay doesn't answer. {@link #capture} keeps
     * its own rule (every refusal taken as captured) for the kirana checkout's webhook.
     */
    public void captureOrConfirm(String paymentId, long amountPaise) {
        requireKeys();
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay payment id");
        }
        try {
            post("/v1/payments/" + paymentId + "/capture", Map.of("amount", amountPaise, "currency", "INR"),
                    "a capture");
        } catch (UnknownToRazorpay e) {
            if (CAPTURED_ALREADY.matcher(e.description()).find() || "captured".equals(payment(paymentId).status())) {
                return;   // captured already (by Razorpay itself, the checkout's answer, or an earlier try)
            }
            throw e;
        }
    }

    /** A Razorpay plan as Razorpay has it: its period, interval, amount and currency. */
    public record RazorpayPlan(String period, int interval, long amountPaise, String currency) {
    }

    /** GET /v1/plans/{id}. {@link UnknownToRazorpay} when it doesn't exist; 503 when Razorpay doesn't answer. */
    public RazorpayPlan plan(String planId) {
        if (!planId.matches("plan_[A-Za-z0-9]{1,36}")) {
            throw new UnknownToRazorpay("/v1/plans/?");
        }
        JsonNode p = get("/v1/plans/" + planId);
        JsonNode item = p.path("item");
        return new RazorpayPlan(p.path("period").asString(""), p.path("interval").asInt(0),
                item.path("amount").asLong(0), item.path("currency").asString(""));
    }

    /** A subscription as Razorpay has it now: status (upper case) and how it pays (card, upi, emandate, or ""). */
    public record SubscriptionInfo(String status, String paymentMethod) {

        /** A card's AutoPay: Razorpay can change its plan in place (UPI and netbanking mandates can't be). */
        public boolean card() {
            return "card".equals(paymentMethod);
        }
    }

    /**
     * A subscription now (to find an approval whose webhook was lost, and whether it is a card's). 503
     * PAYMENTS_UNAVAILABLE when Razorpay doesn't answer.
     */
    public SubscriptionInfo subscription(String subscriptionId) {
        return subscription(subscriptionId, ANSWER_TIMEOUT);
    }

    private SubscriptionInfo subscription(String subscriptionId, Duration atMost) {
        if (!subscriptionId.matches("sub_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay subscription id");
        }
        JsonNode sub = get("/v1/subscriptions/" + subscriptionId, atMost);
        return new SubscriptionInfo(sub.path("status").asString("").toUpperCase(java.util.Locale.ROOT),
                sub.path("payment_method").asString("").toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * A card subscription moves to Razorpay plan {@code razorpayPlanId} from its next charge (schedule_change_at
     * cycle_end: nothing is charged or refunded now; an upgrade's difference is our own order, paid before). A change
     * scheduled before is cancelled first, so the newest pick wins. 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't
     * answer; {@link UnknownToRazorpay} when it refuses (the caller falls back to a new subscription).
     */
    public void changePlanAtCycleEnd(String subscriptionId, String razorpayPlanId) {
        requireKeys();
        if (!subscriptionId.matches("sub_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay subscription id");
        }
        try {
            post("/v1/subscriptions/" + subscriptionId + "/cancel_scheduled_changes", Map.of(), "a scheduled change");
        } catch (UnknownToRazorpay e) {
            // None was scheduled: nothing to cancel
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plan_id", razorpayPlanId);
        body.put("schedule_change_at", "cycle_end");
        body.put("customer_notify", 0);
        send("PATCH", "/v1/subscriptions/" + subscriptionId, body, "a plan change");
    }

    private JsonNode post(String path, Map<String, Object> body, String what) {
        return send("POST", path, body, what, Map.of());
    }

    private JsonNode send(String method, String path, Map<String, Object> body, String what) {
        return send(method, path, body, what, Map.of());
    }

    private JsonNode send(String method, String path, Map<String, Object> body, String what,
                          Map<String, String> headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(endpoint.resolve(path))
                    .timeout(ANSWER_TIMEOUT)
                    .header("Authorization", authorization())
                    .header("Content-Type", "application/json");
            headers.forEach(b::header);
            HttpRequest request = b.method(method, HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 400) {
                throw new UnknownToRazorpay(path, errorDescription(response.body()));
            }
            if (response.statusCode() / 100 != 2) {
                log.warn("Razorpay refused {}: HTTP {}", what, response.statusCode());
                throw unavailable();
            }
            return JSON.readTree(response.body());
        } catch (JacksonException e) {
            log.warn("Razorpay's answer to {} wasn't readable", what);
            throw unavailable();
        } catch (IOException e) {
            log.warn("Razorpay didn't answer {}: {}", what, e.getClass().getSimpleName());
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    /** A paid invoice of a subscription: the payment that paid it and the end of the time it paid for. */
    public record PaidInvoice(String paymentId, Instant periodEnd) {
    }

    /** A payment as Razorpay has it: amount, fee (with GST), when, how much was refunded, and its order (or ""). */
    public record Payment(String id, long amountPaise, Long feePaise, Instant createdAt, String status,
                          long refundedPaise, String orderId) {

        /** Without its order (a subscription's charge). */
        public Payment(String id, long amountPaise, Long feePaise, Instant createdAt, String status,
                       long refundedPaise) {
            this(id, amountPaise, feePaise, createdAt, status, refundedPaise, "");
        }
    }

    /** A refund of a payment. */
    public record Refund(String id, long amountPaise, Instant createdAt, String status, String receipt) {

        /** Without its receipt. */
        public Refund(String id, long amountPaise, Instant createdAt, String status) {
            this(id, amountPaise, createdAt, status, "");
        }
    }

    /**
     * The paid invoices of a subscription, 100 at a time ({@code skip}: how many to pass over), for the one-time
     * import of past payments (PaymentImport). 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer.
     */
    public List<PaidInvoice> paidInvoices(String subscriptionId, int skip) {
        return paidInvoices(subscriptionId, skip, ANSWER_TIMEOUT);
    }

    private List<PaidInvoice> paidInvoices(String subscriptionId, int skip, Duration atMost) {
        if (!subscriptionId.matches("sub_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay subscription id");
        }
        JsonNode answer = get("/v1/invoices?subscription_id=" + subscriptionId + "&count=100&skip=" + skip, atMost);
        List<PaidInvoice> paid = new ArrayList<>();
        for (JsonNode invoice : answer.path("items")) {
            String paymentId = invoice.path("payment_id").asString("");
            if ("paid".equals(invoice.path("status").asString("")) && paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
                long end = invoice.path("billing_end").asLong(0);
                paid.add(new PaidInvoice(paymentId, end > 0 ? Instant.ofEpochSecond(end) : null));
            }
        }
        return paid;
    }

    /** A read about an id Razorpay doesn't have (HTTP 400 or 404): skip it, trying again won't help. */
    public static final class UnknownToRazorpay extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** Razorpay's own words for the refusal (error.description), or "". */
        private final String description;

        UnknownToRazorpay(String path) {
            this(path, "");
        }

        UnknownToRazorpay(String path, String description) {
            super("Razorpay doesn't know " + path.replaceAll("\\?.*", ""));
            this.description = description == null ? "" : description;
        }

        public String description() {
            return description;
        }
    }

    /** A subscription on our plan, as Razorpay lists it: the salon from its notes (null when it has none). */
    public record PlanSubscription(String id, String shopId) {
    }

    /**
     * Every subscription ever made on our plan, 100 at a time from {@code skip} (Razorpay keeps them all, replaced and
     * cancelled ones too). 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer.
     */
    public List<PlanSubscription> planSubscriptions(int skip) {
        List<PlanSubscription> out = new ArrayList<>();
        JsonNode answer = get("/v1/subscriptions?plan_id=" + java.net.URLEncoder.encode(planId,
                StandardCharsets.UTF_8) + "&count=100&skip=" + skip);
        for (JsonNode sub : answer.path("items")) {
            String id = sub.path("id").asString("");
            if (id.matches("sub_[A-Za-z0-9]{1,36}")) {
                String shop = sub.path("notes").path("shop_id").asString("");
                out.add(new PlanSubscription(id, shop.isBlank() ? null : shop));
            }
        }
        return out;
    }

    /**
     * A subscription and a payment exactly as Razorpay has them (their JSON entities), for a super admin's "check the
     * payment again" (SubscriptionService.checkPayments), which applies them as the webhook would. 503
     * PAYMENTS_UNAVAILABLE when Razorpay doesn't answer.
     */
    public JsonNode subscriptionEntity(String subscriptionId) {
        if (!subscriptionId.matches("sub_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay subscription id");
        }
        return get("/v1/subscriptions/" + subscriptionId);
    }

    public JsonNode paymentEntity(String paymentId) {
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay payment id");
        }
        return get("/v1/payments/" + paymentId);
    }

    /** One payment. 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer. */
    public Payment payment(String paymentId) {
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay payment id");
        }
        JsonNode p = get("/v1/payments/" + paymentId);
        JsonNode fee = p.path("fee");
        return new Payment(paymentId, p.path("amount").asLong(0), fee.isNumber() ? fee.asLong() : null,
                Instant.ofEpochSecond(p.path("created_at").asLong(0)), p.path("status").asString(""),
                p.path("amount_refunded").asLong(0), p.path("order_id").asString(""));
    }

    /** A payment's refunds. 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer. */
    public List<Refund> refunds(String paymentId) {
        if (!paymentId.matches("pay_[A-Za-z0-9]{1,36}")) {
            throw new IllegalArgumentException("Not a Razorpay payment id");
        }
        List<Refund> refunds = new ArrayList<>();
        for (JsonNode r : get("/v1/payments/" + paymentId + "/refunds?count=100").path("items")) {
            String id = r.path("id").asString("");
            if (id.matches("rfnd_[A-Za-z0-9]{1,36}")) {
                refunds.add(new Refund(id, r.path("amount").asLong(0),
                        Instant.ofEpochSecond(r.path("created_at").asLong(0)), r.path("status").asString(""),
                        r.path("receipt").asString("")));
            }
        }
        return refunds;
    }

    /**
     * Questions somebody waits for all together: from now on they take at most {@code all} in sum, each one what is left of it (and at
     * most its own 8 seconds). 503 PAYMENTS_UNAVAILABLE once it is used up, as for no answer.
     */
    public Together within(Duration all) {
        return new Together(System.nanoTime() + all.toNanos());
    }

    /** See {@link #within}. */
    public final class Together {

        private final long until;

        private Together(long until) {
            this.until = until;
        }

        /** As {@link RazorpayGateway#subscription}. */
        public SubscriptionInfo subscription(String subscriptionId) {
            return RazorpayGateway.this.subscription(subscriptionId, left());
        }

        /** As {@link RazorpayGateway#paidInvoices}, the newest 100. */
        public List<PaidInvoice> paidInvoices(String subscriptionId) {
            return RazorpayGateway.this.paidInvoices(subscriptionId, 0, left());
        }

        private Duration left() {
            Duration left = Duration.ofNanos(until - System.nanoTime());
            if (left.toMillis() <= 0) {
                log.warn("Razorpay's answers took too long together");
                throw unavailable();
            }
            return left.compareTo(ANSWER_TIMEOUT) < 0 ? left : ANSWER_TIMEOUT;
        }
    }

    private JsonNode get(String path) {
        return get(path, ANSWER_TIMEOUT);
    }

    /** The whole answer within {@code atMost}, its body too (a request's own timeout ends with its headers). */
    private JsonNode get(String path, Duration atMost) {
        requireKeys();
        HttpRequest request = HttpRequest.newBuilder(endpoint.resolve(path))
                .timeout(atMost)
                .header("Authorization", authorization())
                .GET()
                .build();
        CompletableFuture<HttpResponse<byte[]>> asked = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            HttpResponse<byte[]> response = asked.get(atMost.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            if (status == 400 || status == 404) {
                // Not Razorpay being down: it doesn't know this id (one made with the test keys, say)
                throw new UnknownToRazorpay(path);
            }
            if (status / 100 != 2) {
                log.warn("Razorpay didn't answer a read: HTTP {}", status);
                throw unavailable();
            }
            return JSON.readTree(response.body());
        } catch (JacksonException e) {
            log.warn("Razorpay's answer to a read wasn't readable");
            throw unavailable();
        } catch (ExecutionException e) {
            log.warn("Razorpay didn't answer a read: {}", e.getCause() == null ? "?" : e.getCause().getClass().getSimpleName());
            throw unavailable();
        } catch (TimeoutException e) {
            asked.cancel(true);
            log.warn("Razorpay didn't answer a read in time");
            throw unavailable();
        } catch (InterruptedException e) {
            asked.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    /** Razorpay's words for a cancel of a subscription that is over already (its cancel API's 400s). */
    static final java.util.regex.Pattern OVER_ALREADY = java.util.regex.Pattern.compile(
            "not cancellable in (cancelled|expired|completed) status", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Razorpay's error.description in an answer (cut to 200 characters), or "". */
    private static String errorDescription(byte[] body) {
        try {
            String d = JSON.readTree(body).path("error").path("description").asString("")
                    .replaceAll("[\\r\\n\\t]", " ");
            return d.length() > 200 ? d.substring(0, 200) : d;
        } catch (JacksonException e) {
            return "";
        }
    }

    private String authorization() {
        return "Basic " + Base64.getEncoder().encodeToString((keyId + ":" + keySecret).getBytes(StandardCharsets.UTF_8));
    }

    /** The checkout's answer (razorpay_signature) belongs to this payment and subscription. */
    public boolean checkoutSigned(String paymentId, String subscriptionId, String signature) {
        requireKeys();
        return matches(hmac(keySecret, (paymentId + "|" + subscriptionId).getBytes(StandardCharsets.UTF_8)),
                signature);
    }

    /** A webhook's body came from Razorpay (X-Razorpay-Signature). False without a webhook secret. */
    public boolean webhookSigned(byte[] body, String signature) {
        return webhooksConfigured() && matches(hmac(webhookSecret, body), signature);
    }

    private void requireKeys() {
        if (!keysSet()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SUBSCRIPTIONS_OFF",
                    "Payments aren't set up yet. Please try again later.");
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENTS_UNAVAILABLE",
                "Couldn't reach the payment service. Please try again in a minute.").retryAfter(30);
    }

    static String hmac(String secret, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is missing", e);
        }
    }

    private static boolean matches(String expected, String given) {
        return given != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                given.strip().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }
}
