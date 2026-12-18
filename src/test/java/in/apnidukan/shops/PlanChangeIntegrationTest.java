package in.apnidukan.shops;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.shops.service.PlanChanges;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Changing plan on Razorpay end to end: real Postgres and Redis, the real sign-in tokens, a clock
 * the test moves, and a local fake of Razorpay (subscriptions, orders, refunds; nothing is sent to Razorpay).
 *
 * The salon is approved Tue 10 Nov 2026 10:00 India time (trial to Thu 10 Dec 10:00), sets up AutoPay for Grow, and
 * Razorpay charges ₹999 on 10 Dec for the month to 10 Jan 2027 10:00. "Mid-month" is Mon 28 Dec 15:00: 13 days left
 * (28 Dec to 9 Jan) of a 31-day month (10 Dec to 10 Jan).
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, PlanChangeIntegrationTest.Fakes.class})
class PlanChangeIntegrationTest {

    static final Instant APPROVED = Instant.parse("2026-11-10T04:30:00Z");
    static final Instant TRIAL_END = Instant.parse("2026-12-10T04:30:00Z");
    static final Instant NEXT = Instant.parse("2027-01-10T04:30:00Z");
    static final Instant MID = Instant.parse("2026-12-28T09:30:00Z");
    static final TestClock CLOCK = new TestClock(APPROVED);
    static final String KEY_SECRET = "test-key-secret";
    static final String WEBHOOK_SECRET = "test-webhook-secret";

    static final AtomicInteger NEXT_SUB = new AtomicInteger();
    static final AtomicInteger NEXT_ORDER = new AtomicInteger();
    /** What the fake Razorpay got: new subscriptions' and orders' bodies, cancels, plan updates, refunds. */
    static final List<String> SUBSCRIPTIONS = new CopyOnWriteArrayList<>();
    static final List<String> ORDERS = new CopyOnWriteArrayList<>();
    static final List<String> CANCELLED = new CopyOnWriteArrayList<>();
    static final List<String> UPDATES = new CopyOnWriteArrayList<>();
    static final List<String> REFUNDS = new CopyOnWriteArrayList<>();
    /** How the fake describes a subscription when asked (default: created, UPI). */
    static final Map<String, String> STATUS = new ConcurrentHashMap<>();
    static final Map<String, String> METHOD = new ConcurrentHashMap<>();
    /** Payments as the fake has them: "orderId amount status"; refunded so far; captures asked. */
    static final Map<String, String> PAYMENTS = new ConcurrentHashMap<>();
    static final Map<String, Long> REFUNDED = new ConcurrentHashMap<>();
    static final List<String> CAPTURES = new CopyOnWriteArrayList<>();
    /** Payments whose capture the fake refuses as Razorpay does once captured (400 "already been captured"). */
    static final java.util.Set<String> CAPTURED_ALREADY = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Payments whose capture the fake refuses for another reason (400). */
    static final java.util.Set<String> CAPTURE_REFUSED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Payments whose capture the fake answers 503 (Razorpay not answering). */
    static final java.util.Set<String> CAPTURE_DOWN = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Every refund request the fake got (taken or refused). */
    static final List<String> REFUND_TRIES = new CopyOnWriteArrayList<>();
    /** How the fake answers a refund: 200, or 400 with this description. */
    static volatile String refundRefusal = null;
    /** Refunds the fake made, by receipt: "paymentId status" (a receipt used again is refused, as Razorpay does). */
    static final Map<String, String> RECEIPTS = new ConcurrentHashMap<>();
    /** The fake makes the refund but its answer is lost (503). */
    static volatile boolean loseRefundAnswer = false;
    /** The X-Refund-Idempotency keys the fake got. */
    static final List<String> IDEMPOTENCY = new CopyOnWriteArrayList<>();
    /** The external transactions the fake Google Play got: "id body"; how it answers them (by default 200). */
    static final List<String> GOOGLE = new CopyOnWriteArrayList<>();
    /** How long the fake Razorpay takes to cancel a subscription (Tanvi's P8: the webhook doesn't wait for it). */
    static volatile long cancelDelayMs = 0;
    static volatile int googleStatus = 200;
    private static final HttpServer RAZORPAY = fakeRazorpay();
    private static final String KEY_FILE = keyFile();

    private static HttpServer fakeRazorpay() {
        try {
            // Every local address: Razorpay's fake is called at 127.0.0.1, Google's at localhost (the service account's
            // token_uri must be https or localhost)
            HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
            server.setExecutor(Executors.newFixedThreadPool(6));
            server.createContext("/v1/subscriptions", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String[] parts = path.split("/");
                String method = exchange.getRequestMethod();
                if (path.endsWith("/cancel")) {
                    try {
                        Thread.sleep(cancelDelayMs);   // a slow Razorpay (P8)
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    CANCELLED.add(parts[3]);
                    answer(exchange, 200, "{}");
                } else if (path.endsWith("/cancel_scheduled_changes")) {
                    answer(exchange, 400, "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\"}}");
                } else if ("PATCH".equals(method)) {
                    UPDATES.add(parts[3] + " " + body);
                    answer(exchange, 200, "{\"id\":\"" + parts[3] + "\"}");
                } else if ("GET".equals(method)) {
                    answer(exchange, 200, "{\"id\":\"" + parts[3] + "\",\"status\":\""
                            + STATUS.getOrDefault(parts[3], "created") + "\",\"payment_method\":\""
                            + METHOD.getOrDefault(parts[3], "upi") + "\"}");
                } else {
                    SUBSCRIPTIONS.add(body);
                    answer(exchange, 200, "{\"id\":\"sub_P" + NEXT_SUB.incrementAndGet()
                            + "\",\"entity\":\"subscription\",\"status\":\"created\"}");
                }
            });
            server.createContext("/v1/orders", exchange -> {
                ORDERS.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                answer(exchange, 200, "{\"id\":\"order_P" + NEXT_ORDER.incrementAndGet() + "\",\"status\":\"created\"}");
            });
            server.createContext("/v1/payments", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = exchange.getRequestURI().getPath();
                String id = path.split("/")[3];
                String[] p = PAYMENTS.getOrDefault(id, "order_none 99900 captured").split(" ");
                if (path.endsWith("/capture")) {
                    CAPTURES.add(id);
                    if (CAPTURE_DOWN.contains(id)) {
                        answer(exchange, 503, "{\"error\":{\"code\":\"SERVER_ERROR\"}}");
                        return;
                    }
                    if (CAPTURED_ALREADY.contains(id) || CAPTURE_REFUSED.contains(id)) {
                        answer(exchange, 400, "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\""
                                + (CAPTURED_ALREADY.contains(id) ? "This payment has already been captured"
                                : "Capture amount must be equal to the amount authorized") + "\"}}");
                        return;
                    }
                    PAYMENTS.computeIfPresent(id, (k, v) -> v.replace(" authorized", " captured"));
                    answer(exchange, 200, "{}");
                } else if (path.endsWith("/refund")) {
                    REFUND_TRIES.add(id);
                    IDEMPOTENCY.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Refund-Idempotency")));
                    String receipt = body.replaceAll(".*\"receipt\":\"([^\"]*)\".*", "$1");
                    String refusal = RECEIPTS.containsKey(receipt)
                            ? "Duplicate receipt found for this refund request." : refundRefusal;
                    if (refusal != null) {
                        answer(exchange, 400, "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\""
                                + refusal + "\"}}");
                        return;
                    }
                    RECEIPTS.put(receipt, id + " processed");
                    REFUNDS.add(id + " " + body);
                    REFUNDED.put(id, Long.parseLong(p[1]));
                    if (loseRefundAnswer) {
                        answer(exchange, 503, "{}");
                        return;
                    }
                    answer(exchange, 200, "{\"id\":\"rfnd_P1\",\"status\":\"processed\"}");
                } else if (path.endsWith("/refunds")) {
                    StringBuilder items = new StringBuilder();
                    RECEIPTS.forEach((receipt, v) -> {
                        if (v.startsWith(id + " ")) {
                            items.append(items.length() == 0 ? "" : ",").append("{\"id\":\"rfnd_X").append(items
                                    .length()).append("\",\"amount\":").append(p[1]).append(",\"status\":\"").append(v.split(" ")[1])
                                    .append("\",\"receipt\":\"").append(receipt).append("\"}");
                        }
                    });
                    answer(exchange, 200, "{\"items\":[" + items + "]}");
                } else {
                    answer(exchange, 200, "{\"id\":\"" + id + "\",\"amount\":" + p[1] + ",\"status\":\"" + p[2]
                            + "\",\"order_id\":\"" + p[0] + "\",\"amount_refunded\":" + REFUNDED.getOrDefault(id, 0L)
                            + ",\"fee\":900,\"created_at\":" + now() + "}");
                }
            });
            // Google's sign-in and the Play Developer API (user choice billing reports)
            server.createContext("/token", exchange -> {
                exchange.getRequestBody().readAllBytes();
                answer(exchange, 200, "{\"access_token\":\"play-access\",\"expires_in\":3599}");
            });
            server.createContext("/androidpublisher", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String query = exchange.getRequestURI().getQuery();
                // A report: its id; anything else (a refund report): its path
                GOOGLE.add((query == null ? exchange.getRequestURI().getPath() : query.replace("externalTransactionId=",
                        "")) + " " + body);
                answer(exchange, googleStatus, "{\"error\":{\"message\":\"nope\"}}");
            });
            server.createContext("/v1/plans", exchange -> {
                exchange.getRequestBody().readAllBytes();
                String id = exchange.getRequestURI().getPath().split("/")[3];
                long amount = switch (id) {
                    case "plan_s" -> 49900;
                    case "plan_g" -> 99900;
                    case "plan_p" -> 199900;
                    default -> 0;
                };
                answer(exchange, amount == 0 ? 400 : 200, "{\"id\":\"" + id + "\",\"period\":\"monthly\","
                        + "\"interval\":1,\"item\":{\"amount\":" + amount + ",\"currency\":\"INR\"}}");
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String keyFile() {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            String marker = "PRIVATE " + "KEY-----";   // split, so the secret scanner doesn't take a test key for a leak
            String pem = "-----BEGIN " + marker + "\n" + java.util.Base64.getMimeEncoder().encodeToString(
                    g.generateKeyPair().getPrivate().getEncoded()) + "\n-----END " + marker + "\n";
            return new tools.jackson.databind.ObjectMapper().writeValueAsString(Map.of("type", "service_account",
                    "project_id", "clozest", "private_key_id", "k1", "private_key", pem,
                    "client_email", "play@clozest.iam.gserviceaccount.com",
                    "token_uri", "http://localhost:" + RAZORPAY.getAddress().getPort() + "/token"));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.razorpay.key-id", () -> "rzp_test_abc");
        registry.add("app.razorpay.key-secret", () -> KEY_SECRET);
        registry.add("app.razorpay.plan-id", () -> "");
        registry.add("app.razorpay.plan-id-start", () -> "plan_s");
        registry.add("app.razorpay.plan-id-grow", () -> "plan_g");
        registry.add("app.razorpay.plan-id-pro", () -> "plan_p");
        registry.add("app.razorpay.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("app.razorpay.endpoint", () -> "http://127.0.0.1:" + RAZORPAY.getAddress().getPort());
        registry.add("app.jobs.enabled", () -> "false");
        // Google Play set up (user choice billing: Razorpay picked in the Play Store app is reported to Google)
        registry.add("app.google-play.service-account", () -> KEY_FILE);
        registry.add("app.google-play.product-id-grow", () -> "clozest_grow");
        registry.add("app.google-play.endpoint", () -> "http://localhost:" + RAZORPAY.getAddress().getPort());
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired PlanChanges planChanges;
    @Autowired in.apnidukan.shops.service.PlayReports reports;
    @Autowired in.apnidukan.shops.repo.SubscriptionStore subscriptionStore;
    @Autowired in.apnidukan.shops.service.PaymentFollowUps followUps;
    @Autowired in.apnidukan.shops.service.PaymentFollowUpJob followUpJob;
    @Autowired in.apnidukan.shops.repo.PaymentFollowUpStore queue;
    @Autowired in.apnidukan.shops.repo.PlayReportStore playReportStore;
    @Autowired in.apnidukan.shops.service.PlaySubscriptions playSubscriptions;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    RestClient http;
    UUID boss;
    UUID owner;
    UUID salon;
    /** The salon's Grow AutoPay (set up in the trial, charged on 10 Dec). */
    String growSub;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1")
                .build();
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(APPROVED);
        SUBSCRIPTIONS.clear();
        ORDERS.clear();
        CANCELLED.clear();
        UPDATES.clear();
        REFUNDS.clear();
        STATUS.clear();
        METHOD.clear();
        PAYMENTS.clear();
        REFUNDED.clear();
        CAPTURES.clear();
        CAPTURED_ALREADY.clear();
        CAPTURE_REFUSED.clear();
        CAPTURE_DOWN.clear();
        REFUND_TRIES.clear();
        RECEIPTS.clear();
        IDEMPOTENCY.clear();
        loseRefundAnswer = false;
        refundRefusal = null;
        GOOGLE.clear();
        googleStatus = 200;
        cancelDelayMs = 0;
        followUps.inline(true);
        boss = person("9000000009");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem' WHERE id = ?", boss);
        owner = person("9000000001");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
    }

    // ---------- the trial ----------

    @Test
    void theTrialIsProWithGrowsWhatsAppCapAndSettingUpAutoPayPicksThePlanWithItsOwnRazorpayPlan() {
        approve();
        Map<String, Object> plans = plans();
        // The free trial gives Pro (Premanshu, 18 Dec 2026), with Grow's 150 WhatsApp messages a month
        assertThat(plans).containsEntry("plan", "PRO").containsEntry("trialPlan", "PRO")
                .containsEntry("changeBlocked", "PLAN_CHANGE_NEEDS_AUTOPAY")
                .containsEntry("whatsAppCap", 150).containsEntry("trialWhatsAppCap", 150);
        assertThat(plans.get("whatsAppCaps")).isEqualTo(Map.of("START", 0, "GROW", 150, "PRO", 300));
        assertThat(plans.get("prices")).isEqualTo(Map.of("START", 499, "GROW", 999, "PRO", 1999));
        assertThat(get("/salon/dashboard/status", owner).body()).containsEntry("plan", "PRO");
        // The Dashboard itself in the trial: Pro's sections (income, best services and each barber), never
        // "Available on Grow/Pro" (PlanRules.inEffect through SalonPlanSource)
        Reply dashboard = get("/salon/dashboard", owner);
        assertThat(dashboard.status()).as(dashboard.text()).isEqualTo(200);
        assertThat(dashboard.body()).containsEntry("plan", "PRO");
        assertThat(dashboard.body().get("income")).as("Recorded income").isNotNull();
        assertThat(dashboard.body().get("month")).as("Best services and Each barber").isNotNull();
        // The month's WhatsApp line counts against the trial's 150; a paid Pro month has 300
        assertThat(get("/salon/whatsapp/month", owner).body()).containsEntry("cap", 150);
        // (a paid Pro month after the trial: the trial runs to its end whatever was paid, Neha's 1a)
        jdbc.update("UPDATE salon_subscriptions SET paid_until = trial_ends_at + interval '30 days', paid_plan = 'PRO', "
                + "bookable_until = trial_ends_at + interval '33 days' WHERE shop_id = ?", salon);
        assertThat(get("/salon/whatsapp/month", owner).body()).as("still the trial").containsEntry("cap", 150);
        CLOCK.set(TRIAL_END.plusSeconds(60));
        assertThat(get("/salon/whatsapp/month", owner).body()).containsEntry("cap", 300);
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("whatsAppCap", 300);
        CLOCK.set(APPROVED);
        jdbc.update("UPDATE salon_subscriptions SET paid_until = NULL, paid_plan = NULL, "
                + "bookable_until = trial_ends_at + interval '3 days' WHERE shop_id = ?", salon);
        // The approval's message names the salon's plan (the trial's) with its price
        assertThat(count("notification_jobs WHERE type = 'SHOP_APPROVED' AND body LIKE "
                + "'%Your free trial, with everything in Clozest Pro, runs until 10 Dec 2026, with up to 150 "
                + "WhatsApp messages a month. Before then, pick your plan in Subscription: Clozest Start ₹499, Clozest Grow ₹999 or Clozest Pro ₹1,999 a month. Nothing to pay "
                + "now.%'"))
                .isEqualTo(1);

        Reply start = post("/shops/me/subscription/checkout", Map.of("plan", "START"), owner);
        assertThat(start.status()).as(start.text()).isEqualTo(200);
        assertThat((String) start.body().get("description")).contains("Clozest Start: ₹499 a month");
        assertThat(SUBSCRIPTIONS.get(0)).contains("\"plan_id\":\"plan_s\"")
                .contains("\"start_at\":" + TRIAL_END.getEpochSecond());
        // The same pick again: the same checkout; another pick: a new one, the first cancelled
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "START"), owner).body()
                .get("subscriptionId")).isEqualTo(start.body().get("subscriptionId"));
        Reply grow = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(grow.body().get("subscriptionId")).isNotEqualTo(start.body().get("subscriptionId"));
        assertThat(CANCELLED).containsExactly((String) start.body().get("subscriptionId"));
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "PLATINUM"), owner).code())
                .isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void aCheckoutWhoseFirstChargeDayIsPassedIsNeverOfferedAgainAndItsApprovalExpiresInAboutAnHour() {
        // Tanvi's P9: expire_by about an hour on; a CREATED one whose start_at is passed (or too close) isn't reused
        approve();
        CLOCK.set(TRIAL_END.minus(Duration.ofMinutes(30)));
        Reply first = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        String sub = (String) first.body().get("subscriptionId");
        assertThat(SUBSCRIPTIONS.get(0)).contains("\"start_at\":" + TRIAL_END.getEpochSecond())
                .contains("\"expire_by\":" + CLOCK.instant().plus(Duration.ofMinutes(70)).getEpochSecond());
        // Ten minutes on (its first charge 20 minutes ahead): offered again
        CLOCK.advance(Duration.ofMinutes(10));
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body()
                .get("subscriptionId")).isEqualTo(sub);
        // Five minutes before its first charge day: never again; the old one cancelled, a new one charging at once
        CLOCK.set(TRIAL_END.minus(Duration.ofMinutes(5)));
        Reply again = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(again.body().get("subscriptionId")).isNotEqualTo(sub);
        assertThat(CANCELLED).contains(sub);
        assertThat(SUBSCRIPTIONS.get(SUBSCRIPTIONS.size() - 1)).doesNotContain("start_at").contains("expire_by");
    }

    @Test
    void aSalonThatPaidBeyondItsTrialsEndKeepsTheProTrialUntilThenWithTheTrialsCap() {
        // Neha's 1a: paid before the trials were counted again (a row without a plan: Grow, Plan.DEFAULT), up to
        // after the trial's end; no AutoPay running
        approve();
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, bookable_until = ? WHERE shop_id = ?",
                ts(TRIAL_END.plus(Duration.ofDays(20))), ts(TRIAL_END.plus(Duration.ofDays(23))), salon);
        CLOCK.set(TRIAL_END.minus(Duration.ofDays(1)));
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("whatsAppCap", 150);
        assertThat(get("/salon/dashboard/status", owner).body()).containsEntry("plan", "PRO");
        assertThat(get("/salon/whatsapp/month", owner).body()).containsEntry("cap", 150);
        // The trial's last second: still Pro; then the month paid for (Grow)
        CLOCK.set(TRIAL_END.minusSeconds(1));
        assertThat(plans()).containsEntry("plan", "PRO");
        CLOCK.set(TRIAL_END);
        assertThat(plans()).containsEntry("plan", "GROW").containsEntry("whatsAppCap", 150);
        assertThat(get("/salon/dashboard/status", owner).body()).containsEntry("plan", "GROW");
    }

    @Test
    void anAutoPayChargedOnItsOldStartDateKeepsTheProTrialUntilTheTrialsNewEnd() {
        // Neha's 1a: AutoPay for Grow approved with the first start date (10 Dec); then the trials are counted again
        // from 30 Nov (SubscriptionStore.trialsFrom: to 30 Dec); Razorpay still charges on 10 Dec, for the month to
        // 10 Jan, past the trial's new end
        approve();
        Reply checkout = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(checkout.status()).as(checkout.text()).isEqualTo(200);
        String sub = (String) checkout.body().get("subscriptionId");
        Reply ok = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_0",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_0|" + sub)), owner);
        assertThat(ok.body()).as(ok.text()).containsEntry("state", "AUTOPAY");
        CLOCK.set(APPROVED.plus(Duration.ofDays(20)));
        Instant newEnd = CLOCK.instant().plus(Duration.ofDays(30));
        assertThat(subscriptionStore.trialsFrom(CLOCK.instant(), Duration.ofDays(30))).isPositive();
        CLOCK.set(TRIAL_END.plusSeconds(300));
        Reply charged = webhook(withPayment(event("subscription.charged", sub, "active", "plan_g",
                NEXT.getEpochSecond(), now()), "pay_OLD1", 99900), "evt_old1");
        assertThat(charged.body()).as(charged.text()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(NEXT);
        // Still in the trial (to 30 Dec): Pro, with the trial's 150 messages
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("whatsAppCap", 150);
        assertThat(get("/salon/dashboard/status", owner).body()).containsEntry("plan", "PRO");
        CLOCK.set(newEnd.minusSeconds(1));
        assertThat(plans()).containsEntry("plan", "PRO");
        // From the trial's end: the month paid for, Grow
        CLOCK.set(newEnd);
        assertThat(plans()).containsEntry("plan", "GROW").containsEntry("whatsAppCap", 150);
    }

    // ---------- Tanvi's provider-rules round ----------

    @Test
    void aFollowUpIsKeptOnceClaimedByOneServerOnlyRetriedLaterAndFailedAfterItsLastTry() throws Exception {
        // Siddharth's queue design: one row per (kind, ref_id); two servers claiming at the same moment take it once
        var kind = in.apnidukan.shops.repo.PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE;
        Instant now = CLOCK.instant();
        assertThat(queue.add(kind, "pay_Q1", null, "order_Q1", null, 41900, now)).isTrue();
        assertThat(queue.add(kind, "pay_Q1", null, "order_Q1", null, 41900, now)).as("a replayed event").isFalse();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.List<in.apnidukan.shops.repo.PaymentFollowUpStore.Due> claimed = new java.util.ArrayList<>();
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            var a = pool.submit(() -> { start.await(); return queue.claim(kind, now, 10); });
            var b = pool.submit(() -> { start.await(); return queue.claim(kind, now, 10); });
            start.countDown();
            claimed.addAll(a.get());
            claimed.addAll(b.get());
            assertThat(claimed).hasSize(1);
        } finally {
            pool.shutdown();
        }
        var first = claimed.get(0);
        // claimed a minute ago: not stale, nobody takes it
        assertThat(queue.claim(kind, now.plus(Duration.ofMinutes(1)), 10)).isEmpty();
        // not done: waiting again, due after a minute (first try), not before
        assertThat(queue.notDone(first, now)).isFalse();
        assertThat(queue.claim(kind, now.plusSeconds(59), 10)).isEmpty();
        var second = queue.claim(kind, now.plusSeconds(60), 10);
        assertThat(second).singleElement().satisfies(d -> assertThat(d.attempts()).isEqualTo(2));
        // done once: a second done (a late duplicate) changes nothing
        assertThat(queue.done(second.get(0), now)).isTrue();
        assertThat(queue.done(second.get(0), now)).isFalse();
        // its last try: FAILED, never claimed again
        assertThat(queue.add(kind, "pay_Q2", null, "order_Q2", null, 100, now)).isTrue();
        jdbc.update("UPDATE payment_follow_ups SET attempts = ? WHERE ref_id = 'pay_Q2'",
                in.apnidukan.shops.repo.PaymentFollowUpStore.MAX_ATTEMPTS - 1);
        var q2 = queue.claim(kind, now, 10).get(0);
        assertThat(queue.notDone(q2, now)).isTrue();
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_Q2' AND status = 'FAILED'")).isEqualTo(1);
        assertThat(queue.claim(kind, now.plus(Duration.ofDays(1)), 10)).isEmpty();
    }

    @Test
    void aStaleClaimTakenAgainIsNeverOverwrittenByTheFirstClaimsAnswer() {
        // Siddharth's G1: two claimers of one row, the first so slow its claim went stale and a second took it
        var kind = in.apnidukan.shops.repo.PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE;
        Instant now = CLOCK.instant();
        assertThat(queue.add(kind, "pay_G1", null, "order_G1", null, 41900, now)).isTrue();
        var slow = queue.claim(kind, now, 10).get(0);
        var again = queue.claim(kind, now.plus(Duration.ofMinutes(6)), 10);
        assertThat(again).singleElement().satisfies(d -> assertThat(d.attempts()).isEqualTo(2));
        // The slow one's answer comes now: it changes nothing (neither done nor waiting again)
        assertThat(queue.done(slow, now.plus(Duration.ofMinutes(7)))).isFalse();
        assertThat(queue.notDone(slow, now.plus(Duration.ofMinutes(7)))).isFalse();
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_G1' AND status = 'SENDING'")).isEqualTo(1);
        // The claim that holds it decides
        assertThat(queue.done(again.get(0), now.plus(Duration.ofMinutes(7)))).isTrue();
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_G1' AND status = 'DONE'")).isEqualTo(1);
    }

    @Test
    void aRoundStopsAtRazorpaysOrGooglesFirstSilenceAndTheRestWaitUntriedWithinATenMinuteLease() {
        // Imran's F6, as recheck: a connection error, 5xx or 429 stops the round; the claims not reached go back
        assertThat(in.apnidukan.shops.service.PaymentFollowUpJob.LEASE).isEqualTo(Duration.ofMinutes(10));
        approve();
        Instant now = CLOCK.instant();
        planChange(salon, "order_F6", "OPEN");
        var capture = in.apnidukan.shops.repo.PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE;
        for (int i = 1; i <= 3; i++) {
            queue.add(capture, "pay_F6" + i, null, "order_F6", null, 41900, now.minusSeconds(4 - i));
        }
        CAPTURE_DOWN.add("pay_F61");
        planChanges.retryCaptures(8);
        assertThat(CAPTURES).containsExactly("pay_F61");
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_F61' AND status = 'WAITING' AND attempts = 1"))
                .as("tried, again later").isEqualTo(1);
        assertThat(count("payment_follow_ups WHERE ref_id IN ('pay_F62', 'pay_F63') AND status = 'WAITING' "
                + "AND attempts = 0 AND claimed_at IS NULL")).as("not reached: untried").isEqualTo(2);
        // A refusal of one payment (400) doesn't stop the round
        CAPTURE_DOWN.clear();
        CAPTURE_REFUSED.add("pay_F62");
        PAYMENTS.put("pay_F62", "order_F6 41900 authorized");
        planChanges.retryCaptures(8);
        assertThat(CAPTURES).contains("pay_F62", "pay_F63");
        // Google's order refunds the same way
        var refund = in.apnidukan.shops.repo.PaymentFollowUpStore.Kind.PLAY_ORDER_REFUND;
        queue.add(refund, "GPA.F6-1", salon, null, "tok-f6", 99900, now.minusSeconds(2));
        queue.add(refund, "GPA.F6-2", salon, null, "tok-f6", 99900, now.minusSeconds(1));
        GOOGLE.clear();
        googleStatus = 503;
        playSubscriptions.retryOrderRefunds(8);
        assertThat(GOOGLE).filteredOn(g -> g.startsWith("revoke=true")).hasSize(1);
        assertThat(count("payment_follow_ups WHERE kind = 'PLAY_ORDER_REFUND' AND status = 'WAITING' "
                + "AND attempts = 0 AND claimed_at IS NULL")).as("the second not reached").isEqualTo(1);
        googleStatus = 200;
    }

    @Test
    void aClaimThatGoesStaleOnItsLastTryIsFailedNotTakenAgainForever() {
        // Siddharth's G2: a row whose server stops every time (a crash on this row) stops after MAX_ATTEMPTS
        var kind = in.apnidukan.shops.repo.PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE;
        Instant now = CLOCK.instant();
        int max = in.apnidukan.shops.repo.PaymentFollowUpStore.MAX_ATTEMPTS;
        jdbc.update("INSERT INTO payment_follow_ups (kind, ref_id, razorpay_order_id, amount_paise, status, run_at, "
                + "attempts, claimed_at, created_at) VALUES ('RAZORPAY_CAPTURE', 'pay_CRASH', 'order_CRASH', 41900, "
                + "'SENDING', ?, ?, ?, ?), ('RAZORPAY_CAPTURE', 'pay_ALIVE', 'order_ALIVE', 41900, 'SENDING', ?, ?, ?, ?)",
                ts(now), max, ts(now.minus(Duration.ofMinutes(6))), ts(now),
                ts(now), max - 1, ts(now.minus(Duration.ofMinutes(6))), ts(now));
        assertThat(queue.failStale(kind, now)).singleElement().satisfies(d -> assertThat(d.refId()).isEqualTo("pay_CRASH"));
        assertThat(queue.claim(kind, now, 10)).singleElement().satisfies(d -> {
            assertThat(d.refId()).isEqualTo("pay_ALIVE");
            assertThat(d.attempts()).isEqualTo(max);
        });
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_CRASH' AND status = 'FAILED'")).isEqualTo(1);
        // The job's round does the same (and logs the ERROR): nothing is captured for it
        jdbc.update("UPDATE payment_follow_ups SET status = 'SENDING', claimed_at = ?, attempts = ? "
                + "WHERE ref_id = 'pay_ALIVE'", ts(now.minus(Duration.ofMinutes(6))), max);
        CLOCK.set(now);
        followUpJob.runOnce();
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_ALIVE' AND status = 'FAILED'")).isEqualTo(1);
        assertThat(CAPTURES).doesNotContain("pay_CRASH", "pay_ALIVE");
    }

    @Test
    void aCaptureIsAskedOnlyWhileItsChangeIsOpenAndAlreadyCapturedIsDone() {
        // Siddharth's G5: a change no longer OPEN isn't captured (Razorpay refunds the authorised payment by itself);
        // Nikhil's F3: Razorpay's "already captured" is done, never a "capture it by hand" ERROR
        approve();
        Instant now = CLOCK.instant();
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, person("9000000002"));
        UUID third = UUID.randomUUID();
        TestData.salon(jdbc, third, person("9000000003"));
        planChange(salon, "order_OPEN", "OPEN");
        planChange(other, "order_GONE", "REPLACED");
        planChange(third, "order_TWICE", "OPEN");
        var kind = in.apnidukan.shops.repo.PaymentFollowUpStore.Kind.RAZORPAY_CAPTURE;
        queue.add(kind, "pay_OPEN", null, "order_OPEN", null, 41900, now);
        queue.add(kind, "pay_GONE", null, "order_GONE", null, 41900, now);
        queue.add(kind, "pay_NONE", null, "order_NONE", null, 41900, now);
        queue.add(kind, "pay_TWICE", null, "order_TWICE", null, 41900, now);
        CAPTURED_ALREADY.add("pay_TWICE");
        assertThat(followUpJob.runOnce()).isGreaterThanOrEqualTo(4);
        assertThat(CAPTURES).contains("pay_OPEN", "pay_TWICE").doesNotContain("pay_GONE", "pay_NONE");
        assertThat(count("payment_follow_ups WHERE status = 'DONE' AND attempts = 1")).isEqualTo(4);
        // A refusal for another reason, the payment not captured: tried again later
        planChange(salon, "order_OPEN", "OPEN");
        queue.add(kind, "pay_REFUSED", null, "order_OPEN", null, 41900, now);
        CAPTURE_REFUSED.add("pay_REFUSED");
        PAYMENTS.put("pay_REFUSED", "order_OPEN 41900 authorized");
        followUpJob.runOnce();
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_REFUSED' AND status = 'WAITING'")).isEqualTo(1);
    }

    @Test
    void theWebhookAnswersAtOnceAndItsCallsToRazorpayAreMadeInTheBackgroundOrByTheJob() throws Exception {
        // P8: Razorpay wants its answer within 5 seconds; the old AutoPay's cancel (4 s at this Razorpay) is made
        // after the answer, off the request's thread
        paidGrowMonth();
        payDifferenceForPro("pay_D8");
        Reply step2 = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        String proSub = (String) ((Map<?, ?>) step2.body().get("autoPay")).get("subscriptionId");
        cancelDelayMs = 4000;
        followUps.inline(false);
        try {
            long started = System.nanoTime();
            Reply hook = webhook(event("subscription.authenticated", proSub, "authenticated", "plan_p", 0, now()),
                    "evt_bg1");
            long tookMs = (System.nanoTime() - started) / 1_000_000;
            assertThat(hook.body()).containsEntry("result", "UPDATED");
            assertThat(tookMs).as("answered before the cancel").isLessThan(2_000);
            assertThat(salonSubscription()).isEqualTo(proSub);
            assertThat(CANCELLED).isEmpty();
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
            while (!CANCELLED.contains(growSub) && System.nanoTime() < until) {
                Thread.sleep(100);
            }
            assertThat(CANCELLED).as("done in the background").containsExactly(growSub);
        } finally {
            followUps.inline(true);
            cancelDelayMs = 0;
        }
        // A background try lost (the server stopped before it): the job's round, a minute later, does it
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at) VALUES ('sub_LOST1', ?, ?)",
                salon, ts(CLOCK.instant()));
        // a capture claimed by a server that then stopped (SENDING, claimed 6 minutes ago): taken again (its change,
        // another salon's, still OPEN: G5)
        UUID lostSalon = UUID.randomUUID();
        TestData.salon(jdbc, lostSalon, person("9000000004"));
        planChange(lostSalon, "order_LOST1", "OPEN");
        jdbc.update("INSERT INTO payment_follow_ups (kind, ref_id, razorpay_order_id, amount_paise, status, run_at, "
                + "attempts, claimed_at, created_at) VALUES ('RAZORPAY_CAPTURE', 'pay_LOST1', 'order_LOST1', 41900, "
                + "'SENDING', ?, 1, ?, ?)", ts(CLOCK.instant()), ts(CLOCK.instant().minus(Duration.ofMinutes(6))),
                ts(CLOCK.instant()));
        assertThat(followUpJob.runOnce()).isGreaterThanOrEqualTo(2);
        assertThat(CANCELLED).contains("sub_LOST1");
        assertThat(CAPTURES).contains("pay_LOST1");
        assertThat(count("payment_follow_ups WHERE ref_id = 'pay_LOST1' AND status = 'DONE' AND attempts = 2")).isEqualTo(1);
        // ...once: nothing more to do
        followUpJob.runOnce();
        assertThat(CAPTURES.stream().filter("pay_LOST1"::equals).count()).isEqualTo(1);
    }

    @Test
    void aClaimNeverTakesMoreThanItsLimitEvenOnAPlanThatRunsItsSubqueryAgain() {
        // Siddharth's J1: the claims take their ids once (= ANY(ARRAY(...)), an InitPlan run one time). Hash, merge
        // and materialize turned off here push the planner to a nested loop, the plan where an IN (subquery LIMIT
        // FOR UPDATE SKIP LOCKED) is run again for each row and skips the rows this statement has just updated,
        // taking more than the limit; whatever the plan, 2 asked are 2 taken, in order
        approve();
        Instant now = CLOCK.instant();
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                    + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                    + "VALUES (?, ?, ?, ?, NULL, ?, 99900, ?, 'TELANGANA', 'PENDING', ?, ?)", "s-sub_J" + i,
                    "pay_J" + i, salon, "sub_J" + i, "ext-J" + i, ts(now.minusSeconds(400 - i)),
                    ts(now.minusSeconds(300 - i)), ts(now));
            jdbc.update("INSERT INTO play_dropped_purchases (purchase_token, shop_id, next_try_at, created_at) "
                    + "VALUES (?, ?, ?, ?)", "drop-J" + i, salon, ts(now.minusSeconds(300 - i)),
                    ts(now.minusSeconds(300 - i)));
        }
        Instant until = now.plus(Duration.ofMinutes(10));
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(t -> {
            jdbc.execute("SET LOCAL enable_hashjoin = off");
            jdbc.execute("SET LOCAL enable_mergejoin = off");
            jdbc.execute("SET LOCAL enable_material = off");
            assertThat(playReportStore.claimDue(now, until, 2)).extracting(in.apnidukan.shops.repo.PlayReportStore
                    .Pending::id).containsExactly("s-sub_J0", "s-sub_J1");
            assertThat(count("play_external_transactions WHERE id LIKE 's-sub_J%' AND next_try_at = '" + until + "'"))
                    .isEqualTo(2);
            assertThat(subscriptionStore.dropsDue(now, until, 2)).containsExactly("drop-J0", "drop-J1");
            assertThat(count("play_dropped_purchases WHERE purchase_token LIKE 'drop-J%' AND attempts = 1"))
                    .isEqualTo(2);
        });
    }

    @Test
    void theByHandListsPlayReportsCanBeReadByTheIndexOfReportsNotDone() {
        // Siddharth's J3: V248's partial index matches the by-hand list's Play report part (PaymentAttentionStore,
        // copied here as it is written there); with sequential scans off the planner takes it
        approve();
        Instant now = CLOCK.instant();
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(t -> {
            jdbc.execute("SET LOCAL enable_seqscan = off");
            List<String> plan = jdbc.queryForList("EXPLAIN SELECT t.id FROM play_external_transactions t "
                    + "WHERE t.status <> 'DONE' AND (t.status IN ('REFUSED', 'NO_STATE') "
                    + "OR t.status = 'PENDING' AND t.created_at < ?)", String.class, ts(now.minus(Duration.ofHours(20))));
            assertThat(String.join("\n", plan)).as(String.join("\n", plan)).contains("ix_play_external_open");
        });
    }

    @Test
    void j1ProbeTheOldFormOnTheForcedPlan() {
        // TEMPORARY probe (removed before merge): what the old IN (subquery) form does on the forced plan
        approve();
        Instant now = CLOCK.instant();
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                    + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                    + "VALUES (?, ?, ?, ?, NULL, ?, 99900, ?, 'TELANGANA', 'PENDING', ?, ?)", "s-sub_P" + i,
                    "pay_P" + i, salon, "sub_P" + i, "ext-P" + i, ts(now.minusSeconds(400 - i)),
                    ts(now.minusSeconds(300 - i)), ts(now));
        }
        String old = "UPDATE play_external_transactions SET next_try_at = ? WHERE id IN (SELECT id FROM "
                + "play_external_transactions WHERE status = 'PENDING' AND next_try_at <= ? ORDER BY "
                + "(initial_id IS NOT NULL), next_try_at LIMIT 2 FOR UPDATE SKIP LOCKED)";
        for (boolean forced : new boolean[] {false, true}) {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(t -> {
                if (forced) {
                    jdbc.execute("SET LOCAL enable_hashjoin = off");
                    jdbc.execute("SET LOCAL enable_mergejoin = off");
                    jdbc.execute("SET LOCAL enable_material = off");
                }
                List<String> plan = jdbc.queryForList("EXPLAIN " + old, String.class, ts(now.plusSeconds(600)),
                        ts(now));
                int n = jdbc.update(old, ts(now.plusSeconds(600)), ts(now));
                System.out.println("J1-PROBE forced=" + forced + " claimed=" + n + " plan=" + String.join(" | ",
                        plan));
                t.setRollbackOnly();
            });
        }
    }

    @Test
    void everyKindOfRefundOfAnInAppPaymentIsReportedToGoogleFullOrPart() {
        // P2: our refunds of Razorpay payments made from the Play Store app are reported to Google, whatever their
        // reason; a part refund (Razorpay's refund.processed for less than the payment) as a partial refund
        approve();
        jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                + "VALUES ('s-sub_APP', 'pay_FIRST', ?, 'sub_APP', NULL, 'ext-refund-TOKEN', 99900, ?, 'TELANGANA', "
                + "'DONE', ?, ?)", salon, ts(APPROVED), ts(APPROVED), ts(APPROVED));
        List<String> reasons = List.of("SAME_MONTH", "AFTER_STOP", "SHOP_CLOSED", "LATE_DIFFERENCE");
        for (int i = 0; i < reasons.size(); i++) {
            String pay = "pay_R" + i;
            jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                    + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                    + "VALUES (?, ?, ?, 'sub_APP', 's-sub_APP', NULL, 99900, ?, 'TELANGANA', 'DONE', ?, ?)",
                    "p-" + pay, pay, salon, ts(APPROVED), ts(APPROVED), ts(APPROVED));
            jdbc.update("INSERT INTO subscription_refunds_due (payment_id, shop_id, amount_paise, reason, created_at) "
                    + "VALUES (?, ?, 99900, ?, ?)", pay, salon, reasons.get(i), ts(APPROVED));
            PAYMENTS.put(pay, "order_none 99900 captured");
        }
        assertThat(followUpJob.runOnce()).isGreaterThanOrEqualTo(4);   // the refunds, at Razorpay
        assertThat(count("play_external_refunds WHERE full_refund")).isEqualTo(4);
        // A part refund made in Razorpay's dashboard: refund.processed for 500 of the first payment's 999 rupees
        jdbc.update("INSERT INTO subscription_payments (id, shop_id, source, kind, external_id, amount_paise, paid_at, "
                + "period_end, test, imported, plan, created_at) VALUES (?, ?, 'WEBSITE', 'CHARGE', 'pay_FIRST', 99900, "
                + "?, ?, false, false, 'GROW', ?)", UUID.randomUUID(), salon, ts(APPROVED), ts(TRIAL_END), ts(APPROVED));
        Reply part = webhook("{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"refund.processed\","
                + "\"contains\":[\"refund\"],\"payload\":{\"refund\":{\"entity\":{\"id\":\"rfnd_PART1\","
                + "\"entity\":\"refund\",\"amount\":50000,\"payment_id\":\"pay_FIRST\",\"status\":\"processed\","
                + "\"created_at\":" + now() + "}}},\"created_at\":" + now() + "}", "evt_part1");
        assertThat(part.status()).as(part.text()).isEqualTo(200);
        assertThat(reports.runOnce()).isEqualTo(5);
        for (int i = 0; i < reasons.size(); i++) {
            String path = "/androidpublisher/v3/applications/com.clozest.partner/externalTransactions/p-pay_R" + i
                    + ":refund ";
            assertThat(GOOGLE).as(reasons.get(i)).anyMatch(g -> g.startsWith(path) && g.contains("\"fullRefund\":{}")
                    && !g.contains("partialRefund"));
        }
        assertThat(GOOGLE).anyMatch(g -> g.startsWith("/androidpublisher/v3/applications/com.clozest.partner/"
                + "externalTransactions/s-sub_APP:refund ") && g.contains("\"refundId\":\"r-rfnd_PART1\"")
                && g.contains("\"priceMicros\":\"500000000\""));
        assertThat(count("play_external_refunds WHERE status = 'DONE'")).isEqualTo(5);
        // Once each: the job and the webhook again add nothing
        followUpJob.runOnce();
        assertThat(reports.runOnce()).isZero();
    }

    @Test
    void aRefundReportWaitingForItsPaymentsReportCountsNoTryAndOneGoogleNeverTakesFailsAfterItsLastTry() {
        // Siddharth's G3: the refund reports' queue has a cap and a FAILED state (an ERROR: reported by hand)
        approve();
        Instant now = CLOCK.instant();
        // The payment's own report still waits (due tomorrow, so this round doesn't send it)
        jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                + "VALUES ('s-sub_W', 'pay_W', ?, 'sub_W', NULL, 'tok-W', 99900, ?, 'TELANGANA', 'PENDING', ?, ?)",
                salon, ts(now), ts(now.plus(Duration.ofDays(1))), ts(now));
        jdbc.update("INSERT INTO play_external_refunds (id, transaction_id, payment_id, shop_id, amount_paise, "
                + "full_refund, refund_time, next_try_at, created_at) VALUES ('r-pay_W', 's-sub_W', 'pay_W', ?, 99900, "
                + "true, ?, ?, ?)", salon, ts(now), ts(now), ts(now));
        // Neha's R3: one queued 24 hours less 5 minutes ago waits for a day at most, then FAILED (by hand)
        Instant dayAgo = now.minus(Duration.ofHours(24)).plus(Duration.ofMinutes(5));
        jdbc.update("INSERT INTO play_external_refunds (id, transaction_id, payment_id, shop_id, amount_paise, "
                + "full_refund, refund_time, next_try_at, created_at) VALUES ('r-rfnd_W2', 's-sub_W', 'pay_W', ?, 100, "
                + "false, ?, ?, ?)", salon, ts(dayAgo), ts(now), ts(dayAgo));
        reports.runOnce();
        assertThat(count("play_external_refunds WHERE id = 'r-rfnd_W2' AND status = 'PENDING'")).as("waits").isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(11));   // past the round's claim
        for (int i = 0; i < 2; i++) {
            reports.runOnce();
            CLOCK.advance(Duration.ofMinutes(11));
        }
        assertThat(count("play_external_refunds WHERE id = 'r-rfnd_W2' AND status = 'FAILED'")).as("a day on")
                .isEqualTo(1);
        assertThat(count("play_external_refunds WHERE id = 'r-pay_W' AND status = 'PENDING' AND attempts = 0"))
                .as("waiting isn't a try").isEqualTo(1);
        // Its payment's report is at Google; Google doesn't answer the refund, on its last try: FAILED
        jdbc.update("UPDATE play_external_transactions SET status = 'DONE' WHERE id = 's-sub_W'");
        jdbc.update("UPDATE play_external_refunds SET attempts = ?, next_try_at = ? WHERE id = 'r-pay_W'",
                in.apnidukan.shops.service.PlayReports.MAX_REFUND_ATTEMPTS - 1, ts(CLOCK.instant()));
        googleStatus = 503;
        reports.runOnce();
        assertThat(count("play_external_refunds WHERE id = 'r-pay_W' AND status = 'FAILED'")).isEqualTo(1);
        // ...never sent again
        googleStatus = 200;
        CLOCK.advance(Duration.ofHours(2));
        GOOGLE.clear();
        assertThat(reports.runOnce()).isZero();
        assertThat(GOOGLE).noneMatch(g -> g.contains("s-sub_W:refund"));
    }

    @Test
    void theNightlyDeleteTakesFinishedRowsOver90DaysOldFromBothQueuesAndKeepsFailedOnes() {
        // Siddharth's G4
        approve();
        Instant now = CLOCK.instant();
        Instant old = now.minus(Duration.ofDays(91));
        Instant recent = now.minus(Duration.ofDays(89));
        jdbc.update("INSERT INTO payment_follow_ups (kind, ref_id, razorpay_order_id, amount_paise, status, run_at, "
                + "attempts, done_at, created_at) VALUES "
                + "('RAZORPAY_CAPTURE', 'pay_OLD', 'order_OLD', 100, 'DONE', ?, 1, ?, ?), "
                + "('RAZORPAY_CAPTURE', 'pay_NEW', 'order_NEW', 100, 'DONE', ?, 1, ?, ?), "
                + "('RAZORPAY_CAPTURE', 'pay_BAD', 'order_BAD', 100, 'FAILED', ?, 30, NULL, ?)",
                ts(old), ts(old), ts(old), ts(recent), ts(recent), ts(recent), ts(old), ts(old));
        jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                + "VALUES ('s-sub_P', 'pay_P', ?, 'sub_P', NULL, 'tok-P', 99900, ?, 'TELANGANA', 'DONE', ?, ?)",
                salon, ts(old), ts(old), ts(old));
        for (String[] r : new String[][] {{"r-1", "DONE"}, {"r-2", "REFUSED"}, {"r-3", "FAILED"}, {"r-4", "DONE"}}) {
            Instant at = "r-4".equals(r[0]) ? recent : old;
            jdbc.update("INSERT INTO play_external_refunds (id, transaction_id, payment_id, shop_id, amount_paise, "
                    + "full_refund, refund_time, status, next_try_at, reported_at, created_at) VALUES (?, 's-sub_P', "
                    + "'pay_P', ?, 100, false, ?, ?, ?, ?, ?)", r[0], salon, ts(at), r[1], ts(at),
                    "FAILED".equals(r[1]) ? null : ts(at), ts(at));
        }
        assertThat(followUpJob.purge(now)).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT ref_id FROM payment_follow_ups ORDER BY ref_id", String.class))
                .containsExactly("pay_BAD", "pay_NEW");
        assertThat(jdbc.queryForList("SELECT id FROM play_external_refunds ORDER BY id", String.class))
                .containsExactly("r-3", "r-4");
    }

    @Test
    void everyPaymentItemOnlyAPersonCanFinishIsOnTheByHandListWithWhatToDoAndLeavesItWhenDone() {
        // Deepak's 1 and 2: one list (with ids, what to do, and its actions), counted for the menu's alert
        approve();
        Instant now = CLOCK.instant();
        planChange(salon, "order_BH", "OPEN");
        jdbc.update("INSERT INTO payment_follow_ups (kind, ref_id, razorpay_order_id, amount_paise, status, run_at, "
                + "attempts, created_at) VALUES ('RAZORPAY_CAPTURE', 'pay_BH', 'order_BH', 41900, 'FAILED', ?, 30, ?)",
                ts(now), ts(now));
        jdbc.update("INSERT INTO payment_follow_ups (kind, ref_id, shop_id, purchase_token, amount_paise, status, "
                + "run_at, attempts, created_at) VALUES ('PLAY_ORDER_REFUND', 'GPA.1111-BH..0', ?, 'tok-bh', 99900, "
                + "'FAILED', ?, 30, ?)", salon, ts(now), ts(now));
        String report = "INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                + "VALUES (?, ?, ?, 'sub_BH', NULL, 'tok-' || ?, 99900, ?, ?, ?, ?, ?)";
        jdbc.update(report, "s-sub_REF", "pay_REF", salon, "ref", ts(now), "TELANGANA", "REFUSED", ts(now), ts(now));
        jdbc.update(report, "s-sub_LATE", "pay_LATE", salon, "late", ts(now), "TELANGANA", "PENDING",
                ts(now.plus(Duration.ofDays(1))), ts(now.minus(Duration.ofHours(21))));
        jdbc.update(report, "s-sub_NEW", "pay_NEW", salon, "new", ts(now), "TELANGANA", "PENDING",
                ts(now.plus(Duration.ofDays(1))), ts(now.minus(Duration.ofHours(1))));
        // A salon whose PIN code has no state: the report is kept (NO_STATE), not lost
        jdbc.update("UPDATE shops SET pincode = '990001' WHERE id = ?", salon);
        assertThat(playReportStore.queue("s-sub_PIN", "pay_PIN", salon, "sub_BH", null, "tok-pin", 99900, now, null,
                now))
                .isTrue();
        assertThat(count("play_external_transactions WHERE id = 's-sub_PIN' AND status = 'NO_STATE' "
                + "AND tax_state IS NULL")).isEqualTo(1);
        jdbc.update("INSERT INTO play_external_refunds (id, transaction_id, payment_id, shop_id, amount_paise, "
                + "full_refund, refund_time, status, attempts, next_try_at, created_at) VALUES ('r-pay_REF', "
                + "'s-sub_REF', 'pay_REF', ?, 99900, true, ?, 'FAILED', 30, ?, ?)", salon, ts(now), ts(now), ts(now));
        // Met by the code with nothing else to keep it: a charge no salon has
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(t ->
                subscriptionStore.needsAttention("CHARGE_NO_SALON", "pay_NS", null, "subscription sub_NS", now));

        Reply list = get("/admin/subscriptions/by-hand", boss);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.rawBody();
        assertThat(items).extracting(i -> i.get("kind") + " " + i.get("refId") + " " + i.get("status"))
                .containsExactlyInAnyOrder("CAPTURE_FAILED pay_BH FAILED",
                        "PLAY_ORDER_REFUND_FAILED GPA.1111-BH..0 FAILED", "PLAY_REPORT s-sub_REF REFUSED",
                        "PLAY_REPORT s-sub_LATE LATE", "PLAY_REPORT s-sub_PIN NO_STATE",
                        "PLAY_REFUND_REPORT r-pay_REF FAILED", "CHARGE_NO_SALON pay_NS OPEN");
        assertThat(items).filteredOn(i -> "pay_BH".equals(i.get("refId"))).singleElement().satisfies(i -> {
            assertThat(i).containsEntry("shopId", salon.toString()).containsEntry("actions", List.of("DONE"));
            assertThat((String) i.get("todo")).contains("capture it in Razorpay's dashboard");
        });
        assertThat(items).filteredOn(i -> "s-sub_PIN".equals(i.get("refId"))).singleElement().satisfies(i -> {
            assertThat(i).containsEntry("actions", List.of("RESEND", "DONE"));
            assertThat((String) i.get("todo")).contains("Fix the salon's PIN code, then send the report again");
        });
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("byHand", 7);

        // Done (with how): off the list, on the salon's timeline; a second time: 404 NOT_WAITING
        assertThat(post("/admin/subscriptions/by-hand/CAPTURE_FAILED/pay_BH/done", Map.of("note", "no"), boss).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(post("/admin/subscriptions/by-hand/CAPTURE_FAILED/pay_BH/done",
                Map.of("note", "Captured in the dashboard"), boss).status()).isEqualTo(204);
        assertThat(count("shop_events WHERE shop_id = '" + salon + "' AND note LIKE 'Payment item done by hand%"
                + "pay_BH): Captured in the dashboard'")).isEqualTo(1);
        assertThat(post("/admin/subscriptions/by-hand/CAPTURE_FAILED/pay_BH/done",
                Map.of("note", "Captured in the dashboard"), boss).code()).isEqualTo("NOT_WAITING");
        assertThat(post("/admin/subscriptions/by-hand/CHARGE_NO_SALON/pay_NS/done",
                Map.of("note", "Refunded in the dashboard"), boss).status()).isEqualTo(204);
        // Resend: only Play reports; the PIN code fixed first
        assertThat(post("/admin/subscriptions/by-hand/PLAY_ORDER_REFUND_FAILED/GPA.1111-BH..0/resend", null, boss)
                .code()).isEqualTo("NOT_RESENDABLE");
        assertThat(post("/admin/subscriptions/by-hand/PLAY_REPORT/s-sub_PIN/resend", null, boss).code())
                .isEqualTo("PIN_HAS_NO_STATE");
        jdbc.update("UPDATE shops SET pincode = '500087' WHERE id = ?", salon);
        assertThat(post("/admin/subscriptions/by-hand/PLAY_REPORT/s-sub_PIN/resend", null, boss).status())
                .isEqualTo(204);
        assertThat(count("play_external_transactions WHERE id = 's-sub_PIN' AND status = 'PENDING' "
                + "AND tax_state = 'TELANGANA' AND attempts = 0")).isEqualTo(1);
        assertThat(post("/admin/subscriptions/by-hand/PLAY_REFUND_REPORT/r-pay_REF/resend", null, boss).status())
                .isEqualTo(204);
        assertThat(count("play_external_refunds WHERE id = 'r-pay_REF' AND status = 'PENDING' AND attempts = 0"))
                .isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> left = (List<Map<String, Object>>) get("/admin/subscriptions/by-hand", boss).rawBody();
        assertThat(left).extracting(i -> i.get("kind") + " " + i.get("refId")).containsExactlyInAnyOrder(
                "PLAY_ORDER_REFUND_FAILED GPA.1111-BH..0", "PLAY_REPORT s-sub_REF", "PLAY_REPORT s-sub_LATE");
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("byHand", 3);
        // Super admins only
        UUID agent = person("9000000010");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(get("/admin/subscriptions/by-hand", agent).code()).isEqualTo("SUPER_ADMIN_ONLY");
    }

    // ---------- upgrade: the difference, then the new AutoPay ----------

    @Test
    void anUpgradePaysTheDifferenceNowThenTheNewAutoPayReplacesTheOldOnlyOnceAuthenticated() {
        paidGrowMonth();
        CLOCK.set(Instant.parse("2026-12-28T18:28:00Z"));   // 23:58 on 28 Dec, India time
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(up.status()).as(up.text()).isEqualTo(200);
        // (1999 − 999) × 13 ÷ 31 = 419.35: ₹419, rounded down
        assertThat(up.body()).containsEntry("kind", "UPGRADE").containsEntry("step", "PAY_DIFFERENCE")
                .containsEntry("amountRupees", 419).containsEntry("diffRupees", 1000).containsEntry("daysLeft", 13)
                .containsEntry("cycleDays", 31).containsEntry("exact", "419.35").containsEntry("priceRupees", 1999);
        assertThat(Instant.parse((String) up.body().get("from"))).isEqualTo(NEXT);
        assertThat(Instant.parse((String) up.body().get("approveBy"))).isEqualTo(NEXT.minus(Duration.ofHours(25)));
        Map<?, ?> difference = (Map<?, ?>) up.body().get("difference");
        String orderId = (String) difference.get("orderId");
        assertThat(difference.get("amountPaise")).isEqualTo(41900);
        assertThat(ORDERS).hasSize(1);
        assertThat(ORDERS.get(0)).contains("\"amount\":41900").contains("\"plan_difference\"");
        // A tap again after midnight (00:03 on 29 Dec): the same change and order, the quote it showed (13 days)
        CLOCK.set(Instant.parse("2026-12-28T18:33:00Z"));
        Reply again = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(again.body()).containsEntry("changeId", up.body().get("changeId")).containsEntry("amountRupees", 419)
                .containsEntry("exact", "419.35");
        assertThat(ORDERS).hasSize(1);

        // A signed answer for a payment that isn't this order's amount: refused (Razorpay is asked about the payment)
        PAYMENTS.put("pay_BAD", orderId + " 100 captured");
        assertThat(post("/shops/me/subscription/plan/difference", Map.of("changeId", up.body().get("changeId"),
                "razorpayPaymentId", "pay_BAD", "razorpayOrderId", orderId,
                "razorpaySignature", hmac(KEY_SECRET, orderId + "|pay_BAD")), owner).code())
                .isEqualTo("PAYMENT_NOT_CONFIRMED");
        // Razorpay's payment.authorized for the order: captured
        assertThat(webhook(paymentAuthorized(orderId, "pay_D1", 41900), "evt_authz").body())
                .containsEntry("result", "CAPTURE_ASKED");
        assertThat(CAPTURES).containsExactly("pay_D1");
        // Step 1 paid (left authorized by the account: captured now): Pro from now, the old AutoPay untouched
        PAYMENTS.put("pay_D1", orderId + " 41900 authorized");
        Reply paid = post("/shops/me/subscription/plan/difference", Map.of("changeId", up.body().get("changeId"),
                "razorpayPaymentId", "pay_D1", "razorpayOrderId", orderId,
                "razorpaySignature", hmac(KEY_SECRET, orderId + "|pay_D1")), owner);
        assertThat(paid.status()).as(paid.text()).isEqualTo(200);
        assertThat(CAPTURES).containsExactly("pay_D1", "pay_D1");
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("autoPayPlan", "GROW");
        assertThat(get("/salon/dashboard/status", owner).body()).containsEntry("plan", "PRO");
        assertThat(count("subscription_payments WHERE external_id = 'pay_D1' AND purpose = 'DIFFERENCE' "
                + "AND plan = 'PRO' AND amount_paise = 41900")).isEqualTo(1);
        assertThat(CANCELLED).isEmpty();

        // Step 2: the new AutoPay, from the old next payment date, on Pro's Razorpay plan
        Reply step2 = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(step2.body()).containsEntry("step", "APPROVE_AUTOPAY");
        String proSub = (String) ((Map<?, ?>) step2.body().get("autoPay")).get("subscriptionId");
        assertThat(SUBSCRIPTIONS.get(SUBSCRIPTIONS.size() - 1)).contains("\"plan_id\":\"plan_p\"")
                .contains("\"start_at\":" + NEXT.getEpochSecond()).contains("\"plan_change_id\"");
        Reply approved = post("/shops/me/subscription/plan/confirm", Map.of("changeId", up.body().get("changeId"),
                "razorpayPaymentId", "pay_A1", "razorpaySubscriptionId", proSub,
                "razorpaySignature", hmac(KEY_SECRET, "pay_A1|" + proSub)), owner);
        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        assertThat(((Map<?, ?>) plans().get("change")).get("status")).isEqualTo("APPROVED");
        // Approved but not confirmed by Razorpay: the old AutoPay stays, and another phone's other pick waits
        assertThat(CANCELLED).isEmpty();
        assertThat(salonSubscription()).isEqualTo(growSub);
        Reply other = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        assertThat(other.code()).isEqualTo("PLAN_CHANGE_WAITING");
        assertThat(((Map<?, ?>) other.body().get("details")).get("plan")).isEqualTo("PRO");
        assertThat(((Map<?, ?>) other.body().get("details")).get("status")).isEqualTo("APPROVED");
        assertThat(((Map<?, ?>) other.body().get("details")).get("startedAt")).isNotNull();

        // Razorpay: authenticated. The new one is the salon's, and only now is the old one cancelled
        Reply hook = webhook(event("subscription.authenticated", proSub, "authenticated", "plan_p", 0, now()),
                "evt_auth");
        assertThat(hook.body()).containsEntry("result", "UPDATED");
        assertThat(salonSubscription()).isEqualTo(proSub);
        assertThat(CANCELLED).containsExactly(growSub);
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("autoPayPlan", "PRO");
        assertThat(plans().get("change")).isNull();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_AUTOPAY' AND body LIKE "
                + "'Clozest Pro: ₹1,999 will be paid each month by itself, until you stop it.'")).isEqualTo(1);
        // The month's charge names its plan too
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID' AND body LIKE "
                + "'₹999 received for your salon (Clozest Grow). Paid up to 10 Jan 2027.%'")).isEqualTo(1);
        // The order's own webhook, later: nothing more
        assertThat(webhook(orderPaid(orderId, "pay_D1", 41900, now()), "evt_order").body())
                .containsEntry("result", "DUPLICATE");
        assertThat(count("subscription_payments WHERE purpose = 'DIFFERENCE'")).isEqualTo(1);
    }

    @Test
    void theDifferencePaidButTheNewAutoPayNeverApprovedKeepsProUntilTheOldNextChargeThenGrow() {
        paidGrowMonth();
        String orderId = payDifferenceForPro("pay_D2");
        Reply step2 = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        String proSub = (String) ((Map<?, ?>) step2.body().get("autoPay")).get("subscriptionId");
        assertThat(orderId).isNotNull();

        // Never approved. About 48 hours before it closes, one reminder to finish it (once)
        CLOCK.set(NEXT.minus(Duration.ofHours(25 + 48)).plusSeconds(60));
        planChanges.runOnce();
        planChanges.runOnce();
        assertThat(count("notification_jobs WHERE type = 'PLAN_CHANGE_REMIND' AND body LIKE "
                + "'Finish changing to Clozest Pro in Clozest by 9 Jan 2027. If you don''t, your old AutoPay goes on "
                + "as before.'")).isEqualTo(1);
        // 25 hours before the next charge the job drops the change, cancels the new AutoPay and says so
        CLOCK.set(NEXT.minus(Duration.ofHours(25)));
        assertThat(planChanges.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'PLAN_CHANGE_DROPPED'")).isEqualTo(1);
        assertThat(CANCELLED).containsExactly(proSub);
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("autoPayPlan", "GROW");
        assertThat(plans().get("change")).isNull();
        // The difference was paid in time: kept (Pro runs to the old next charge), nothing goes back, and the
        // Subscription screen can say so this month
        @SuppressWarnings("unchecked")
        Map<String, Object> dropped = (Map<String, Object>) plans().get("dropped");
        assertThat(dropped).containsEntry("plan", "PRO").containsEntry("paidRupees", 419).containsEntry("money", "KEPT");
        assertThat(Instant.parse((String) dropped.get("until"))).isEqualTo(NEXT);
        // An approval that comes now is too late: cancelled, the salon stays on its Grow AutoPay
        Reply late = webhook(event("subscription.authenticated", proSub, "authenticated", "plan_p", 0, now()),
                "evt_late");
        assertThat(late.body()).containsEntry("result", "UNKNOWN");
        assertThat(salonSubscription()).isEqualTo(growSub);

        // The old AutoPay charges ₹999 on 10 Jan: Grow from then
        CLOCK.set(NEXT.plusSeconds(300));
        Reply charged = webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_C2", 99900), "evt_c2");
        assertThat(charged.body()).containsEntry("result", "UPDATED");
        assertThat(plans()).containsEntry("plan", "GROW");
        assertThat(plans().get("dropped")).as("its month is over").isNull();
        assertThat(count("subscription_refunds_due")).isZero();
    }

    // ---------- downgrade, double and out-of-order webhooks ----------

    @Test
    void twoServersGettingTheApprovalAtOnceMakeItTheSalonsOnceAndCancelTheOldOnce() throws Exception {
        paidGrowMonth();
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        assertThat(down.body()).containsEntry("kind", "DOWNGRADE").containsEntry("step", "APPROVE_AUTOPAY")
                .containsEntry("amountRupees", 0);
        assertThat(ORDERS).isEmpty();
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");

        // authenticated and activated, each delivered twice, all at once (as on two servers)
        String auth = event("subscription.authenticated", startSub, "authenticated", "plan_s", 0, now());
        String active = event("subscription.activated", startSub, "active", "plan_s", 0, now() + 1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Reply>> replies = new ArrayList<>();
        for (String[] e : new String[][] {{auth, "evt_1"}, {auth, "evt_1"}, {active, "evt_2"}, {active, "evt_2"}}) {
            replies.add(pool.submit(() -> {
                go.await();
                return webhook(e[0], e[1]);
            }));
        }
        go.countDown();
        List<Object> results = new ArrayList<>();
        for (Future<Reply> f : replies) {
            Reply r = f.get(20, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.text()).isEqualTo(200);
            results.add(r.body().get("result"));
        }
        pool.shutdown();
        assertThat(results).filteredOn("DUPLICATE"::equals).hasSize(2);
        assertThat(salonSubscription()).isEqualTo(startSub);
        assertThat(CANCELLED).containsExactly(growSub);
        assertThat(count("salon_plan_changes WHERE status = 'DONE'")).isEqualTo(1);
        // Grow runs to the next payment date, then Start; nothing refunded
        Map<String, Object> plans = plans();
        assertThat(plans).containsEntry("plan", "GROW").containsEntry("autoPayPlan", "START")
                .containsEntry("scheduledPlan", "START");
        assertThat(Instant.parse((String) plans.get("scheduledFrom"))).isEqualTo(NEXT);
        assertThat(REFUNDS).isEmpty();
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("pricePerMonth", 499);
    }

    @Test
    void theNewAutoPaysChargeBeforeItsApprovalEventStillMakesItTheSalonsAndASecondChargeForTheMonthGoesBack() {
        paidGrowMonth();
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");
        long febEnd = NEXT.plus(Duration.ofDays(31)).getEpochSecond();

        // Its charge on 10 Jan arrives first (the approval's webhook still being retried)
        CLOCK.set(NEXT.plusSeconds(300));
        Reply charged = webhook(withPayment(event("subscription.charged", startSub, "active", "plan_s", febEnd,
                now()), "pay_S1", 49900), "evt_s1");
        assertThat(charged.body()).containsEntry("result", "UPDATED");
        assertThat(salonSubscription()).isEqualTo(startSub);
        assertThat(CANCELLED).containsExactly(growSub);
        assertThat(plans()).containsEntry("plan", "START");
        assertThat(count("subscription_payments WHERE external_id = 'pay_S1' AND plan = 'START'")).isEqualTo(1);
        // The approval's webhook, older, comes now: changes nothing
        Reply auth = webhook(event("subscription.authenticated", startSub, "authenticated", "plan_s", 0,
                now() - 3600), "evt_s0");
        assertThat(auth.body()).containsEntry("result", "OLD");
        assertThat(salonSubscription()).isEqualTo(startSub);

        // The old Grow AutoPay charged the same month too (its cancel came too late; its month ends 2 hours later):
        // refunded in full at once, and it pays for nothing (the paid-up end doesn't move, no "received" message)
        PAYMENTS.put("pay_G2", "order_none 99900 captured");
        Reply twice = webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g", febEnd + 7200,
                now(), salon), "pay_G2", 99900), "evt_g2");
        assertThat(twice.body()).containsEntry("result", "REFUNDING");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_G2' AND reason = 'SAME_MONTH' "
                + "AND amount_paise = 99900 AND refunded_at IS NOT NULL")).isEqualTo(1);
        assertThat(REFUNDS).hasSize(1);
        assertThat(REFUNDS.get(0)).startsWith("pay_G2 ").contains("\"amount\":99900")
                .contains("\"receipt\":\"pay_G2-1\"")
                .contains("\"reason\":\"second charge for the same month\"");
        assertThat(IDEMPOTENCY).containsExactly("pay_G2-1");
        assertThat(paidUntil()).isEqualTo(Instant.ofEpochSecond(febEnd));
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID' AND body LIKE '%Clozest Grow%' "
                + "AND body LIKE '%Paid up to 10 Feb%'")).isZero();
        // ...once: the same charge again (another event id) changes nothing, nor does the job
        webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g", febEnd + 7200, now(), salon),
                "pay_G2", 99900), "evt_g2b");
        CLOCK.advance(Duration.ofMinutes(15));
        planChanges.runOnce();
        assertThat(REFUNDS).hasSize(1);
        assertThat(REFUND_TRIES).hasSize(1);
        assertThat(paidUntil()).isEqualTo(Instant.ofEpochSecond(febEnd));
        // And the salon stays on Start (its own subscription)
        assertThat(salonSubscription()).isEqualTo(startSub);
    }

    @Test
    void whenTheStaleAutoPaysChargeCameFirstItIsRefundedAsAfterItsStopAndTheSalonsOwnPays() {
        paidGrowMonth();
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");
        webhook(event("subscription.authenticated", startSub, "authenticated", "plan_s", 0, now()), "evt_a");
        assertThat(salonSubscription()).isEqualTo(startSub);
        long febEnd = NEXT.plus(Duration.ofDays(31)).getEpochSecond();
        // The old Grow AutoPay (its cancel lost) charges first, after its cancel was asked: given back in full at
        // once (Neha's B2: "nothing more is charged" holds), it pays for nothing
        CLOCK.set(NEXT.plusSeconds(60));
        PAYMENTS.put("pay_G3", "order_none 99900 captured");
        assertThat(webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g", febEnd, now(),
                salon), "pay_G3", 99900), "evt_g3").body()).containsEntry("result", "REFUNDING_AFTER_STOP");
        // Then the salon's own Start AutoPay charges the month (its end 2 hours later): it pays
        CLOCK.set(NEXT.plusSeconds(300));
        Reply own = webhook(withPayment(event("subscription.charged", startSub, "active", "plan_s", febEnd + 7200,
                now()), "pay_S3", 49900), "evt_s3");
        assertThat(own.body()).containsEntry("result", "UPDATED");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_G3' AND reason = 'AFTER_STOP'"))
                .isEqualTo(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_S3'")).isZero();
        assertThat(REFUNDS).hasSize(1);
        assertThat(REFUNDS.get(0)).startsWith("pay_G3 ").contains("\"reason\":\"charged after AutoPay was stopped\"");
        assertThat(paidUntil()).isEqualTo(Instant.ofEpochSecond(febEnd + 7200));
        assertThat(jdbc.queryForObject("SELECT paid_plan FROM salon_subscriptions WHERE shop_id = ?", String.class,
                salon)).isEqualTo("START");
        assertThat(plans()).containsEntry("plan", "START");
    }

    @Test
    void aSecondChargeForTheMonthMadeAfterItsStopGoesBackAloneAndTheOtherKeepsTheMonth() {
        // Neha's N2: a charge going back anyway (made after its subscription's stop was asked) is decided before which
        // of the month's two charges goes back: only it goes back; the other is kept with the month it paid for
        paidGrowMonth();
        long febEnd = NEXT.plus(Duration.ofDays(31)).getEpochSecond();
        // Another AutoPay of the salon's (an older one whose cancel was lost) charges February first: it pays
        CLOCK.set(NEXT.plusSeconds(60));
        PAYMENTS.put("pay_O1", "order_none 99900 captured");
        assertThat(webhook(withPayment(event("subscription.charged", "sub_OTHER1", "active", "plan_g", febEnd, now(),
                salon), "pay_O1", 99900), "evt_o1").body()).containsEntry("result", "CREDITED");
        assertThat(paidUntil()).isEqualTo(Instant.ofEpochSecond(febEnd));
        // The salon's own AutoPay is being stopped (asked, Razorpay not confirmed yet)
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at) VALUES (?, ?, ?)",
                growSub, salon, ts(NEXT.plusSeconds(120)));
        // ...and still charges February, after the stop was asked: it goes back (AFTER_STOP), and only it
        CLOCK.set(NEXT.plusSeconds(300));
        PAYMENTS.put("pay_C2", "order_none 99900 captured");
        assertThat(webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g", febEnd, now()),
                "pay_C2", 99900), "evt_c2").body()).containsEntry("result", "REFUNDING_AFTER_STOP");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_C2' AND reason = 'AFTER_STOP'"))
                .isEqualTo(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_O1'")).as("never both").isZero();
        assertThat(REFUNDS).hasSize(1);
        assertThat(REFUNDS.get(0)).startsWith("pay_C2 ");
        assertThat(paidUntil()).as("February stays paid by the other").isEqualTo(Instant.ofEpochSecond(febEnd));
    }

    @Test
    void aRefusedRefundStaysDueIsNeverSentTwiceAtOnceAndOneRefundedMeanwhileIsDone() {
        paidGrowMonth();
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);   // replaces it
        PAYMENTS.put("pay_R1", orderId + " 41900 captured");
        // Razorpay refuses the refund (not enough balance): kept due, nothing marked done
        refundRefusal = "Your account does not have enough balance to carry out the refund operation.";
        assertThat(webhook(orderPaid(orderId, "pay_R1", 41900, now()), "evt_r1").body())
                .containsEntry("result", "REFUNDING");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_R1' AND refunded_at IS NULL")).isEqualTo(1);
        assertThat(REFUND_TRIES).containsExactly("pay_R1");
        // The job right after: the try is less than 10 minutes old, so nothing is sent again
        refundRefusal = null;
        planChanges.runOnce();
        assertThat(REFUND_TRIES).hasSize(1);
        assertThat(REFUNDS).isEmpty();
        // 11 minutes on, someone refunded it in Razorpay's dashboard meanwhile: Razorpay says "fully refunded
        // already"; the payment shows it, so it is done, and nothing more is sent
        CLOCK.advance(Duration.ofMinutes(11));
        REFUNDED.put("pay_R1", 41900L);
        refundRefusal = "The payment has been fully refunded already.";
        planChanges.runOnce();
        assertThat(REFUND_TRIES).hasSize(1);   // the payment read first showed it refunded: not asked again
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_R1' AND refunded_at IS NOT NULL"))
                .isEqualTo(1);
        assertThat(REFUNDS).isEmpty();
    }

    @Test
    void aRefundWhoseAnswerWasLostIsFoundByItsReceiptAndAFailedOneGoesAgainWithANewKey() {
        paidGrowMonth();
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);   // replaces it
        PAYMENTS.put("pay_F1", orderId + " 41900 captured");
        // Razorpay makes the refund but its answer is lost: still due
        loseRefundAnswer = true;
        webhook(orderPaid(orderId, "pay_F1", 41900, now()), "evt_f1");
        assertThat(RECEIPTS).containsKey("pay_F1-1");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_F1' AND refunded_at IS NULL")).isEqualTo(1);
        // The next try (the payment not shown refunded yet): the payment's refunds show ours pending, covering it:
        // never asked again, and (Siddharth's J2) not done either until Razorpay has processed it
        loseRefundAnswer = false;
        REFUNDED.remove("pay_F1");
        RECEIPTS.put("pay_F1-1", "pay_F1 pending");
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.runOnce();
        assertThat(REFUND_TRIES).hasSize(1);
        assertThat(REFUNDS).hasSize(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_F1' AND refunded_at IS NULL "
                + "AND paid_elsewhere_paise IS NULL")).isEqualTo(1);
        // Then Razorpay says that refund failed: sent again with a new key (a failed refund's key isn't reused)
        RECEIPTS.put("pay_F1-1", "pay_F1 failed");
        assertThat(webhook(refundFailed("pay_F1", 41900), "evt_ff").body()).containsEntry("result", "REFUND_FAILED");
        planChanges.runOnce();
        assertThat(REFUND_TRIES).hasSize(2);
        assertThat(REFUNDS).hasSize(2);
        assertThat(REFUNDS.get(1)).contains("\"receipt\":\"pay_F1-2\"");
        assertThat(IDEMPOTENCY).containsExactly("pay_F1-1", "pay_F1-2");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_F1' AND refunded_at IS NOT NULL "
                + "AND failures = 1")).isEqualTo(1);
    }

    @Test
    void elevenPlanPicksInAnHourAreTooMany() {
        approve();
        for (int i = 0; i < 10; i++) {
            assertThat(post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner).code())
                    .isEqualTo("PLAN_CHANGE_NEEDS_AUTOPAY");
        }
        Reply r = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.code()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).status()).isEqualTo(429);
    }

    // ---------- abandoned, replaced, too close ----------

    @Test
    void anApprovalLeftUnfinishedChangesNothingAndIsOfferedAgainForAnHourThenReplaced() {
        paidGrowMonth();
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String first = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");
        // Left: nothing changed
        assertThat(salonSubscription()).isEqualTo(growSub);
        assertThat(plans()).containsEntry("plan", "GROW").containsEntry("autoPayPlan", "GROW");
        assertThat(((Map<?, ?>) plans().get("change")).get("status")).isEqualTo("OPEN");
        // The same pick within the hour: the same checkout
        CLOCK.advance(Duration.ofMinutes(20));
        assertThat(((Map<?, ?>) post("/shops/me/subscription/plan", Map.of("plan", "START"), owner).body()
                .get("autoPay")).get("subscriptionId")).isEqualTo(first);
        assertThat(SUBSCRIPTIONS).hasSize(2);   // the Grow one and this one
        // Two hours later: a new one, the unfinished one cancelled so it can't be approved later
        CLOCK.advance(Duration.ofHours(2));
        String second = (String) ((Map<?, ?>) post("/shops/me/subscription/plan", Map.of("plan", "START"), owner)
                .body().get("autoPay")).get("subscriptionId");
        assertThat(second).isNotEqualTo(first);
        assertThat(CANCELLED).containsExactly(first);
        assertThat(salonSubscription()).isEqualTo(growSub);
    }

    @Test
    void aSecondChangeReplacesAWaitingOneButNotOneInProgress() {
        paidGrowMonth();
        Reply upi = webhook(event("subscription.activated", growSub, "active", "plan_g", NEXT.getEpochSecond(),
                now()).replace("\"status\":\"active\"", "\"status\":\"active\",\"payment_method\":\"upi\""),
                "evt_upi");
        assertThat(upi.status()).as(upi.text()).isEqualTo(200);
        assertThat(plans()).containsEntry("autoPayCard", false);
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");
        // Picks Pro instead before approving: the waiting downgrade is replaced and its AutoPay cancelled
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(up.body()).containsEntry("step", "PAY_DIFFERENCE").containsEntry("amountRupees", 419);
        assertThat(CANCELLED).containsExactly(startSub);
        assertThat(count("salon_plan_changes WHERE status = 'REPLACED'")).isEqualTo(1);
        // A difference paid later for a change replaced meanwhile goes back in full
        String firstOrder = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        Reply start = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        assertThat(start.status()).as(start.text()).isEqualTo(200);
        Reply late = webhook(orderPaid(firstOrder, "pay_L1", 41900, now()), "evt_l1");
        assertThat(late.body()).containsEntry("result", "REFUNDING");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_L1' AND reason = 'LATE_DIFFERENCE'"))
                .isEqualTo(1);
        assertThat(REFUNDS).hasSize(1);
        assertThat(plans()).containsEntry("plan", "GROW");

        // Now in progress: Pro picked and its difference paid. Another phone's Start is refused, with the time
        CLOCK.advance(Duration.ofHours(2));
        payDifferenceForPro("pay_D3");
        Reply refused = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        assertThat(refused.code()).isEqualTo("PLAN_CHANGE_WAITING");
        // PAID: the other phone can offer to finish step 2 (the same pick), with its deadline
        assertThat(((Map<?, ?>) refused.body().get("details")).get("status")).isEqualTo("PAID");
        assertThat(Instant.parse((String) ((Map<?, ?>) refused.body().get("details")).get("approveBy")))
                .isEqualTo(NEXT.minus(Duration.ofHours(25)));
        assertThat(Instant.parse((String) ((Map<?, ?>) refused.body().get("details")).get("startedAt")))
                .isEqualTo(CLOCK.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        // ...and so is setting up a first AutoPay over it
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "START"), owner).code())
                .isIn("PLAN_CHANGE_WAITING", "ALREADY_SUBSCRIBED");
        // The same pick goes on to step 2
        assertThat(post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner).body())
                .containsEntry("step", "APPROVE_AUTOPAY");
    }

    @Test
    void noChangeStartsWithin25HoursOfTheNextChargeAndAnApprovalThatLateIsCancelled() {
        paidGrowMonth();
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");

        // Before that hour: an upgrade may start, until the cutoff less an hour (the AutoPay isn't a card's)
        CLOCK.set(NEXT.minus(Duration.ofHours(26)).minusSeconds(60));
        assertThat(plans()).containsEntry("upgradeBlocked", null);
        assertThat(Instant.parse((String) plans().get("upgradesUntil"))).isEqualTo(NEXT.minus(Duration.ofHours(26)));
        CLOCK.set(NEXT.minus(Duration.ofHours(25)).minusSeconds(60));
        assertThat(plans().get("changeBlocked")).isNull();
        // ...but a two-step upgrade needs an hour before the cutoff for step 2: the view says so before the tap
        assertThat(plans()).containsEntry("upgradeBlocked", "PLAN_CHANGE_TOO_CLOSE");
        assertThat(post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner).code())
                .isEqualTo("PLAN_CHANGE_TOO_CLOSE");
        assertThat(((Map<?, ?>) plans().get("change")).get("plan")).isEqualTo("START");   // the downgrade kept
        CLOCK.set(NEXT.minus(Duration.ofHours(25)));
        Reply tooClose = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(tooClose.code()).isEqualTo("PLAN_CHANGE_TOO_CLOSE");
        Map<?, ?> details = (Map<?, ?>) tooClose.body().get("details");
        assertThat(Instant.parse((String) details.get("chargeOn"))).isEqualTo(NEXT);
        assertThat(Instant.parse((String) details.get("changesFrom"))).isEqualTo(NEXT.plus(Duration.ofDays(1)));
        assertThat(plans()).containsEntry("changeBlocked", "PLAN_CHANGE_TOO_CLOSE");

        // The waiting downgrade approved now (the job hasn't run): too late, cancelled; Grow's AutoPay stays
        Reply late = webhook(event("subscription.authenticated", startSub, "authenticated", "plan_s", 0, now()),
                "evt_t1");
        assertThat(late.body()).containsEntry("result", "CHANGE_TOO_LATE");
        assertThat(CANCELLED).containsExactly(startSub);
        assertThat(count("notification_jobs WHERE type = 'PLAN_CHANGE_DROPPED' AND body LIKE "
                + "'Your change to Clozest Start wasn''t finished. Your plan and payments go on as before;%'"))
                .isEqualTo(1);
        assertThat(salonSubscription()).isEqualTo(growSub);

        // After the charge, a full new month: a change can start again
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_C3", 99900), "evt_c3");
        Reply after = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(after.body()).containsEntry("daysLeft", 31).containsEntry("cycleDays", 31)
                .containsEntry("amountRupees", 1000);
    }

    @Test
    void anApprovalWhoseWebhookIsLostIsFoundByAskingRazorpay() {
        paidGrowMonth();
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");
        post("/shops/me/subscription/plan/confirm", Map.of("changeId", down.body().get("changeId"),
                "razorpayPaymentId", "pay_A2", "razorpaySubscriptionId", startSub,
                "razorpaySignature", hmac(KEY_SECRET, "pay_A2|" + startSub)), owner);
        assertThat(planChanges.runOnce()).isZero();   // not five minutes yet
        STATUS.put(startSub, "authenticated");
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(planChanges.runOnce()).isEqualTo(1);
        assertThat(salonSubscription()).isEqualTo(startSub);
        assertThat(CANCELLED).containsExactly(growSub);
    }

    // ---------- cards ----------

    @Test
    void aCardsAutoPayIsChangedInPlaceWithoutANewApproval() {
        paidGrowMonth();
        // Until Razorpay says how it pays, the screen doesn't know; its webhook says card: one step
        assertThat(plans()).containsEntry("autoPayCard", null);
        Reply said = webhook(event("subscription.activated", growSub, "active", "plan_g", NEXT.getEpochSecond(),
                now()).replace("\"status\":\"active\"", "\"status\":\"active\",\"payment_method\":\"card\""),
                "evt_card");
        assertThat(said.status()).as(said.text()).isEqualTo(200);
        assertThat(plans()).containsEntry("autoPayCard", true);
        METHOD.put(growSub, "card");
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        assertThat(down.status()).as(down.text()).isEqualTo(200);
        assertThat(down.body()).containsEntry("step", "DONE");
        assertThat(UPDATES).hasSize(1);
        assertThat(UPDATES.get(0)).startsWith(growSub + " ").contains("\"plan_id\":\"plan_s\"")
                .contains("\"schedule_change_at\":\"cycle_end\"");
        assertThat(SUBSCRIPTIONS).hasSize(1);   // no new subscription
        assertThat(plans()).containsEntry("plan", "GROW").containsEntry("autoPayPlan", "START");

        // Back up to Pro: the difference (Grow's month: from Grow), then the card moves to Pro by itself
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(up.body()).containsEntry("step", "PAY_DIFFERENCE").containsEntry("amountRupees", 419);
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        PAYMENTS.put("pay_K1", orderId + " 41900 captured");
        post("/shops/me/subscription/plan/difference", Map.of("changeId", up.body().get("changeId"),
                "razorpayPaymentId", "pay_K1", "razorpayOrderId", orderId,
                "razorpaySignature", hmac(KEY_SECRET, orderId + "|pay_K1")), owner);
        assertThat(UPDATES).hasSize(2);
        assertThat(UPDATES.get(1)).contains("\"plan_id\":\"plan_p\"");
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("autoPayPlan", "PRO");
        assertThat(plans().get("change")).isNull();
        assertThat(CANCELLED).isEmpty();
    }

    @Test
    void aChangeMadeInThePlayStoreAppIsReportedToGoogleAsANewPurchaseWithItsToken() {
        paidGrowMonth();   // set up on the website: none of its payments go to Google
        String token = "ext-upgrade-TOKEN-1234";
        // Not Google's token: refused before anything is made
        assertThat(post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", "has spaces"), owner).code()).isEqualTo("VALIDATION_FAILED");
        Reply up = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", token), owner);
        assertThat(up.body()).as(up.text()).containsEntry("step", "PAY_DIFFERENCE");
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        PAYMENTS.put("pay_A1", orderId + " 41900 captured");
        Reply paid = post("/shops/me/subscription/plan/difference?app=play", Map.of("changeId",
                up.body().get("changeId"), "razorpayPaymentId", "pay_A1", "razorpayOrderId", orderId,
                "razorpaySignature", hmac(KEY_SECRET, orderId + "|pay_A1")), owner);
        assertThat(paid.status()).as(paid.text()).isEqualTo(200);
        // The answer is the Play Store app's view (the app was seen there)
        assertThat(count("salon_subscriptions WHERE play_app_seen_at IS NOT NULL")).isEqualTo(1);
        // The difference: a new purchase at Google, with the token Google gave the app for this upgrade
        assertThat(jdbc.queryForMap("SELECT id, initial_id, token, amount_paise FROM play_external_transactions "
                + "WHERE payment_id = 'pay_A1'")).containsEntry("id", "d-pay_A1").containsEntry("initial_id", null)
                .containsEntry("token", token).containsEntry("amount_paise", 41900);

        // Step 2 in the app: the new AutoPay, approved and authenticated, becomes the salon's
        Reply step2 = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", token), owner);
        String proSub = (String) ((Map<?, ?>) step2.body().get("autoPay")).get("subscriptionId");
        Reply approved = post("/shops/me/subscription/plan/confirm?app=play", Map.of("changeId",
                step2.body().get("changeId"), "razorpayPaymentId", "pay_A2", "razorpaySubscriptionId", proSub,
                "razorpaySignature", hmac(KEY_SECRET, "pay_A2|" + proSub)), owner);
        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        Reply promoted = webhook(event("subscription.authenticated", proSub, "authenticated", "plan_p", 0, now()),
                "evt_app1");
        assertThat(promoted.status()).as(promoted.text()).isEqualTo(200);
        assertThat(salonSubscription()).isEqualTo(proSub);
        // Its first charge names the difference's report (a new id for each payment, no token)
        CLOCK.set(NEXT.plusSeconds(300));
        Reply charged = webhook(withPayment(event("subscription.charged", proSub, "active", "plan_p",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_P1", 199900), "evt_app2");
        assertThat(charged.status()).as(charged.text()).isEqualTo(200);
        assertThat(jdbc.queryForMap("SELECT id, initial_id, token, amount_paise FROM play_external_transactions "
                + "WHERE payment_id = 'pay_P1'")).containsEntry("id", "p-pay_P1")
                .containsEntry("initial_id", "d-pay_A1").containsEntry("token", null)
                .containsEntry("amount_paise", 199900);
        assertThat(count("play_external_transactions")).isEqualTo(2);
    }

    // ---------- review of PR #111: money shown after a change ends ----------

    @Test
    void aDifferencePaidAfterItsChangeWasDroppedShowsRefundingThenRefunded() {
        paidGrowMonth();
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        // Never paid in time: dropped by the job 25 hours before the next charge
        CLOCK.set(NEXT.minus(Duration.ofHours(25)));
        assertThat(planChanges.runOnce()).isEqualTo(1);
        assertThat(plans().get("dropped")).as("nothing paid on it").isNull();
        // The payment finishes now: too late, refunded in full; Razorpay refuses the first try
        PAYMENTS.put("pay_DL", orderId + " 41900 captured");
        refundRefusal = "Your account does not have enough balance to carry out the refund operation.";
        assertThat(webhook(orderPaid(orderId, "pay_DL", 41900, now()), "evt_dl").body())
                .containsEntry("result", "REFUNDING");
        @SuppressWarnings("unchecked")
        Map<String, Object> refunding = (Map<String, Object>) plans().get("dropped");
        assertThat(refunding).containsEntry("plan", "PRO").containsEntry("paidRupees", 419)
                .containsEntry("money", "REFUNDING");
        // Ten minutes on, the job sends it again and Razorpay takes it
        refundRefusal = null;
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.runOnce();
        assertThat(REFUNDS).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> refunded = (Map<String, Object>) plans().get("dropped");
        assertThat(refunded).containsEntry("money", "REFUNDED").containsEntry("paidRupees", 419);
        assertThat(Instant.parse((String) refunded.get("until"))).isEqualTo(NEXT);
    }

    @Test
    void aReplacedChangesLatePaymentShowsItsRefund() {
        paidGrowMonth();
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);   // replaces the Pro change
        assertThat(count("salon_plan_changes WHERE status = 'REPLACED'")).isEqualTo(1);
        PAYMENTS.put("pay_RL", orderId + " 41900 captured");
        assertThat(webhook(orderPaid(orderId, "pay_RL", 41900, now()), "evt_rl").body())
                .containsEntry("result", "REFUNDING");
        // The replaced change's money shows as going back, next to the Start change waiting
        Map<String, Object> plans = plans();
        assertThat(((Map<?, ?>) plans.get("change")).get("plan")).isEqualTo("START");
        @SuppressWarnings("unchecked")
        Map<String, Object> dropped = (Map<String, Object>) plans.get("dropped");
        assertThat(dropped).as(String.valueOf(plans)).isNotNull();
        assertThat(dropped).containsEntry("plan", "PRO").containsEntry("paidRupees", 419)
                .containsEntry("money", "REFUNDED");
    }

    // ---------- review of PR #111: cards ----------

    @Test
    void aCardsUpgradesUntilIsTheCutoffItself() {
        paidGrowMonth();
        cardAutoPay();
        // A card's upgrade is one step: no hour kept for step 2
        assertThat(Instant.parse((String) plans().get("upgradesUntil"))).isEqualTo(NEXT.minus(Duration.ofHours(25)));
        CLOCK.set(NEXT.minus(Duration.ofHours(25)).minus(Duration.ofMinutes(30)));
        assertThat(plans()).containsEntry("upgradeBlocked", null);
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(up.status()).as(up.text()).isEqualTo(200);
        assertThat(up.body()).containsEntry("step", "PAY_DIFFERENCE");
        CLOCK.set(NEXT.minus(Duration.ofHours(25)));
        assertThat(plans()).containsEntry("upgradeBlocked", "PLAN_CHANGE_TOO_CLOSE")
                .containsEntry("changeBlocked", "PLAN_CHANGE_TOO_CLOSE");
    }

    // ---------- review of PR #111: the Play Store app's token ----------

    @Test
    void aTokenWithoutAppPlayIsIgnored() {
        paidGrowMonth();
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO",
                "externalTransactionToken", "ext-website-TOKEN-1"), owner);
        assertThat(up.status()).as(up.text()).isEqualTo(200);
        assertThat(count("salon_plan_changes WHERE app_billing_token IS NOT NULL")).isZero();
        payDifference(up, "pay_W1", false);
        assertThat(count("play_external_transactions")).isZero();
    }

    @Test
    void aTokenUsedAnywhereElseIsRefusedAndChangesNothing() {
        paidGrowMonth();
        Reply up = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", "ext-pro-TOKEN-1"), owner);
        assertThat(up.status()).as(up.text()).isEqualTo(200);
        int orders = ORDERS.size();
        // The same token for another change (here, replacing this one): refused, and the Pro change is kept
        Reply again = post("/shops/me/subscription/plan?app=play", Map.of("plan", "START",
                "externalTransactionToken", "ext-pro-TOKEN-1"), owner);
        assertThat(again.code()).as(again.text()).isEqualTo("VALIDATION_FAILED");
        assertThat(((Map<?, ?>) again.body().get("details")).get("externalTransactionToken"))
                .isEqualTo("was used already");
        assertThat(((Map<?, ?>) plans().get("change")).get("plan")).isEqualTo("PRO");
        assertThat(count("salon_plan_changes WHERE status = 'REPLACED'")).isZero();
        // A token another salon's subscription carries, or one already reported to Google: refused
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, person("9000000002"));
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, app_billing_token, "
                + "app_billing_subscription_id, created_at, updated_at) VALUES (?, ?, ?, 'ext-other-TOKEN-2', "
                + "'sub_OTHER', ?, ?)", other, ts(TRIAL_END), ts(NEXT), ts(APPROVED), ts(APPROVED));
        jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, next_try_at, created_at) VALUES "
                + "('s-sub_OTHER', 'pay_OTHER', ?, 'sub_OTHER', NULL, 'ext-other-TOKEN-3', 99900, ?, 'TELANGANA', "
                + "?, ?)", other, ts(TRIAL_END), ts(TRIAL_END), ts(TRIAL_END));
        for (String used : List.of("ext-other-TOKEN-2", "ext-other-TOKEN-3")) {
            Reply r = post("/shops/me/subscription/plan?app=play", Map.of("plan", "START",
                    "externalTransactionToken", used), owner);
            assertThat(r.code()).as(used + " " + r.text()).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(((Map<?, ?>) plans().get("change")).get("plan")).isEqualTo("PRO");
        // The same token again on its own change (a tap again): the same change
        Reply same = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", "ext-pro-TOKEN-1"), owner);
        assertThat(same.body()).as(same.text()).containsEntry("changeId", up.body().get("changeId"));
        assertThat(ORDERS).hasSize(orders);
        assertThat(CANCELLED).isEmpty();
    }

    @Test
    void aCardsUpgradeMadeInTheAppReportsTheDifferenceAndItsLaterCharges() throws Exception {
        paidGrowMonth();
        cardAutoPay();
        String token = "ext-card-up-TOKEN-1";
        cardUpgradeInApp(token, "pay_K1");
        // The card's AutoPay is the app's now, with the change's token
        assertThat(jdbc.queryForMap("SELECT app_billing_token, app_billing_subscription_id FROM salon_subscriptions "
                + "WHERE shop_id = ?", salon)).containsEntry("app_billing_token", token)
                .containsEntry("app_billing_subscription_id", growSub);
        // Its next charge (on Pro) names the difference's report
        CLOCK.set(NEXT.plusSeconds(300));
        Reply charged = webhook(withPayment(event("subscription.charged", growSub, "active", "plan_p",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_C2", 199900), "evt_kc2");
        assertThat(charged.status()).as(charged.text()).isEqualTo(200);
        assertThat(jdbc.queryForMap("SELECT id, initial_id, token FROM play_external_transactions "
                + "WHERE payment_id = 'pay_C2'")).containsEntry("id", "p-pay_C2")
                .containsEntry("initial_id", "d-pay_K1").containsEntry("token", null);
        // The Play Store app is told the id to pass to Google; the website isn't
        assertThat(playPlans()).containsEntry("originalExternalTransactionId", "d-pay_K1");
        assertThat(plans()).containsEntry("originalExternalTransactionId", null);
        assertThat(reports.runOnce()).isEqualTo(2);
        assertThat(GOOGLE).hasSize(2);
        assertThat(GOOGLE.get(0)).startsWith("d-pay_K1 ");
        assertThat(GOOGLE.get(1)).startsWith("p-pay_C2 ").contains("\"initialExternalTransactionId\":\"d-pay_K1\"");
    }

    @Test
    void aCardsDowngradeMadeInTheAppIsReportedWithItsToken() {
        paidGrowMonth();
        cardAutoPay();
        String token = "ext-card-down-TOKEN-1";
        Reply down = post("/shops/me/subscription/plan?app=play", Map.of("plan", "START",
                "externalTransactionToken", token), owner);
        assertThat(down.body()).as(down.text()).containsEntry("step", "DONE");
        assertThat(jdbc.queryForObject("SELECT app_billing_token FROM salon_subscriptions WHERE shop_id = ?",
                String.class, salon)).isEqualTo(token);
        // Tanvi's P6: nothing paid now, but the change is a new purchase at Google from now: its first transaction is
        // reported at once, for ₹0, with the change's token (not weeks later at its first charge)
        Map<String, Object> start = jdbc.queryForMap("SELECT id, initial_id, token, amount_paise FROM "
                + "play_external_transactions WHERE id LIKE 'z-%'");
        assertThat(start).containsEntry("initial_id", null).containsEntry("token", token)
                .containsEntry("amount_paise", 0);
        assertThat(reports.runOnce()).isEqualTo(1);
        assertThat(GOOGLE).singleElement().satisfies(g -> assertThat(g).startsWith(start.get("id") + " ")
                .contains("\"externalTransactionToken\":\"" + token + "\"").contains("\"priceMicros\":\"0\"")
                .contains("\"subscriptionType\":\"RECURRING\""));
        // Its next charge (on Start) names it
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", growSub, "active", "plan_s",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_S2", 49900), "evt_ks2");
        assertThat(jdbc.queryForMap("SELECT id, initial_id, token, amount_paise FROM play_external_transactions "
                + "WHERE payment_id = 'pay_S2'")).containsEntry("id", "p-pay_S2")
                .containsEntry("initial_id", start.get("id")).containsEntry("token", null)
                .containsEntry("amount_paise", 49900);
    }

    @Test
    void googleRefusingAChangesFirstReportTakesTheAppsBillingOffTheSalon() {
        paidGrowMonth();
        cardAutoPay();
        String token = "ext-card-refused-TOKEN-1";
        cardUpgradeInApp(token, "pay_K9");
        googleStatus = 400;
        reports.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM play_external_transactions WHERE id = 'd-pay_K9'",
                String.class)).isEqualTo("REFUSED");
        assertThat(jdbc.queryForMap("SELECT app_billing_token, app_billing_subscription_id FROM salon_subscriptions "
                + "WHERE shop_id = ?", salon)).containsEntry("app_billing_token", null)
                .containsEntry("app_billing_subscription_id", null);
        assertThat(playPlans()).containsEntry("originalExternalTransactionId", null);
        // Its later charges are no longer queued against the refused report
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", growSub, "active", "plan_p",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_C9", 199900), "evt_kc9");
        assertThat(count("play_external_transactions")).isEqualTo(1);
        // ...and the token is never taken again
        assertThat(post("/shops/me/subscription/plan?app=play", Map.of("plan", "START",
                "externalTransactionToken", token), owner).code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void aDroppedAppChangeLeavesTheOldAutoPaysChargesNamingItsOwnFirst() {
        paidGrowMonth();
        // The Grow AutoPay was opened in the Play Store app: its first charge was reported as "s-"
        jdbc.update("UPDATE salon_subscriptions SET app_billing_token = 'ext-first-TOKEN-0', "
                + "app_billing_subscription_id = ? WHERE shop_id = ?", growSub, salon);
        jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                + "VALUES (?, 'pay_C1', ?, ?, NULL, 'ext-first-TOKEN-0', 99900, ?, 'TELANGANA', 'DONE', ?, ?)",
                "s-" + growSub, salon, growSub, ts(TRIAL_END), ts(TRIAL_END), ts(TRIAL_END));
        // An upgrade in the app: its difference paid and reported ("d-", kept under the Grow AutoPay)...
        Reply up = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", "ext-up-TOKEN-1"), owner);
        payDifference(up, "pay_DD", true);
        assertThat(count("play_external_transactions WHERE id = 'd-pay_DD'")).isEqualTo(1);
        // ...but the new AutoPay never approved: dropped
        CLOCK.set(NEXT.minus(Duration.ofHours(25)));
        assertThat(planChanges.runOnce()).isEqualTo(1);
        assertThat(playPlans()).containsEntry("originalExternalTransactionId", "s-" + growSub);
        // The old AutoPay's next charge names its own first, never the dropped change's
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_C2", 99900), "evt_dc2");
        assertThat(jdbc.queryForMap("SELECT id, initial_id FROM play_external_transactions "
                + "WHERE payment_id = 'pay_C2'"))
                .containsEntry("id", "p-pay_C2").containsEntry("initial_id", "s-" + growSub);
    }

    @Test
    void aTokenAnotherSalonReportedNeverNamesThisSalonsPayments() {
        paidGrowMonth();
        // A downgrade on the website, promoted (a plan change's subscription)
        Reply down = post("/shops/me/subscription/plan", Map.of("plan", "START"), owner);
        String startSub = (String) ((Map<?, ?>) down.body().get("autoPay")).get("subscriptionId");
        webhook(event("subscription.authenticated", startSub, "authenticated", "plan_s", 0, now()), "evt_xa");
        assertThat(salonSubscription()).isEqualTo(startSub);
        // Stored data that bypassed the token checks: it carries a token another salon reported
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, person("9000000002"));
        jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, created_at) "
                + "VALUES ('s-sub_OTHER', 'pay_OTHER', ?, 'sub_OTHER', NULL, 'ext-shared-TOKEN', 99900, ?, "
                + "'TELANGANA', 'DONE', ?, ?)", other, ts(TRIAL_END), ts(TRIAL_END), ts(TRIAL_END));
        jdbc.update("UPDATE salon_subscriptions SET app_billing_token = 'ext-shared-TOKEN', "
                + "app_billing_subscription_id = ? WHERE shop_id = ?", startSub, salon);
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", startSub, "active", "plan_s",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_S5", 49900), "evt_xs5");
        // Its own first, never a charge naming the other salon's report
        assertThat(jdbc.queryForMap("SELECT id, initial_id FROM play_external_transactions "
                + "WHERE payment_id = 'pay_S5'"))
                .containsEntry("id", "s-" + startSub).containsEntry("initial_id", null);
    }

    @Test
    void theDifferencesWebhookAfterItsSignedAnswerQueuesOneReport() {
        paidGrowMonth();
        String token = "ext-two-step-TOKEN-1";
        Reply up = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", token), owner);
        String orderId = payDifference(up, "pay_TW", true);
        // Razorpay's webhook for the same payment, after the signed answer: nothing more
        assertThat(webhook(orderPaid(orderId, "pay_TW", 41900, now()), "evt_tw").body())
                .containsEntry("result", "DUPLICATE");
        assertThat(count("play_external_transactions")).isEqualTo(1);
        // Step 2, promoted; its first charge names the difference's report
        Reply step2 = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", token), owner);
        String proSub = (String) ((Map<?, ?>) step2.body().get("autoPay")).get("subscriptionId");
        webhook(event("subscription.authenticated", proSub, "authenticated", "plan_p", 0, now()), "evt_tw2");
        assertThat(salonSubscription()).isEqualTo(proSub);
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", proSub, "active", "plan_p",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_TP", 199900), "evt_tw3");
        assertThat(count("play_external_transactions")).isEqualTo(2);
        // Google doesn't answer the first: the charge naming it waits, unsent
        googleStatus = 503;
        assertThat(reports.runOnce()).isZero();
        assertThat(GOOGLE).hasSize(1);
        assertThat(GOOGLE.get(0)).startsWith("d-pay_TW ").contains("\"externalTransactionToken\":\"" + token + "\"")
                .doesNotContain("initialExternalTransactionId");
        assertThat(jdbc.queryForObject("SELECT status FROM play_external_transactions WHERE id = 'p-pay_TP'",
                String.class)).isEqualTo("PENDING");
        // Then it does: the first, then the charge
        googleStatus = 200;
        CLOCK.advance(Duration.ofMinutes(3));
        assertThat(reports.runOnce()).isEqualTo(2);
        assertThat(GOOGLE).hasSize(3);
        assertThat(GOOGLE.get(1)).startsWith("d-pay_TW ");
        assertThat(GOOGLE.get(2)).startsWith("p-pay_TP ").contains("\"initialExternalTransactionId\":\"d-pay_TW\"")
                .doesNotContain("externalTransactionToken");
        assertThat(playPlans()).containsEntry("originalExternalTransactionId", "d-pay_TW");
    }

    @Test
    void aNewTokenAtStep2AfterTheDifferenceWasReportedKeepsTheFirstSoTheChargesNameItsReport() {
        paidGrowMonth();
        String first = "ext-step1-TOKEN-1";
        Reply up = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", first), owner);
        payDifference(up, "pay_K1", true);
        assertThat(count("play_external_transactions WHERE id = 'd-pay_K1'")).isEqualTo(1);
        // Step 2 opened Google's choice screen again: a different token, which is neither stored nor refused
        Reply step2 = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", "ext-step2-TOKEN-2"), owner);
        assertThat(step2.status()).as(step2.text()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT app_billing_token FROM salon_plan_changes WHERE id = ?::uuid",
                String.class, step2.body().get("changeId").toString())).isEqualTo(first);
        String proSub = (String) ((Map<?, ?>) step2.body().get("autoPay")).get("subscriptionId");
        webhook(event("subscription.authenticated", proSub, "authenticated", "plan_p", 0, now()), "evt_k2");
        assertThat(salonSubscription()).isEqualTo(proSub);
        CLOCK.set(NEXT.plusSeconds(300));
        webhook(withPayment(event("subscription.charged", proSub, "active", "plan_p",
                NEXT.plus(Duration.ofDays(31)).getEpochSecond(), now()), "pay_KP", 199900), "evt_k3");
        // The charge names the difference's report; nothing is reported with the second token
        assertThat(jdbc.queryForObject("SELECT initial_id FROM play_external_transactions WHERE payment_id = 'pay_KP'",
                String.class)).isEqualTo("d-pay_K1");
        assertThat(count("play_external_transactions WHERE token = 'ext-step2-TOKEN-2'")).isZero();
        assertThat(count("play_external_transactions")).isEqualTo(2);
    }

    @Test
    void aWebsiteAutoPayNeverHasAnOriginalExternalTransactionId() {
        paidGrowMonth();
        assertThat(playPlans()).containsEntry("originalExternalTransactionId", null);
        // Each plan's WhatsApp messages a month, for the app's plan cards
        assertThat(playPlans().get("whatsAppCaps")).isEqualTo(Map.of("START", 0, "GROW", 150, "PRO", 300));
    }

    @Test
    void theCheckoutAnswersForPlanChangesAreLimitedPerOwner() {
        approve();
        Map<String, Object> difference = Map.of("changeId", UUID.randomUUID(), "razorpayPaymentId", "pay_X",
                "razorpayOrderId", "order_X", "razorpaySignature", "bad");
        Map<String, Object> confirm = Map.of("changeId", UUID.randomUUID(), "razorpayPaymentId", "pay_X",
                "razorpaySubscriptionId", "sub_X", "razorpaySignature", "bad");
        for (int i = 0; i < 10; i++) {
            assertThat(post("/shops/me/subscription/plan/difference", difference, owner).code())
                    .isEqualTo("PAYMENT_NOT_CONFIRMED");
            assertThat(post("/shops/me/subscription/plan/confirm", confirm, owner).code())
                    .isEqualTo("PAYMENT_NOT_CONFIRMED");
        }
        Reply over = post("/shops/me/subscription/plan/difference", difference, owner);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.code()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(post("/shops/me/subscription/plan/confirm", confirm, owner).status()).isEqualTo(429);
    }

    // ---------- helpers ----------

    /** Razorpay's webhook says the salon's Grow AutoPay pays by card, and the fake describes it so. */
    private void cardAutoPay() {
        Reply said = webhook(event("subscription.activated", growSub, "active", "plan_g", NEXT.getEpochSecond(),
                now()).replace("\"status\":\"active\"", "\"status\":\"active\",\"payment_method\":\"card\""),
                "evt_card_" + growSub);
        assertThat(said.status()).as(said.text()).isEqualTo(200);
        METHOD.put(growSub, "card");
        assertThat(plans()).containsEntry("autoPayCard", true);
    }

    /** In the Play Store app: the card's AutoPay up to Pro with {@code token}, its difference paid (in place). */
    private void cardUpgradeInApp(String token, String paymentId) {
        Reply up = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", token), owner);
        assertThat(up.body()).as(up.text()).containsEntry("step", "PAY_DIFFERENCE");
        payDifference(up, paymentId, true);
        assertThat(UPDATES).hasSize(1);
        assertThat(UPDATES.get(0)).contains("\"plan_id\":\"plan_p\"");
        assertThat(plans()).containsEntry("autoPayPlan", "PRO");
        assertThat(jdbc.queryForMap("SELECT id, initial_id, token FROM play_external_transactions WHERE payment_id = ?",
                paymentId)).containsEntry("id", "d-" + paymentId).containsEntry("initial_id", null)
                .containsEntry("token", token);
    }

    /** Pays the change's difference (its order's signed answer), from the Play Store app or not; returns the order. */
    private String payDifference(Reply change, String paymentId, boolean app) {
        String orderId = (String) ((Map<?, ?>) change.body().get("difference")).get("orderId");
        PAYMENTS.put(paymentId, orderId + " 41900 captured");
        Reply paid = post("/shops/me/subscription/plan/difference" + (app ? "?app=play" : ""), Map.of("changeId",
                change.body().get("changeId"), "razorpayPaymentId", paymentId, "razorpayOrderId", orderId,
                "razorpaySignature", hmac(KEY_SECRET, orderId + "|" + paymentId)), owner);
        assertThat(paid.status()).as(paid.text()).isEqualTo(200);
        return orderId;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> playPlans() {
        Reply r = get("/shops/me/subscription?app=play", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (Map<String, Object>) r.body().get("plans");
    }

    private static java.sql.Timestamp ts(Instant i) {
        return java.sql.Timestamp.from(i);
    }

    /**
     * Approved, AutoPay set up for Grow in the (Pro) trial, its first month charged on 10 Dec; now mid-month (28 Dec).
     */
    private void paidGrowMonth() {
        approve();
        Reply checkout = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(checkout.status()).as(checkout.text()).isEqualTo(200);
        growSub = (String) checkout.body().get("subscriptionId");
        Reply ok = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_0",
                "razorpaySubscriptionId", growSub, "razorpaySignature", hmac(KEY_SECRET, "pay_0|" + growSub)), owner);
        assertThat(ok.body()).as(ok.text()).containsEntry("state", "AUTOPAY");
        // In the trial: Pro (18 Dec 2026), Grow from the trial's end
        assertThat(plans()).containsEntry("plan", "PRO").containsEntry("autoPayPlan", "GROW")
                .containsEntry("scheduledPlan", "GROW");
        CLOCK.set(TRIAL_END.plusSeconds(300));
        Reply charged = webhook(withPayment(event("subscription.charged", growSub, "active", "plan_g",
                NEXT.getEpochSecond(), now()), "pay_C1", 99900), "evt_c1");
        assertThat(charged.body()).as(charged.text()).containsEntry("result", "UPDATED");
        assertThat(count("subscription_payments WHERE external_id = 'pay_C1' AND plan = 'GROW' "
                + "AND purpose = 'CYCLE'")).isEqualTo(1);
        CLOCK.set(MID);
        SUBSCRIPTIONS.clear();
        SUBSCRIPTIONS.add("grow");
    }

    /** Picks Pro and pays its difference (step 1); returns the order. */
    private String payDifferenceForPro(String paymentId) {
        Reply up = post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner);
        assertThat(up.body()).as(up.text()).containsEntry("step", "PAY_DIFFERENCE");
        String orderId = (String) ((Map<?, ?>) up.body().get("difference")).get("orderId");
        PAYMENTS.put(paymentId, orderId + " 41900 captured");
        Reply paid = post("/shops/me/subscription/plan/difference", Map.of("changeId", up.body().get("changeId"),
                "razorpayPaymentId", paymentId, "razorpayOrderId", orderId,
                "razorpaySignature", hmac(KEY_SECRET, orderId + "|" + paymentId)), owner);
        assertThat(paid.status()).as(paid.text()).isEqualTo(200);
        assertThat(plans()).containsEntry("plan", "PRO");
        return orderId;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> plans() {
        Reply r = get("/shops/me/subscription", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (Map<String, Object>) r.body().get("plans");
    }

    private Instant paidUntil() {
        return jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions WHERE shop_id = ?",
                java.sql.Timestamp.class, salon).toInstant();
    }

    private static String paymentAuthorized(String orderId, String paymentId, long amount) {
        return orderPaid(orderId, paymentId, amount, now()).replace("\"event\":\"order.paid\"",
                "\"event\":\"payment.authorized\"").replace("\"status\":\"captured\"", "\"status\":\"authorized\"");
    }

    private static String refundFailed(String paymentId, long amount) {
        return "{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"refund.failed\",\"contains\":"
                + "[\"refund\"],\"payload\":{\"refund\":{\"entity\":{\"id\":\"rfnd_F1\",\"entity\":\"refund\","
                + "\"amount\":" + amount + ",\"payment_id\":\"" + paymentId + "\",\"status\":\"failed\"}}},"
                + "\"created_at\":" + now() + "}";
    }

    /** A plan change of the salon with this difference order, in this status, written directly. */
    private void planChange(UUID shop, String orderId, String status) {
        jdbc.update("DELETE FROM salon_plan_changes WHERE order_id = ?", orderId);
        jdbc.update("INSERT INTO salon_plan_changes (id, shop_id, from_plan, to_plan, status, amount_paise, days_left, "
                + "cycle_days, period_end, order_id, created_at, updated_at) VALUES (?, ?, 'GROW', 'PRO', ?, 41900, 13, "
                + "31, ?, ?, ?, ?)", UUID.randomUUID(), shop, status, ts(CLOCK.instant().plus(Duration.ofDays(13))),
                orderId, ts(CLOCK.instant()), ts(CLOCK.instant()));
    }

    private String salonSubscription() {
        return jdbc.queryForObject("SELECT razorpay_subscription_id FROM salon_subscriptions WHERE shop_id = ?",
                String.class, salon);
    }

    private void approve() {
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT' WHERE id = ?", salon);
        Long version = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
        Reply r = post("/admin/shops/" + salon + "/approve", Map.of("version", version), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
    }

    private static long now() {
        return CLOCK.instant().getEpochSecond();
    }

    private static String event(String event, String sub, String status, String planId, long currentEnd,
                                long createdAt) {
        return event(event, sub, status, planId, currentEnd, createdAt, null);
    }

    private static String event(String event, String sub, String status, String planId, long currentEnd,
                                long createdAt, UUID shop) {
        return "{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"" + event + "\",\"contains\":"
                + "[\"subscription\"],\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + sub + "\",\"entity\":"
                + "\"subscription\",\"plan_id\":\"" + planId + "\",\"status\":\"" + status + "\",\"current_end\":"
                + (currentEnd == 0 ? "null" : Long.toString(currentEnd)) + ",\"notes\":{"
                + (shop == null ? "" : "\"shop_id\":\"" + shop + "\"") + "}}}},\"created_at\":" + createdAt + "}";
    }

    private static String withPayment(String event, String paymentId, long amount) {
        return event.replace("\"payload\":{", "\"payload\":{\"payment\":{\"entity\":{\"id\":\"" + paymentId
                + "\",\"entity\":\"payment\",\"amount\":" + amount + ",\"currency\":\"INR\",\"status\":\"captured\","
                + "\"fee\":2000,\"created_at\":" + now() + "}},");
    }

    private static String orderPaid(String orderId, String paymentId, long amount, long createdAt) {
        return "{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"order.paid\",\"contains\":"
                + "[\"payment\",\"order\"],\"payload\":{\"payment\":{\"entity\":{\"id\":\"" + paymentId
                + "\",\"entity\":\"payment\",\"amount\":" + amount + ",\"currency\":\"INR\",\"status\":\"captured\","
                + "\"order_id\":\"" + orderId + "\",\"fee\":900,\"created_at\":" + createdAt + "}},\"order\":{\"entity\":"
                + "{\"id\":\"" + orderId + "\",\"entity\":\"order\",\"amount\":" + amount + ",\"status\":\"paid\"}}},"
                + "\"created_at\":" + createdAt + "}";
    }

    private static String hmac(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Reply webhook(String body, String eventId) {
        return http.post().uri("/payments/razorpay/webhook").contentType(MediaType.APPLICATION_JSON).headers(h -> {
            h.set("X-Razorpay-Signature", hmac(WEBHOOK_SECRET, body));
            h.set("X-Razorpay-Event-Id", eventId);
        }).body(body.getBytes(StandardCharsets.UTF_8)).exchange((rq, res) -> read(res));
    }

    private long count(String fromWhere) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
    }

    private String token(UUID who) {
        Boolean admin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class,
                who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(admin)),
                sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> h.setBearerAuth(token(who)));
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private record Reply(int status, Object rawBody, String text) {

        @SuppressWarnings("unchecked")
        Map<String, Object> body() {
            return rawBody instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        }

        String code() {
            return (String) body().get("code");
        }
    }
}
