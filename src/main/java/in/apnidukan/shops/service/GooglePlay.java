package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.google.GoogleServiceAccount;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The Google Play Developer API, for the Play Store partner app's subscription (user choice billing, India): in the
 * app the owner picks Razorpay or Google Play on Google's own choice screen.
 * <ul>
 *   <li>{@link #subscription}: a Google Play purchase (its purchaseToken) as Google has it now
 *       (purchases.subscriptionsv2.get): state, product, until when it is paid, auto-renewing, the salon it was bought
 *       for (obfuscatedExternalAccountId, set by the app) and whether it was acknowledged;</li>
 *   <li>{@link #acknowledge}: a new purchase must be acknowledged within 3 days or Google refunds it;</li>
 *   <li>{@link #cancel}: stops a Google Play subscription renewing (the salon closed or changed hands);</li>
 *   <li>{@link #reportExternal}: a payment made with Razorpay after the owner picked it on Google's choice screen,
 *       reported to Google within 24 hours (externaltransactions.createexternaltransaction), the first with the
 *       externalTransactionToken the app got, the next ones (each month's charge) naming the first.</li>
 * </ul>
 * Signed in as the Play Console's service account (GOOGLE_PLAY_SERVICE_ACCOUNT, {@link GoogleServiceAccount}). Off
 * without it: the app then offers no in-app payment (the subscription's view says so), and nothing else changes.
 * The tokens are secrets and never logged.
 */
@Component
public final class GooglePlay {

    private static final Logger log = LoggerFactory.getLogger(GooglePlay.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final String SCOPE = "https://www.googleapis.com/auth/androidpublisher";
    /** What a purchase or transaction token looks like (Google's are long base64-ish strings). */
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._:-]{10,1000}");
    /** Google documents no alphabet for externalTransactionToken: anything printable, no spaces (it goes in JSON). */
    private static final Pattern EXTERNAL_TOKEN = Pattern.compile("[\\x21-\\x7E]{10,1000}");

    private final GoogleServiceAccount account;
    private final String packageName;
    private final String productId;
    /** The three plans' products (GOOGLE_PLAY_PRODUCT_ID_START, _GROW, _PRO), the empty ones left out. */
    private final java.util.List<String> planProducts;
    private final URI api;
    private final HttpClient http;

    /**
     * One line item of a purchase (subscriptionsv2 lineItems[]): a product, until when it is paid, whether it renews,
     * the product a deferred change (a downgrade from the renewal) replaces it with, its latest order and list price.
     */
    public record LineItem(String productId, Instant expiresAt, boolean autoRenewing, String deferredProductId,
                           String orderId, Long pricePaise) {
    }

    /**
     * A Google Play subscription as Google has it. productId, expiresAt, autoRenewing, orderId and pricePaise sum up
     * every line item: the product paid for longest, the latest end, whether any renews. {@code items}: all of them
     * (a deferred plan change can show two); {@code linkedPurchaseToken}: the purchase this one replaced (an upgrade
     * gets a new token), or null; {@code replaced}: Google says it was cancelled for a replacement
     * (canceledStateContext.replacementCancellation).
     */
    public record PlaySubscription(String state, String productId, Instant expiresAt, boolean autoRenewing,
                                   String accountId, boolean acknowledged, boolean test, boolean freeTrial,
                                   String orderId, Long pricePaise, java.util.List<LineItem> items,
                                   String linkedPurchaseToken, boolean replaced) {

        public PlaySubscription {
            items = items == null ? java.util.List.of() : java.util.List.copyOf(items);
        }

        /** Without the order and price (tests, and answers read before they were kept). */
        public PlaySubscription(String state, String productId, Instant expiresAt, boolean autoRenewing,
                                String accountId, boolean acknowledged, boolean test, boolean freeTrial) {
            this(state, productId, expiresAt, autoRenewing, accountId, acknowledged, test, freeTrial, null, null);
        }

        /** One line item (as before the plans). */
        public PlaySubscription(String state, String productId, Instant expiresAt, boolean autoRenewing,
                                String accountId, boolean acknowledged, boolean test, boolean freeTrial,
                                String orderId, Long pricePaise) {
            this(state, productId, expiresAt, autoRenewing, accountId, acknowledged, test, freeTrial, orderId,
                    pricePaise, java.util.List.of(new LineItem(productId, expiresAt, autoRenewing, null, orderId,
                            pricePaise)), null, false);
        }

        /** Whether any line item is one of these products. */
        public boolean hasAny(java.util.Set<String> products) {
            return items.stream().anyMatch(i -> products.contains(i.productId()));
        }

        /** Paid for now (active, or in Google's grace period while it retries the payment). */
        public boolean entitled() {
            return "SUBSCRIPTION_STATE_ACTIVE".equals(state) || "SUBSCRIPTION_STATE_IN_GRACE_PERIOD".equals(state)
                    || "SUBSCRIPTION_STATE_CANCELED".equals(state);   // cancelled: still paid until expiresAt
        }

        /**
         * Google has the money for the time up to expiresAt: active or cancelled (paid to the end), and not a free
         * trial. Not in Google's grace period (the payment failed; Google is retrying it) nor pending.
         */
        public boolean paid() {
            return ("SUBSCRIPTION_STATE_ACTIVE".equals(state) || "SUBSCRIPTION_STATE_CANCELED".equals(state))
                    && !freeTrial && expiresAt != null;
        }

        /** Google took it back: refunded, revoked, or never acknowledged in time (expired before its end). */
        public boolean over() {
            return "SUBSCRIPTION_STATE_EXPIRED".equals(state) || "SUBSCRIPTION_STATE_ON_HOLD".equals(state)
                    || "SUBSCRIPTION_STATE_PAUSED".equals(state);
        }
    }

    /** One Razorpay payment (or the $0 sign-up during a trial) to report to Google. */
    public record ExternalTransaction(String id, long amountPaise, Instant time, String token, String initialId,
                                      String state) {
    }

    /** What Google said to a report: done, or try again later, or never (a refusal that won't change). */
    public enum Reported { DONE, RETRY, REFUSED }

    /** With one product only (the tests): Grow's, also the fallback product. */
    public GooglePlay(String keyFile, String packageName, String productId, URI api, Clock clock)
            throws GeneralSecurityException {
        this(keyFile, packageName, productId, "", productId, "", api, clock);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GooglePlay(@Value("${app.google-play.service-account:}") String keyFile,
                      @Value("${app.google-play.package-name:com.clozest.partner}") String packageName,
                      @Value("${app.google-play.product-id:}") String productId,
                      @Value("${app.google-play.product-id-start:}") String startProduct,
                      @Value("${app.google-play.product-id-grow:}") String growProduct,
                      @Value("${app.google-play.product-id-pro:}") String proProduct,
                      @Value("${app.google-play.endpoint:https://androidpublisher.googleapis.com}") URI api,
                      Clock clock) throws GeneralSecurityException {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        this.account = keyFile.isBlank() ? null : new GoogleServiceAccount(
                GoogleServiceAccount.readKeyFile(keyFile, "GOOGLE_PLAY_SERVICE_ACCOUNT"), SCOPE, clock, http);
        this.packageName = packageName.strip();
        this.productId = productId.strip();
        this.planProducts = java.util.stream.Stream.of(startProduct, growProduct, proProduct)
                .map(String::strip).filter(p -> !p.isEmpty()).toList();
        this.api = api;
    }

    /** In-app payment can be offered: the service account and any of the three plans' products are set. */
    public boolean configured() {
        return account != null && !planProducts.isEmpty();
    }

    /**
     * GOOGLE_PLAY_PRODUCT_ID, the single product of before the plans: never sold any more, only the product a stored
     * purchase's acknowledgement or cancel falls back to when it has none of its own.
     */
    public String productId() {
        return productId;
    }

    /** A purchase token, as Google gives it, that is safe to put in a URL. */
    public static boolean token(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    /** An externalTransactionToken as the app sends it (printable, no spaces, at most 1000 characters). */
    public static boolean externalToken(String value) {
        return value != null && EXTERNAL_TOKEN.matcher(value).matches();
    }

    /** purchases.subscriptionsv2.get. 503 PAYMENTS_UNAVAILABLE when Google doesn't answer; empty for an unknown token. */
    public java.util.Optional<PlaySubscription> subscription(String purchaseToken) {
        requireConfigured();
        if (!token(purchaseToken)) {
            return java.util.Optional.empty();
        }
        HttpResponse<String> answer = call("GET", "/androidpublisher/v3/applications/" + enc(packageName)
                + "/purchases/subscriptionsv2/tokens/" + enc(purchaseToken), null);
        if (answer.statusCode() == 404 || answer.statusCode() == 410 || answer.statusCode() == 400) {
            return java.util.Optional.empty();
        }
        if (answer.statusCode() / 100 != 2) {
            log.warn("Google Play didn't give a subscription: HTTP {}", answer.statusCode());
            throw unavailable();
        }
        try {
            return java.util.Optional.of(read(JSON.readTree(answer.body())));
        } catch (JacksonException | java.time.format.DateTimeParseException e) {
            log.warn("Google Play's subscription wasn't readable");
            throw unavailable();
        }
    }

    /**
     * A subscriptionsv2 answer, every line item read (a deferred plan change, a downgrade from the renewal, can show
     * the old product and the new one: the first item alone isn't the whole purchase). The summary fields are the
     * line item paid for longest (the first of equals), the latest end, and whether any item renews; a free trial if
     * any item is in one.
     */
    static PlaySubscription read(JsonNode s) {
        java.util.List<LineItem> items = new java.util.ArrayList<>();
        LineItem longest = null;
        boolean renews = false;
        boolean trial = false;
        for (JsonNode item : s.path("lineItems")) {
            String expiry = item.path("expiryTime").asString("");
            String deferred = item.path("deferredItemReplacement").path("productId").asString("");
            LineItem li = new LineItem(item.path("productId").asString(""),
                    expiry.isEmpty() ? null : Instant.parse(expiry),
                    item.path("autoRenewingPlan").path("autoRenewEnabled").asBoolean(false),
                    deferred.isEmpty() ? null : deferred, orderId(s, item),
                    pricePaise(item.path("autoRenewingPlan").path("recurringPrice")));
            items.add(li);
            renews |= li.autoRenewing();
            trial |= item.path("offerPhase").has("freeTrial");
            if (longest == null || li.expiresAt() != null
                    && (longest.expiresAt() == null || li.expiresAt().isAfter(longest.expiresAt()))) {
                longest = li;
            }
        }
        String linked = s.path("linkedPurchaseToken").asString("");
        return new PlaySubscription(
                s.path("subscriptionState").asString(""),
                longest == null ? "" : longest.productId(),
                longest == null ? null : longest.expiresAt(),
                renews,
                s.path("externalAccountIdentifiers").path("obfuscatedExternalAccountId").asString(""),
                "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED".equals(s.path("acknowledgementState").asString("")),
                s.has("testPurchase"),
                trial,
                longest == null ? null : longest.orderId(),
                longest == null ? null : longest.pricePaise(),
                items,
                token(linked) ? linked : null,
                // Cancelled because another purchase replaced it (a plan change): its successor carries the time
                s.path("canceledStateContext").has("replacementCancellation"));
    }

    /**
     * What Google charged for an order (orders.get: its total, after discounts and with tax), in paise: an upgrade
     * charged at once (CHARGE_PRORATED_PRICE) is Google's own pro-rated amount, never a list price nor our formula.
     * Empty when Google doesn't say (not answering, another currency); the caller then keeps the list price and logs
     * it.
     */
    public java.util.Optional<Long> orderTotalPaise(String orderId) {
        if (!configured() || orderId == null || !orderId.matches("[A-Za-z0-9.\\-]{1,90}")) {
            return java.util.Optional.empty();
        }
        try {
            HttpResponse<String> answer = call("GET", "/androidpublisher/v3/applications/" + enc(packageName)
                    + "/orders/" + enc(orderId), null);
            if (answer.statusCode() / 100 != 2) {
                log.warn("Google Play didn't give an order: HTTP {}", answer.statusCode());
                return java.util.Optional.empty();
            }
            return java.util.Optional.ofNullable(pricePaise(JSON.readTree(answer.body()).path("total")));
        } catch (ApiException | JacksonException e) {
            log.warn("Google Play's order wasn't readable now");
            return java.util.Optional.empty();
        }
    }

    /**
     * The order of the period paid now (each renewal is a new order: GPA.1234-…..0, ..1, …), for the payments ledger;
     * null when Google gives none.
     */
    static String orderId(JsonNode subscription, JsonNode item) {
        // Tanvi's P11: the line item's latestSuccessfulOrderId only; SubscriptionPurchaseV2.latestOrderId is deprecated
        // ("Use lineItems.latest_successful_order_id instead")
        String id = item.path("latestSuccessfulOrderId").asString("");
        return id.matches("[A-Za-z0-9.\\-]{1,90}") ? id : null;
    }

    /** The plan's price in paise (Google's Money: units and nanos, rupees); null if not in rupees or not given. */
    static Long pricePaise(JsonNode money) {
        if (!"INR".equals(money.path("currencyCode").asString("")) || !money.has("units")) {
            return null;
        }
        try {
            long units = Long.parseLong(money.path("units").asString("0"));
            long nanos = money.path("nanos").asLong(0);
            return units * 100 + nanos / 10_000_000;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** purchases.subscriptions.acknowledge (needed within 3 days of a new purchase). */
    public void acknowledge(String purchaseToken) {
        acknowledge(purchaseToken, null);
    }

    /** As above, for a purchase of {@code product} (null: GOOGLE_PLAY_PRODUCT_ID). */
    public void acknowledge(String purchaseToken, String product) {
        requireConfigured();
        HttpResponse<String> answer = call("POST", "/androidpublisher/v3/applications/" + enc(packageName)
                + "/purchases/subscriptions/" + enc(product == null || product.isBlank() ? productId : product)
                + "/tokens/" + enc(purchaseToken) + ":acknowledge", "{}");
        // A 400 saying it is acknowledged already is fine too; any other 400 is a failure (tried again: Google refunds
        // a purchase not acknowledged within 3 days)
        boolean already = answer.statusCode() == 400
                && errorMessage(answer.body()).toLowerCase(java.util.Locale.ROOT).contains("acknowledged");
        if (answer.statusCode() / 100 != 2 && !already) {
            log.warn("Google Play didn't acknowledge a purchase: HTTP {}", answer.statusCode());
            throw unavailable();
        }
    }

    /**
     * purchases.subscriptionsv2.cancel (Tanvi's P11: the v1 purchases.subscriptions.cancel is deprecated), as a
     * developer-requested stop (DEVELOPER_REQUESTED_STOP_PAYMENTS: the next payment, and any retry of a failed one, is
     * stopped and the owner can't restore it in the Play Store; the paid time stays). True when done or already over: a 2xx, a
     * 410 (Google keeps it no longer), or a 400 after which Google's own record of the purchase says it doesn't renew
     * (cancelled or expired) or Google doesn't know it. Any other answer (another 400, a 5xx, none): false, tried again
     * (B4: a 400 alone isn't "already cancelled").
     */
    public boolean cancel(String purchaseToken) {
        return cancel(purchaseToken, null);
    }

    /** As above, for a purchase of {@code product} (null: GOOGLE_PLAY_PRODUCT_ID). */
    public boolean cancel(String purchaseToken, String product) {
        if (!configured() || !token(purchaseToken)) {
            return false;
        }
        try {
            HttpResponse<String> answer = call("POST", "/androidpublisher/v3/applications/" + enc(packageName)
                    + "/purchases/subscriptionsv2/tokens/" + enc(purchaseToken) + ":cancel",
                    "{\"cancellationContext\":{\"cancellationType\":\"DEVELOPER_REQUESTED_STOP_PAYMENTS\"}}");
            int status = answer.statusCode();
            if (status / 100 == 2 || status == 410) {
                return true;
            }
            if (status == 400) {
                java.util.Optional<PlaySubscription> now = subscription(purchaseToken);
                boolean over = now.isEmpty() || !now.get().autoRenewing()
                        || "SUBSCRIPTION_STATE_CANCELED".equals(now.get().state())
                        || "SUBSCRIPTION_STATE_EXPIRED".equals(now.get().state());
                if (!over) {
                    log.warn("Google refused to stop a Google Play purchase renewing (HTTP 400) and it still renews: "
                            + "tried again");
                }
                return over;
            }
            return false;
        } catch (ApiException e) {
            return false;
        }
    }

    /**
     * externaltransactions.createexternaltransaction for one Razorpay payment from the app. DONE also when Google
     * already has it (409: a retry after an answer that got lost); REFUSED for a 4xx that a retry won't fix (logged
     * with Google's words, never the token); RETRY otherwise.
     */
    public Reported reportExternal(ExternalTransaction t) {
        if (!configured()) {
            return Reported.RETRY;
        }
        Map<String, Object> recurring = new LinkedHashMap<>();
        if (t.initialId() == null) {
            recurring.put("externalTransactionToken", t.token());
        } else {
            recurring.put("initialExternalTransactionId", t.initialId());
        }
        // Tanvi's P1: Google's product field (externalSubscription or otherRecurringProduct) is required on every
        // recurring transaction, the first and each renewal
        recurring.put("externalSubscription", Map.of("subscriptionType", "RECURRING"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("originalPreTaxAmount", price(t.amountPaise()));
        // The prices have no GST in them yet (the full price; see Plan and PlanCatalog)
        body.put("originalTaxAmount", price(0));
        body.put("transactionTime", DateTimeFormatter.ISO_INSTANT.format(t.time()));
        body.put("recurringTransaction", recurring);
        body.put("userTaxAddress", Map.of("regionCode", "IN", "administrativeArea", t.state()));
        try {
            HttpResponse<String> answer = call("POST", "/androidpublisher/v3/applications/" + enc(packageName)
                    + "/externalTransactions?externalTransactionId=" + enc(t.id()), JSON.writeValueAsString(body));
            int status = answer.statusCode();
            if (status / 100 == 2 || status == 409) {
                return Reported.DONE;
            }
            if (status == 401 || status == 429 || status >= 500) {
                return Reported.RETRY;
            }
            log.warn("Google refused external transaction {}: HTTP {} {}", t.id(), status, errorMessage(answer.body()));
            return Reported.REFUSED;
        } catch (ApiException e) {
            return Reported.RETRY;
        }
    }

    /**
     * Tanvi's P2: externaltransactions.refundexternaltransaction for a Razorpay payment from the app that we refunded
     * (applications/{package}/externalTransactions/{transactionId}:refund): fullRefund, or partialRefund with
     * {@code refundId} (unique per refund of that transaction) and its pre-tax amount. DONE also when Google already
     * has it (409, or a 400 saying it is refunded already: a retry after a lost answer); REFUSED for a 4xx a retry won't
     * fix (logged with Google's words); RETRY otherwise.
     */
    public Reported refundExternal(String transactionId, String refundId, long amountPaise, boolean full,
                                   Instant refundTime) {
        if (!configured()) {
            return Reported.RETRY;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("refundTime", DateTimeFormatter.ISO_INSTANT.format(refundTime));
        if (full) {
            body.put("fullRefund", Map.of());
        } else {
            body.put("partialRefund", Map.of("refundId", refundId, "refundPreTaxAmount", price(amountPaise)));
        }
        try {
            HttpResponse<String> answer = call("POST", "/androidpublisher/v3/applications/" + enc(packageName)
                    + "/externalTransactions/" + enc(transactionId) + ":refund", JSON.writeValueAsString(body));
            int status = answer.statusCode();
            String words = status / 100 == 2 ? "" : errorMessage(answer.body()).toLowerCase(java.util.Locale.ROOT);
            if (status / 100 == 2 || status == 409 || status == 400 && words.contains("already")
                    && words.contains("refund")) {
                return Reported.DONE;
            }
            if (status == 401 || status == 429 || status >= 500) {
                return Reported.RETRY;
            }
            log.warn("Google refused the refund report {} of {}: HTTP {} {}", refundId, transactionId, status,
                    errorMessage(answer.body()));
            return Reported.REFUSED;
        } catch (ApiException e) {
            return Reported.RETRY;
        }
    }

    /**
     * Tanvi's P4: orders.refund (with revoke: the purchase ends now) for a Google Play order of a purchase the salon
     * had already dropped. True when Google took it, or the order is refunded already (a 400 saying so); false to try
     * again.
     */
    public boolean refundOrder(String orderId) {
        return refundOrderAnswer(orderId) == Refunded.DONE;
    }

    /** Imran's F6: how Google answered an order's refund: done, refused (try it again later), or not answering. */
    public enum Refunded { DONE, REFUSED, UNAVAILABLE }

    /**
     * As {@link #refundOrder}, telling apart Google not answering (a connection error, a 5xx or 429: the caller's
     * round stops, as recheck's does) from a refusal of this one order.
     */
    public Refunded refundOrderAnswer(String orderId) {
        if (!configured() || orderId == null || !orderId.matches("[A-Za-z0-9.\\-]{1,90}")) {
            return Refunded.REFUSED;
        }
        try {
            HttpResponse<String> answer = call("POST", "/androidpublisher/v3/applications/" + enc(packageName)
                    + "/orders/" + enc(orderId) + ":refund?revoke=true", "");   // Google: an empty body
            int status = answer.statusCode();
            if (status / 100 == 2) {
                return Refunded.DONE;
            }
            String words = errorMessage(answer.body()).toLowerCase(java.util.Locale.ROOT);
            if (status == 400 && words.contains("already") && words.contains("refund")) {
                log.warn("Google says order {} is refunded already: {}", orderId, errorMessage(answer.body()));
                return Refunded.DONE;
            }
            log.warn("Google didn't refund order {} now: HTTP {}", orderId, status);
            return status >= 500 || status == 429 ? Refunded.UNAVAILABLE : Refunded.REFUSED;
        } catch (ApiException e) {
            return Refunded.UNAVAILABLE;
        }
    }

    private static Map<String, String> price(long paise) {
        // Micros of a rupee: 1 paisa = 10,000 micros
        return Map.of("priceMicros", Long.toString(paise * 10_000L), "currency", "INR");
    }

    private HttpResponse<String> call(String method, String path, String json) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(api.resolve(path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + account.accessToken());
            if (json == null) {
                b.GET();
            } else if (json.isEmpty()) {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                b.header("Content-Type", "application/json; charset=UTF-8")
                        .method(method, HttpRequest.BodyPublishers.ofString(json));
            }
            HttpResponse<String> answer = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() == 401) {
                account.forgetToken();
            }
            return answer;
        } catch (GoogleServiceAccount.SignInFailed e) {
            log.warn("Google refused the Play service account's sign-in ({}): check GOOGLE_PLAY_SERVICE_ACCOUNT",
                    e.getMessage());
            throw unavailable();
        } catch (IOException e) {
            log.warn("Google Play didn't answer: {}", e.getClass().getSimpleName());
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private static String errorMessage(String body) {
        try {
            String message = JSON.readTree(body).path("error").path("message").asString("");
            return message.length() > 200 ? message.substring(0, 200) : message;
        } catch (JacksonException e) {
            return "";
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "IN_APP_PAYMENTS_OFF",
                    "Paying in the app isn't available yet.");
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENTS_UNAVAILABLE",
                "Couldn't reach the payment service. Please try again in a minute.").retryAfter(30);
    }
}
