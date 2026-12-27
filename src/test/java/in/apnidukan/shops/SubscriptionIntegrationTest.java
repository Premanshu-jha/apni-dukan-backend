package in.apnidukan.shops;

import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.shops.service.SubscriptionNoticeJob;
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
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.service.SubscriptionService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The salons' subscription end to end: real Postgres and Redis in Docker, the real sign-in tokens, a clock the test
 * moves by hand, and a local fake of Razorpay's API (nothing is sent to Razorpay). A lapsed salon is hidden
 * and takes no new bookings (always: no switch).
 *
 * "Now" starts at Tuesday 10 Nov 2026, 10:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SubscriptionIntegrationTest.Fakes.class})
class SubscriptionIntegrationTest {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    static final Instant TUESDAY_10_00 = Instant.parse("2026-11-10T04:30:00Z");
    static final TestClock CLOCK = new TestClock(TUESDAY_10_00);
    static final String KEY_SECRET = "test-key-secret";
    static final String WEBHOOK_SECRET = "test-webhook-secret";

    /** The fake Razorpay: each POST /v1/subscriptions it got (its body), and how it answers. */
    static final List<String> RAZORPAY_BODIES = new CopyOnWriteArrayList<>();
    static final List<String> RAZORPAY_AUTH = new CopyOnWriteArrayList<>();
    /** The subscriptions the fake Razorpay was asked to cancel, and how it answers that. */
    static final List<String> CANCELLED = new CopyOnWriteArrayList<>();
    static volatile int cancelStatus = 200;
    static final AtomicInteger NEXT_SUB = new AtomicInteger();
    static volatile int razorpayStatus = 200;
    static volatile long razorpayDelayMs = 0;
    /** What GET /v1/subscriptions/{id}, GET /v1/invoices and GET /v1/payments/{id} answer (a super admin's check). */
    static volatile String subscriptionEntity = "{}";
    static volatile String invoices = "{\"items\":[]}";
    static final Map<String, String> PAYMENTS = new java.util.concurrent.ConcurrentHashMap<>();
    /** GET /v1/payments/{id}/refunds per payment (none: no refunds), and the body of a cancel that isn't 200. */
    static final Map<String, String> REFUNDS = new java.util.concurrent.ConcurrentHashMap<>();
    static volatile String cancelBody = "{\"error\":{\"code\":\"SERVER_ERROR\"}}";
    /** Razorpay not answering a payment's refunds list (J4's backstop): tests reset it. */
    static volatile boolean refundsDown;
    /** Subscriptions Razorpay doesn't know (made with other keys), how long it takes for each read, and what happens meanwhile (once). */
    static final java.util.Set<String> UNKNOWN = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static volatile long readDelayMs;
    static final java.util.concurrent.atomic.AtomicReference<Runnable> MEANWHILE = new java.util.concurrent.atomic.AtomicReference<>();
    static final AtomicInteger READS = new AtomicInteger();

    /** False: Razorpay doesn't know this one (answered). */
    private static boolean read(com.sun.net.httpserver.HttpExchange exchange, String subscription) throws IOException {
        READS.incrementAndGet();
        Runnable meanwhile = MEANWHILE.getAndSet(null);
        if (meanwhile != null) {
            meanwhile.run();
        }
        if (readDelayMs > 0) {
            quietFor(Duration.ofMillis(readDelayMs));
        }
        if (UNKNOWN.contains(subscription)) {
            answer(exchange, 400, "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"The id provided does not exist\"}}");
            return false;
        }
        return true;
    }

    private static final HttpServer RAZORPAY = fakeRazorpay();

    private static HttpServer fakeRazorpay() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.createContext("/v1/subscriptions", exchange -> {
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/cancel") && UNKNOWN.contains(path.split("/")[3])) {
                    answer(exchange, 400, "{\"error\":{\"description\":\"The id provided does not exist\"}}");
                    return;
                }
                if (path.endsWith("/cancel")) {
                    if (cancelStatus == 200) {
                        CANCELLED.add(path.split("/")[3]);
                    }
                    answer(exchange, cancelStatus, cancelStatus == 200 ? "{}" : cancelBody);
                    return;
                }
                if ("GET".equals(exchange.getRequestMethod())) {
                    if (read(exchange, path.split("/")[3])) {
                        answer(exchange, 200, subscriptionEntity);
                    }
                    return;
                }
                RAZORPAY_BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                RAZORPAY_AUTH.add(exchange.getRequestHeaders().getFirst("Authorization"));
                try {
                    Thread.sleep(razorpayDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] out = (razorpayStatus == 200
                        ? "{\"id\":\"sub_TEST" + NEXT_SUB.incrementAndGet() + "\",\"entity\":\"subscription\","
                                + "\"status\":\"created\",\"short_url\":\"https://rzp.io/x\"}"
                        : "{\"error\":{\"code\":\"SERVER_ERROR\"}}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(razorpayStatus, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
            });
            server.createContext("/v1/invoices", exchange -> {
                String said = invoices;   // as Razorpay had it when it was asked
                if (read(exchange, exchange.getRequestURI().getQuery().replaceAll(".*subscription_id=([^&]*).*", "$1"))) {
                    answer(exchange, 200, said);
                }
            });
            server.createContext("/v1/payments", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String id = path.split("/")[3];
                if (path.endsWith("/refunds")) {
                    if (refundsDown) {
                        answer(exchange, 503, "{\"error\":{\"code\":\"SERVER_ERROR\"}}");
                        return;
                    }
                    answer(exchange, 200, REFUNDS.getOrDefault(id, "{\"items\":[]}"));
                    return;
                }
                if (path.endsWith("/refund")) {
                    answer(exchange, 503, "{\"error\":{\"code\":\"SERVER_ERROR\"}}");   // refunds wait in these tests
                    return;
                }
                String body = PAYMENTS.get(id);
                answer(exchange, body == null ? 404 : 200, body == null ? "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\"}}"
                        : body);
            });
            // The three plans' Razorpay plans, as PlanCheck reads them before selling on one
            server.createContext("/v1/plans", exchange -> {
                exchange.getRequestBody().readAllBytes();
                String id = exchange.getRequestURI().getPath().split("/")[3];
                long amount = switch (id) {
                    case "plan_s" -> 49900;
                    case "plan_g" -> 99900;
                    case "plan_p" -> 199900;
                    default -> 0;
                };
                byte[] out = ("{\"id\":\"" + id + "\",\"period\":\"monthly\",\"interval\":1,\"item\":{\"amount\":"
                        + amount + ",\"currency\":\"INR\"}}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(amount == 0 ? 400 : 200, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void answer(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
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
        registry.add("app.razorpay.plan-id-start", () -> "plan_s");
        registry.add("app.razorpay.plan-id-grow", () -> "plan_g");
        registry.add("app.razorpay.plan-id-pro", () -> "plan_p");
        registry.add("app.razorpay.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("app.razorpay.endpoint", () -> "http://127.0.0.1:" + RAZORPAY.getAddress().getPort());
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired SubscriptionNoticeJob notices;
    @Autowired SubscriptionService subscriptions;
    @Autowired in.apnidukan.common.context.OnlineBookings onlineBookings;
    @Autowired SubscriptionStore subscriptionStore;
    @Autowired in.apnidukan.shops.service.PlanChanges planChanges;
    @Autowired PlatformTransactionManager transactionManager;

    RestClient http;
    UUID boss;
    UUID owner;
    UUID helper;
    UUID customer;
    UUID salon;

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
        CLOCK.set(TUESDAY_10_00);
        RAZORPAY_BODIES.clear();
        RAZORPAY_AUTH.clear();
        CANCELLED.clear();
        cancelStatus = 200;
        razorpayStatus = 200;
        razorpayDelayMs = 0;
        subscriptionEntity = "{}";
        invoices = "{\"items\":[]}";
        PAYMENTS.clear();
        REFUNDS.clear();
        refundsDown = false;
        UNKNOWN.clear();
        readDelayMs = 0;
        MEANWHILE.set(null);
        READS.set(0);
        cancelBody = "{\"error\":{\"code\":\"SERVER_ERROR\"}}";
        boss = person("9000000009");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem' WHERE id = ?", boss);
        owner = person("9000000001");
        helper = person("9000000002");
        customer = person("9000000101");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        TestData.member(jdbc, salon, helper, "HELPER");
    }

    // ---------- the trial ----------

    @Test
    void checkoutsAreTenAnHourPerSalonATapWhileOneOpensIsntCountedAndStopsHaveTheirOwnSixtyAnHour() {
        // Nikhil's F1 with Neha's R2: a script looping checkout, stop, checkout can't spend Clozest's Razorpay quota
        // (the checkouts bound it), and the owner can always stop AutoPay
        approve();
        // Taps while another opens the payment screen (409 PAYMENT_STARTING): answered, never counted
        jdbc.update("UPDATE salon_subscriptions SET creating_since = ? WHERE shop_id = ?",
                java.sql.Timestamp.from(CLOCK.instant()), salon);
        for (int i = 0; i < 3; i++) {
            assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).code())
                    .isEqualTo("PAYMENT_STARTING");
        }
        jdbc.update("UPDATE salon_subscriptions SET creating_since = NULL WHERE shop_id = ?", salon);
        Reply first = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        Reply tap = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        assertThat(tap.status()).as(tap.text()).isEqualTo(200);
        assertThat(tap.body().get("subscriptionId")).as("a double tap: the same checkout")
                .isEqualTo(first.body().get("subscriptionId"));
        // The loop: each stop cancels what the checkout before it made; checkouts 3 to 10 still go
        for (int i = 2; i < 10; i++) {
            Reply stop = post("/shops/me/subscription/stop-autopay", null, owner);
            assertThat(stop.status()).as(i + ": " + stop.text()).isEqualTo(200);
            Reply again = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
            assertThat(again.status()).as(i + ": " + again.text()).isEqualTo(200);
        }
        // The 11th checkout in the hour: 429 with Retry-After, nothing asked of Razorpay
        int made = RAZORPAY_BODIES.size();
        Reply eleventh = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(eleventh.status()).isEqualTo(429);
        assertThat(eleventh.code()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(Integer.parseInt(eleventh.retryAfter())).isBetween(1, 3600);
        assertThat(RAZORPAY_BODIES).hasSize(made);
        // ...and stopping still goes through, on its own counter (Imran's F8: 60 an hour; 8 used above)
        for (int i = 0; i < 52; i++) {
            Reply stop = post("/shops/me/subscription/stop-autopay", null, owner);
            assertThat(stop.status()).as(i + ": " + stop.text()).isEqualTo(200);
        }
        // The 61st stop in the hour: 429 with Retry-After (a script can't keep the salon's row lock busy)
        Reply sixtyFirst = post("/shops/me/subscription/stop-autopay", null, owner);
        assertThat(sixtyFirst.status()).isEqualTo(429);
        assertThat(sixtyFirst.code()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(Integer.parseInt(sixtyFirst.retryAfter())).isBetween(1, 3600);
    }

    @Test
    void aGooglePlayRowWithNoEndIsNotRenewingInSqlAsInJavaSoItsRemindersStillGo() {
        // Siddharth's F5: AUTOPAY_RUNNING's Play branch is never NULL (NOT NULL would drop the salon)
        approve();
        Instant now = CLOCK.instant();
        Instant ends = now.plus(Duration.ofDays(2));
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, bookable_until = ?, play_purchase_token = "
                + "'tok-f5', play_auto_renewing = true, play_expires_at = NULL WHERE shop_id = ?",
                java.sql.Timestamp.from(ends), java.sql.Timestamp.from(SubscriptionStore.bookableAfter(ends)), salon);
        SubscriptionStore.Row row = subscriptionStore.find(salon).orElseThrow();
        assertThat(row.playRenewing(now)).isFalse();
        assertThat(row.autoPayOn(now)).isFalse();
        assertThat(subscriptionStore.dueForNotice(now, Duration.ofDays(3), 10)).extracting(SubscriptionStore.Row::shopId)
                .contains(salon);
        // With an end ahead: renewing in both, no reminder
        jdbc.update("UPDATE salon_subscriptions SET play_expires_at = ? WHERE shop_id = ?",
                java.sql.Timestamp.from(now.plus(Duration.ofDays(20))), salon);
        assertThat(subscriptionStore.find(salon).orElseThrow().playRenewing(now)).isTrue();
        assertThat(subscriptionStore.dueForNotice(now, Duration.ofDays(3), 10)).extracting(SubscriptionStore.Row::shopId)
                .doesNotContain(salon);
    }

    @Test
    void theFirstApprovalStartsA30DayTrialAndApprovingAgainLaterKeepsIt() {
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "NONE");
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).code()).isEqualTo("SUBSCRIPTION_NOT_STARTED");

        approve();
        Reply mine = get("/shops/me/subscription", owner);
        assertThat(mine.body()).containsEntry("state", "TRIAL").containsEntry("pricePerMonth", 999)
                .containsEntry("canPay", true).containsEntry("enforced", true).containsEntry("testMode", true);
        assertThat(Instant.parse((String) mine.body().get("trialEndsAt"))).isEqualTo(TUESDAY_10_00.plus(Duration.ofDays(30)));
        // Trial ends Thu 10 Dec 10:00; hidden from midnight ending Sun 13 Dec, India time: "pay by 13 Dec" holds all day
        assertThat(Instant.parse((String) mine.body().get("hiddenFrom"))).isEqualTo(HIDDEN);
        assertThat(HIDDEN).isEqualTo(LocalDate.of(2026, 12, 14).atStartOfDay(INDIA).toInstant());
        assertThat(count("notification_jobs WHERE type = 'SHOP_APPROVED' AND body LIKE "
                + "'%Your free trial, with everything in Clozest Pro, runs until 10 Dec 2026. "
                + "Before then, pick your plan in Subscription: Clozest Start ₹499, Clozest Grow ₹999 or Clozest Pro ₹1,999 a month. Nothing to pay "
                + "now.%'"))
                .isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SHOP_APPROVED' AND title = 'Your salon is live'")).isEqualTo(1);

        // Suspended and approved again ten days on: the trial isn't given again
        CLOCK.advance(Duration.ofDays(10));
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT' WHERE id = ?", salon);
        assertThat(post("/admin/shops/" + salon + "/approve", Map.of("version", version()), boss).status())
                .isEqualTo(200);
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("trialEndsAt")))
                .isEqualTo(TUESDAY_10_00.plus(Duration.ofDays(30)));
        // ...and its message doesn't say a trial started
        assertThat(count("notification_jobs WHERE type = 'SHOP_APPROVED' AND body LIKE '%free trial%'")).isEqualTo(1);
    }

    @Test
    void thePlansAreAlwaysOnTheTrialIsProAndThePlanPickedIsTheOneSold() {
        approve();
        Reply mine = get("/shops/me/subscription?app=play", owner);
        assertThat(mine.body()).containsEntry("pricePerMonth", 999);
        @SuppressWarnings("unchecked")
        Map<String, Object> plans = (Map<String, Object>) mine.body().get("plans");
        assertThat(plans).containsEntry("plan", "PRO").containsEntry("trialPlan", "PRO")
                .containsEntry("whatsAppCap", 0);
        @SuppressWarnings("unchecked")
        Map<String, Object> prices = (Map<String, Object>) plans.get("prices");
        assertThat(prices).containsEntry("START", 499).containsEntry("GROW", 999).containsEntry("PRO", 1999);
        // The owner opened the Play Store app: remembered (it keeps Grow, the default, through the grace)
        assertThat(count("salon_subscriptions WHERE play_app_seen_at IS NOT NULL")).isEqualTo(1);
        // The plan the owner picks is the one sold, never a single price of before
        Reply r = post("/shops/me/subscription/checkout", Map.of("plan", "PRO"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat((String) r.body().get("description")).contains("Clozest Pro: ₹1999 a month");
        assertThat(RAZORPAY_BODIES.get(0)).contains("\"plan_id\":\"plan_p\"");
        assertThat(count("salon_subscriptions WHERE plan = 'PRO'")).isEqualTo(1);
    }

    @Test
    void everyoneInTheSalonSeesItOnlyTheOwnerPays() {
        approve();
        assertThat(get("/shops/me/subscription", helper).body()).containsEntry("state", "TRIAL")
                .containsEntry("canPay", false);
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), helper).code()).isEqualTo("OWNER_ONLY");
        assertThat(get("/shops/me/subscription", customer).code()).isEqualTo("NO_SHOP");
        assertThat(RAZORPAY_BODIES).isEmpty();
    }

    // ---------- paying ----------

    @Test
    void aCheckoutThatNamesNoPlanIsRefusedUntilOneIsPickedNeverSoldOnGrowByDefault() {
        // Pooja's M6: an older app sends no plan, and the salon never picked one
        approve();
        Reply none = post("/shops/me/subscription/checkout", null, owner);
        assertThat(none.status()).as(none.text()).isEqualTo(409);
        assertThat(none.code()).isEqualTo("PLAN_NEEDED");
        assertThat(none.text()).contains("Update the app to pick your plan");
        assertThat(post("/shops/me/subscription/checkout", Map.of(), owner).code()).isEqualTo("PLAN_NEEDED");
        assertThat(RAZORPAY_BODIES).as("nothing made at Razorpay").isEmpty();
        assertThat(count("salon_subscriptions WHERE razorpay_subscription_id IS NOT NULL OR plan IS NOT NULL"))
                .isZero();
        // Picked once: a tap again without the plan reopens that pick (Start here, never Grow)
        Reply start = post("/shops/me/subscription/checkout", Map.of("plan", "START"), owner);
        assertThat(start.status()).as(start.text()).isEqualTo(200);
        Reply again = post("/shops/me/subscription/checkout", null, owner);
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(again.body().get("subscriptionId")).isEqualTo(start.body().get("subscriptionId"));
        assertThat(RAZORPAY_BODIES).hasSize(1);
        assertThat(RAZORPAY_BODIES.get(0)).contains("\"plan_id\":\"plan_s\"");
    }

    @Test
    void checkoutMakesOneSubscriptionChargedFromTheTrialsEndAndATapAgainGetsTheSameOne() {
        approve();
        Reply first = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        assertThat(first.body()).containsEntry("keyId", "rzp_test_abc").containsEntry("subscriptionId", "sub_TEST"
                + NEXT_SUB.get()).containsEntry("name", "Clozest").containsEntry("themeColor", "#0A1F44")
                .containsEntry("testMode", true);
        assertThat((String) first.body().get("description")).contains("Clozest Grow: ₹999 a month")
                .contains("10 Dec 2026");
        assertThat(((Map<?, ?>) first.body().get("prefill")).get("contact")).isEqualTo("9000000001");
        assertThat(RAZORPAY_BODIES).hasSize(1);
        assertThat(RAZORPAY_BODIES.get(0)).contains("\"plan_id\":\"plan_g\"")
                .contains("\"start_at\":" + TUESDAY_10_00.plus(Duration.ofDays(30)).getEpochSecond())
                .contains("\"shop_id\":\"" + salon + "\"").contains("\"customer_notify\":0");
        assertThat(RAZORPAY_AUTH.get(0)).isEqualTo("Basic " + java.util.Base64.getEncoder()
                .encodeToString(("rzp_test_abc:" + KEY_SECRET).getBytes(StandardCharsets.UTF_8)));

        // Closed the checkout and tapped Pay again a few minutes later: the same subscription, Razorpay not asked
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId"))
                .isEqualTo(first.body().get("subscriptionId"));
        assertThat(RAZORPAY_BODIES).hasSize(1);

        // Over an hour later: a new one, the unfinished one cancelled at Razorpay first (it can't be approved later)
        CLOCK.advance(Duration.ofHours(2));
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId"))
                .isNotEqualTo(first.body().get("subscriptionId"));
        assertThat(RAZORPAY_BODIES).hasSize(2);
        assertThat(CANCELLED).containsExactly((String) first.body().get("subscriptionId"));
        assertThat(count("razorpay_cancellations WHERE confirmed_at IS NULL")).as("none left to make").isZero();
    }

    @Test
    void afterTheTrialTheFirstMonthIsChargedAtOnce() {
        approve();
        CLOCK.advance(Duration.ofDays(31));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "GRACE");
        Reply r = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body().get("firstChargeAt")).isNull();
        assertThat((String) r.body().get("description")).contains("first payment today");
        assertThat(RAZORPAY_BODIES.get(0)).doesNotContain("start_at");
        // Approved now: AutoPay on (not "overdue" for the trial that ended days ago), and no reminder goes out
        String sub = (String) r.body().get("subscriptionId");
        Reply ok = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_1",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_1|" + sub)), owner);
        assertThat(ok.body()).as(ok.text()).containsEntry("state", "AUTOPAY").containsEntry("autoPayFailed", false);
        assertThat(notices.runOnce()).isZero();
    }

    @Test
    void twoTapsAtOnceAskRazorpayOnce() throws Exception {
        approve();
        razorpayDelayMs = 700;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Reply>> replies = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            replies.add(pool.submit(() -> {
                go.await();
                return post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
            }));
        }
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Reply> f : replies) {
            Reply r = f.get(10, TimeUnit.SECONDS);
            statuses.add(r.status());
            if (r.status() == 409) {
                assertThat(r.code()).isEqualTo("PAYMENT_STARTING");
            }
        }
        pool.shutdown();
        assertThat(statuses).contains(200);
        assertThat(RAZORPAY_BODIES).hasSize(1);
        assertThat(count("salon_subscriptions WHERE razorpay_subscription_id IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void razorpayDownLetsTheNextTapTryAgainAtOnce() {
        approve();
        razorpayStatus = 500;
        Reply down = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(down.status()).isEqualTo(503);
        assertThat(down.code()).isEqualTo("PAYMENTS_UNAVAILABLE");
        assertThat(down.retryAfter()).isEqualTo("30");
        razorpayStatus = 200;
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).status()).isEqualTo(200);
    }

    @Test
    void theCheckoutsSignedAnswerTurnsAutoPayOnAndAForgedOneIsRefused() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        Reply forged = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_1",
                "razorpaySubscriptionId", sub, "razorpaySignature", "00ff"), owner);
        assertThat(forged.code()).isEqualTo("PAYMENT_NOT_CONFIRMED");
        Reply other = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_1",
                "razorpaySubscriptionId", "sub_SOMEONE_ELSE",
                "razorpaySignature", hmac(KEY_SECRET, "pay_1|sub_SOMEONE_ELSE")), owner);
        assertThat(other.code()).isEqualTo("PAYMENT_NOT_CONFIRMED");

        Reply ok = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_1",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_1|" + sub)), owner);
        assertThat(ok.status()).as(ok.text()).isEqualTo(200);
        assertThat(ok.body()).containsEntry("state", "AUTOPAY").containsEntry("canPay", false);
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).code()).isEqualTo("ALREADY_SUBSCRIBED");
    }

    // ---------- webhooks ----------

    @Test
    void webhooksAreCheckedHandledOnceAndNeverGoBack() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();

        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        assertThat(webhook(authenticated, "wrong", "evt_1").status()).isEqualTo(403);
        assertThat(webhook(authenticated, null, "evt_1").status()).isEqualTo(403);
        assertThat(webhook(authenticated, sign(authenticated), "evt_1").body()).containsEntry("result", "UPDATED");
        assertThat(webhook(authenticated, sign(authenticated), "evt_1").body()).containsEntry("result", "DUPLICATE");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "AUTOPAY");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_AUTOPAY' AND user_id = '" + owner + "'"))
                .isPositive();

        // The first month charged at the trial's end, paid for a month after it
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        String charged = event("subscription.charged", sub, "active", paidTo, t + 100);
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())", salon,
                java.sql.Timestamp.from(TUESDAY_10_00.plus(Duration.ofDays(400))), owner);
        assertThat(webhook(charged, sign(charged), "evt_2").body()).containsEntry("result", "UPDATED");
        assertThat(jdbc.queryForObject("SELECT max(body) FROM notification_jobs WHERE type = 'SUBSCRIPTION_PAID'", String.class))
                .as("paying doesn't end his own pause").contains("Paid up to").contains("Start them again").doesNotContain("can find and book it");
        jdbc.update("DELETE FROM salon_pauses");
        Map<String, Object> mine = get("/shops/me/subscription", owner).body();
        assertThat(Instant.parse((String) mine.get("paidUntil"))).isEqualTo(Instant.ofEpochSecond(paidTo));
        assertThat(Instant.parse((String) mine.get("hiddenFrom")))
                .isEqualTo(SubscriptionStore.bookableAfter(Instant.ofEpochSecond(paidTo)));
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(1);
        // The same charge sent again under another event id: nothing moves, nobody is told twice
        assertThat(webhook(charged, sign(charged), "evt_2b").body()).containsEntry("result", "UPDATED");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(1);

        // An older event arriving late (authenticated, before the charge) doesn't undo ACTIVE
        String late = event("subscription.authenticated", sub, "authenticated", 0, t + 50);
        assertThat(webhook(late, sign(late), "evt_3").body()).containsEntry("result", "OLD");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("razorpayStatus", "ACTIVE");
        // An older charge's period doesn't move paid_until back
        String oldCharge = event("subscription.charged", sub, "active", paidTo - 86_400 * 30, t + 20);
        webhook(oldCharge, sign(oldCharge), "evt_4");
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("paidUntil")))
                .isEqualTo(Instant.ofEpochSecond(paidTo));

        // AutoPay stopped: the owner is told, and can pay again
        String halted = event("subscription.halted", sub, "halted", paidTo, t + 200);
        assertThat(webhook(halted, sign(halted), "evt_5").body()).containsEntry("result", "UPDATED");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "PAID")
                .containsEntry("canPay", true);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_STOPPED'")).isPositive();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_STOPPED' AND body LIKE 'AutoPay for your salon "
                + "has stopped. Your salon stays on Clozest until %; open Clozest to pay and keep taking online "
                + "bookings.'")).isPositive();

        // A subscription no salon has: answered, changes nothing
        String stranger = event("subscription.charged", "sub_NOBODY", "active", paidTo, t + 300);
        assertThat(webhook(stranger, sign(stranger), "evt_6").body()).containsEntry("result", "UNKNOWN");
        // A charge on a subscription the salon replaced meanwhile still counts for it (its notes name the salon)
        long later = paidTo + 86_400L * 30;
        String replaced = event("subscription.charged", "sub_REPLACED", "active", later, t + 400, salon);
        assertThat(webhook(replaced, sign(replaced), "evt_8").body()).containsEntry("result", "CREDITED");
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("paidUntil")))
                .isEqualTo(Instant.ofEpochSecond(later));
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(2);
        // ...and, still live at Razorpay while no salon has it, it is cancelled so it can't keep charging
        assertThat(CANCELLED).contains("sub_REPLACED");
        // Not about a subscription: ignored
        String payment = "{\"event\":\"payment.captured\",\"payload\":{},\"created_at\":" + t + "}";
        assertThat(webhook(payment, sign(payment), "evt_7").body()).containsEntry("result", "IGNORED");
    }

    // ---------- super admins' payment tools (D5, D6, D7) ----------

    @Test
    void aSuperAdminChecksAPaymentAgainAndAChargeWhoseWebhookWasLostIsApplied() {
        assertThat(post("/admin/shops/" + salon + "/subscription/check-payment", null, boss).code())
                .isEqualTo("SUBSCRIPTION_NOT_STARTED");
        approve();
        assertThat(post("/admin/shops/" + salon + "/subscription/check-payment", null, boss).code())
                .isEqualTo("NO_AUTOPAY");
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        assertThat(webhook(authenticated, sign(authenticated), "evt_c1").body()).containsEntry("result", "UPDATED");
        // Razorpay charged the first month (Grow's ₹999), but its webhook never came: paid until is still not set.
        // The subscription is on Pro's plan now (changed since): the charge is still Grow's (L2: by its amount)
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        subscriptionEntity = "{\"id\":\"" + sub + "\",\"entity\":\"subscription\",\"plan_id\":\"plan_p\","
                + "\"status\":\"active\",\"current_end\":" + paidTo + ",\"notes\":{}}";
        invoices = "{\"items\":[{\"id\":\"inv_1\",\"status\":\"paid\",\"payment_id\":\"pay_LOST\","
                + "\"billing_start\":" + (paidTo - 86_400L * 30) + ",\"billing_end\":" + paidTo + "},"
                + "{\"id\":\"inv_2\",\"status\":\"issued\",\"payment_id\":null,\"billing_end\":" + (paidTo + 86_400L * 30)
                + "}]}";
        PAYMENTS.put("pay_LOST", "{\"id\":\"pay_LOST\",\"entity\":\"payment\",\"amount\":99900,\"currency\":\"INR\","
                + "\"status\":\"captured\",\"fee\":1180,\"tax\":180,\"created_at\":" + (t + 90) + "}");
        // Only a super admin: a field agent is refused, someone off the team doesn't see the page
        UUID agent = person("9000000010");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(post("/admin/shops/" + salon + "/subscription/check-payment", null, agent).code())
                .isEqualTo("SUPER_ADMIN_ONLY");
        assertThat(post("/admin/shops/" + salon + "/subscription/check-payment", null, owner).status())
                .isIn(403, 404);

        Reply r = post("/admin/shops/" + salon + "/subscription/check-payment", null, boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("paidInvoices", 1);
        assertThat((List<?>) r.body().get("applied")).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> applied = (Map<String, Object>) ((List<?>) r.body().get("applied")).get(0);
        assertThat(applied).containsEntry("paymentId", "pay_LOST").containsEntry("result", "CREDITED");
        assertThat(Instant.parse((String) applied.get("periodEnd"))).isEqualTo(Instant.ofEpochSecond(paidTo));
        @SuppressWarnings("unchecked")
        Map<String, Object> view = (Map<String, Object>) r.body().get("subscription");
        assertThat(Instant.parse((String) view.get("paidUntil"))).isEqualTo(Instant.ofEpochSecond(paidTo));
        // As the webhook would have: the owner is told once, the payment is in the ledger once
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(1);
        assertThat(count("subscription_payments WHERE external_id = 'pay_LOST'")).isEqualTo(1);
        assertThat(count("subscription_payments WHERE external_id = 'pay_LOST' AND plan = 'GROW'"))
                .as("the plan the amount paid for, not the subscription's of now").isEqualTo(1);
        assertThat(count("shop_events WHERE event = 'NOTE' AND note LIKE 'Payment checked again%pay_LOST: CREDITED%'"))
                .isEqualTo(1);

        // Checked again: nothing missed, nothing moves; the webhook arriving late changes nothing either
        Reply again = post("/admin/shops/" + salon + "/subscription/check-payment", null, boss);
        assertThat(again.body()).containsEntry("paidInvoices", 1);
        assertThat((List<?>) again.body().get("applied")).isEmpty();
        String late = withPayment(event("subscription.charged", sub, "active", paidTo, t + 100), "pay_LOST", 99_900,
                1_180, t + 90);
        webhook(late, sign(late), "evt_c2");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(1);
        assertThat(count("subscription_payments WHERE external_id = 'pay_LOST'")).isEqualTo(1);
        // Razorpay down: 503, nothing applied
        invoices = "not json";
        assertThat(post("/admin/shops/" + salon + "/subscription/check-payment", null, boss).status()).isEqualTo(503);
    }

    @Test
    void aSuperAdminStopsAutoPayWithAReasonOnTheTimelineAndRazorpayIsAskedToCancel() {
        assertThat(post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss)
                .code()).isEqualTo("SUBSCRIPTION_NOT_STARTED");
        approve();
        assertThat(post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss)
                .code()).isEqualTo("NO_AUTOPAY");
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_s1");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "AUTOPAY");

        Reply bad = post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "no"), boss);
        assertThat(bad.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(bad.text()).contains("reason");
        assertThat(post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of(), boss).code())
                .isEqualTo("VALIDATION_FAILED");
        UUID agent = person("9000000010");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"),
                agent).code()).isEqualTo("SUPER_ADMIN_ONLY");
        assertThat(CANCELLED).isEmpty();

        Reply r = post("/admin/shops/" + salon + "/subscription/stop-autopay",
                Map.of("reason", "Owner asked on the phone, closing for Diwali"), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body().get("state")).isNotEqualTo("AUTOPAY");
        assertThat(CANCELLED).containsExactly(sub);
        assertThat(get("/shops/me/subscription", owner).body().get("state")).isNotEqualTo("AUTOPAY");
        assertThat(count("shop_events WHERE event = 'NOTE' AND note = 'AutoPay stopped by a super admin: Owner asked "
                + "on the phone, closing for Diwali'")).isEqualTo(1);
        // Deepak's 4: the owner is told in the app, who stopped it and until when the salon stays on
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_STOPPED_CLOZEST' AND user_id = '" + owner
                + "' AND body LIKE 'Clozest support stopped your salon''s AutoPay, so nothing more is charged. "
                + "Your salon stays on Clozest until 13 Dec 2026;%'")).as("all of the last day customers find it").isEqualTo(1);
        // Nothing left to stop
        assertThat(post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss)
                .code()).isEqualTo("NO_AUTOPAY");
    }

    @Test
    void refundsThatDontGoThroughAreListedCountedForTheAlertAndSettledByHand() {
        approve();
        Instant now = TUESDAY_10_00;
        // Razorpay failed one; one tried 3 times; one tried once (still going: not listed); one refunded already
        refundDue("pay_FAILED", 99_900, "SAME_MONTH", 1, 1, now.minus(Duration.ofHours(3)), null);
        refundDue("pay_TRIED", 50_000, "LATE_DIFFERENCE", 3, 0, now.minus(Duration.ofHours(2)), null);
        refundDue("pay_ONCE", 50_000, "LATE_DIFFERENCE", 1, 0, now.minus(Duration.ofHours(1)), null);
        refundDue("pay_DONE", 50_000, "SAME_MONTH", 4, 2, now.minus(Duration.ofHours(4)), now);

        Reply list = get("/admin/subscriptions/refunds/failing", boss);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        assertThat(list.rawBody()).isInstanceOf(List.class);
        List<?> items = (List<?>) list.rawBody();
        assertThat(items).hasSize(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) items.get(0);
        assertThat(first).containsEntry("paymentId", "pay_TRIED").containsEntry("shopId", salon.toString())
                .containsEntry("amountPaise", 50_000).containsEntry("reason", "LATE_DIFFERENCE")
                .containsEntry("attempts", 3).containsEntry("failures", 0).containsKeys("shopName", "createdAt",
                        "lastTriedAt");
        @SuppressWarnings("unchecked")
        Map<String, Object> second = (Map<String, Object>) items.get(1);
        assertThat(second).containsEntry("paymentId", "pay_FAILED").containsEntry("failures", 1);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("failingRefunds", 2);
        UUID agent = person("9000000010");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(get("/admin/subscriptions/refunds/failing", agent).code()).isEqualTo("SUPER_ADMIN_ONLY");
        assertThat(get("/admin/subscriptions/waiting", agent).code()).isEqualTo("SUPER_ADMIN_ONLY");

        // Paid back by hand (UPI from the bank app): off the list, never tried again
        assertThat(post("/admin/subscriptions/refunds/pay_FAILED/settled", Map.of("note", "x"), boss).code())
                .isEqualTo("VALIDATION_FAILED");
        Reply settled = post("/admin/subscriptions/refunds/pay_FAILED/settled",
                Map.of("note", "Sent by UPI from the bank app, ref 1234"), boss);
        assertThat(settled.status()).as(settled.text()).isEqualTo(204);
        assertThat(jdbc.queryForMap("SELECT refunded_at IS NOT NULL AS done, settled_by, settled_note FROM "
                + "subscription_refunds_due WHERE payment_id = 'pay_FAILED'")).containsEntry("done", true)
                .containsEntry("settled_by", boss).containsEntry("settled_note", "Sent by UPI from the bank app, ref 1234");
        assertThat((List<?>) get("/admin/subscriptions/refunds/failing", boss).rawBody()).hasSize(1);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("failingRefunds", 1);
        // Again, or one refunded already, or one unknown: nothing to settle
        assertThat(post("/admin/subscriptions/refunds/pay_FAILED/settled", Map.of("note", "again"), boss).code())
                .isEqualTo("NOT_FAILING");
        assertThat(post("/admin/subscriptions/refunds/pay_DONE/settled", Map.of("note", "again"), boss).code())
                .isEqualTo("NOT_FAILING");
        assertThat(post("/admin/subscriptions/refunds/pay_NOBODY/settled", Map.of("note", "again"), boss).code())
                .isEqualTo("NOT_FAILING");
    }

    @Test
    void aLostSecondChargeForAMonthPaidAlreadyIsFoundByTheLedgerAndRefundedAsADoubleCharge() {
        // M2: the first charge's webhook came (paid until set); a second charge for the same month was lost
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_m1");
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        String charged = withPayment(event("subscription.charged", sub, "active", paidTo, t + 100), "pay_FIRST",
                99_900, 1_180, t + 90);
        assertThat(webhook(charged, sign(charged), "evt_m2").body()).containsEntry("result", "UPDATED");
        subscriptionEntity = "{\"id\":\"" + sub + "\",\"entity\":\"subscription\",\"plan_id\":\"plan_g\","
                + "\"status\":\"active\",\"current_end\":" + paidTo + ",\"notes\":{}}";
        invoices = "{\"items\":[{\"id\":\"inv_1\",\"status\":\"paid\",\"payment_id\":\"pay_FIRST\",\"billing_end\":"
                + paidTo + "},{\"id\":\"inv_2\",\"status\":\"paid\",\"payment_id\":\"pay_SECOND\",\"billing_end\":"
                + paidTo + "}]}";
        PAYMENTS.put("pay_SECOND", "{\"id\":\"pay_SECOND\",\"entity\":\"payment\",\"amount\":99900,"
                + "\"currency\":\"INR\",\"status\":\"captured\",\"fee\":1180,\"tax\":180,\"created_at\":" + (t + 200) + "}");

        Reply r = post("/admin/shops/" + salon + "/subscription/check-payment", null, boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("paidInvoices", 2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> applied = (List<Map<String, Object>>) r.body().get("applied");
        assertThat(applied).hasSize(1);
        assertThat(applied.get(0)).containsEntry("paymentId", "pay_SECOND").containsEntry("result", "REFUNDING_DOUBLE");
        // Two charges for one month: one is given back in full, the month stays paid once
        assertThat(count("subscription_refunds_due WHERE reason = 'SAME_MONTH' AND amount_paise = 99900")).isEqualTo(1);
        assertThat(count("subscription_payments WHERE kind = 'CHARGE'")).isEqualTo(2);
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("paidUntil")))
                .isEqualTo(Instant.ofEpochSecond(paidTo));
        // Checked again: both are in the ledger now, nothing more
        assertThat((List<?>) post("/admin/shops/" + salon + "/subscription/check-payment", null, boss).body()
                .get("applied")).isEmpty();
    }

    @Test
    void checkPaymentAgainSaysWhatTheChargeDidEvenWhenItsEventIsOlderThanTheSubscriptionsLastStatus() {
        // A1 (Neha): the subscription's last status (authenticated) came after the lost charge was made: the webhook
        // logic says OLD for its status, yet the charge credits the month; the answer says CREDITED
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 500);
        webhook(authenticated, sign(authenticated), "evt_a1");
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        subscriptionEntity = "{\"id\":\"" + sub + "\",\"entity\":\"subscription\",\"plan_id\":\"plan_g\","
                + "\"status\":\"active\",\"current_end\":" + paidTo + ",\"notes\":{}}";
        invoices = "{\"items\":[{\"id\":\"inv_1\",\"status\":\"paid\",\"payment_id\":\"pay_EARLY\",\"billing_end\":"
                + paidTo + "}]}";
        PAYMENTS.put("pay_EARLY", "{\"id\":\"pay_EARLY\",\"entity\":\"payment\",\"amount\":99900,\"currency\":\"INR\","
                + "\"status\":\"captured\",\"fee\":1180,\"tax\":180,\"created_at\":" + (t + 90) + "}");
        // A month long over, never in the ledger: recorded, but it changes nothing for the salon
        PAYMENTS.put("pay_OLDMONTH", "{\"id\":\"pay_OLDMONTH\",\"entity\":\"payment\",\"amount\":99900,"
                + "\"currency\":\"INR\",\"status\":\"captured\",\"fee\":1180,\"tax\":180,\"created_at\":"
                + (t - 86_400L * 70) + "}");

        Reply r = post("/admin/shops/" + salon + "/subscription/check-payment", null, boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> applied = (List<Map<String, Object>>) r.body().get("applied");
        assertThat(applied).extracting(a -> a.get("paymentId") + ":" + a.get("result"))
                .containsExactly("pay_EARLY:CREDITED");
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("paidUntil")))
                .isEqualTo(Instant.ofEpochSecond(paidTo));
        // Then an invoice of a month before, never in the ledger: recorded, and it changes nothing for the salon
        invoices = "{\"items\":[{\"id\":\"inv_1\",\"status\":\"paid\",\"payment_id\":\"pay_EARLY\",\"billing_end\":"
                + paidTo + "},{\"id\":\"inv_0\",\"status\":\"paid\",\"payment_id\":\"pay_OLDMONTH\",\"billing_end\":"
                + (paidTo - 86_400L * 30) + "}]}";
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> again = (List<Map<String, Object>>) post("/admin/shops/" + salon
                + "/subscription/check-payment", null, boss).body().get("applied");
        assertThat(again).extracting(a -> a.get("paymentId") + ":" + a.get("result"))
                .containsExactly("pay_OLDMONTH:NOTHING");
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("paidUntil")))
                .isEqualTo(Instant.ofEpochSecond(paidTo));
    }

    @Test
    void aRefundIsNeverSettledByHandWhileATryIsOnItsWayOrRazorpayHasOne() {
        // H1a: a try claimed a minute ago (tried_at newer than REFUND_RETRY) may still pay it back
        approve();
        refundDue("pay_CLAIMED", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        jdbc.update("UPDATE subscription_refunds_due SET tried_at = ? WHERE payment_id = 'pay_CLAIMED'",
                java.sql.Timestamp.from(TUESDAY_10_00.minus(Duration.ofMinutes(1))));
        assertThat(post("/admin/subscriptions/refunds/pay_CLAIMED/settled", Map.of("note", "Sent by UPI"), boss).code())
                .isEqualTo("REFUND_IN_PROGRESS");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_CLAIMED' AND refunded_at IS NULL "
                + "AND settled_by IS NULL")).isEqualTo(1);
        // Razorpay has a refund of it (pending, processed or created): never paid back by hand as well
        refundDue("pay_ATRZP", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        for (String status : new String[] {"pending", "processed", "created"}) {
            REFUNDS.put("pay_ATRZP", "{\"items\":[{\"id\":\"rfnd_A1\",\"amount\":99900,\"status\":\"" + status
                    + "\",\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"pay_ATRZP-2\"}]}");
            Reply r = post("/admin/subscriptions/refunds/pay_ATRZP/settled", Map.of("note", "Sent by UPI"), boss);
            assertThat(r.code()).as(status).isEqualTo("REFUND_AT_RAZORPAY");
            assertThat(r.text()).contains("rfnd_A1");
        }
        // A failed one at Razorpay doesn't stop it
        REFUNDS.put("pay_ATRZP", "{\"items\":[{\"id\":\"rfnd_A1\",\"amount\":99900,\"status\":\"failed\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"pay_ATRZP-1\"}]}");
        assertThat(post("/admin/subscriptions/refunds/pay_ATRZP/settled", Map.of("note", "Sent by UPI"), boss)
                .status()).isEqualTo(204);
        // The claimed one, its try over (10 minutes on): settled; the job never takes it after
        CLOCK.advance(Duration.ofMinutes(10));
        assertThat(post("/admin/subscriptions/refunds/pay_CLAIMED/settled", Map.of("note", "Sent by UPI"), boss)
                .status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT tried_at FROM subscription_refunds_due WHERE payment_id = "
                + "'pay_CLAIMED'", java.sql.Timestamp.class).toInstant())
                .isEqualTo(TUESDAY_10_00.minus(Duration.ofMinutes(1)));
    }

    @Test
    void aRefundMadeInRazorpaysDashboardLeavesTheFailingListAtTheNextTry() {
        // Deepak's 4: settling it by hand says Razorpay has it already; the 10-minute retry finds it and clears it
        approve();
        refundDue("pay_DASH", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("failingRefunds", 1);
        REFUNDS.put("pay_DASH", "{\"items\":[{\"id\":\"rfnd_D1\",\"amount\":99900,\"status\":\"pending\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"\"}]}");
        PAYMENTS.put("pay_DASH", "{\"id\":\"pay_DASH\",\"amount\":99900,\"amount_refunded\":0,\"status\":"
                + "\"captured\"}");
        Reply byHand = post("/admin/subscriptions/refunds/pay_DASH/settled", Map.of("note", "Sent by UPI"), boss);
        assertThat(byHand.code()).isEqualTo("REFUND_AT_RAZORPAY");
        assertThat(byHand.text()).contains("Razorpay already has a refund of this payment (pending): nothing more to "
                + "do, it leaves this list by itself.");
        // Siddharth's J2: still pending at Razorpay: left alone (nothing asked, not done) until it is processed
        CLOCK.advance(Duration.ofMinutes(11));
        assertThat(planChanges.retryRefunds(50)).isEqualTo(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_DASH' AND refunded_at IS NULL "
                + "AND paid_elsewhere_paise IS NULL")).isEqualTo(1);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("failingRefunds", 1);
        REFUNDS.put("pay_DASH", "{\"items\":[{\"id\":\"rfnd_D1\",\"amount\":99900,\"status\":\"processed\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"\"}]}");
        CLOCK.advance(Duration.ofMinutes(11));
        assertThat(planChanges.retryRefunds(50)).isEqualTo(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_DASH' AND refunded_at IS NOT NULL "
                + "AND settled_by IS NULL")).isEqualTo(1);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("failingRefunds", 0);
        assertThat((List<?>) get("/admin/subscriptions/refunds/failing", boss).rawBody()).isEmpty();
    }

    @Test
    void aPendingDashboardRefundThatThenFailsStaysOnTheFailingList() {
        // Siddharth's J2: a pending refund made in Razorpay's dashboard isn't counted as done; once it fails the row
        // is still due (our own refund is asked again: here Razorpay doesn't answer it) and on the failing list
        approve();
        refundDue("pay_PF", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        PAYMENTS.put("pay_PF", "{\"id\":\"pay_PF\",\"amount\":99900,\"amount_refunded\":99900,\"status\":"
                + "\"captured\"}");   // amount_refunded may count a pending refund: not trusted while one is
        REFUNDS.put("pay_PF", "{\"items\":[{\"id\":\"rfnd_F1\",\"amount\":99900,\"status\":\"pending\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"\"}]}");
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.retryRefunds(50);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_PF' AND refunded_at IS NULL "
                + "AND paid_elsewhere_paise IS NULL")).isEqualTo(1);
        // It fails at Razorpay (and the payment shows nothing refunded): still due, on the failing list
        REFUNDS.put("pay_PF", "{\"items\":[{\"id\":\"rfnd_F1\",\"amount\":99900,\"status\":\"failed\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"\"}]}");
        PAYMENTS.put("pay_PF", "{\"id\":\"pay_PF\",\"amount\":99900,\"amount_refunded\":0,\"status\":"
                + "\"captured\"}");
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.retryRefunds(50);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_PF' AND refunded_at IS NULL "
                + "AND settled_by IS NULL")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> failing = (List<Map<String, Object>>) get("/admin/subscriptions/refunds/failing",
                boss).rawBody();
        assertThat(failing).singleElement().satisfies(f -> assertThat(f).containsEntry("paymentId", "pay_PF"));
    }

    @Test
    void theNightlyBackstopMakesDueAgainARefundTakenAsDoneThatRazorpayNoLongerHas() {
        // Siddharth's J4: a refund.failed lost (we were down past Razorpay's retries): the refund stays "done" until
        // the nightly backstop reads Razorpay's refunds of it
        approve();
        Instant twoDaysAgo = TUESDAY_10_00.minus(Duration.ofDays(2));
        for (String id : new String[] {"pay_BKFAIL", "pay_BKNONE", "pay_BKDONE", "pay_BKPEND", "pay_BKHAND",
                "pay_BKPART", "pay_BKOURS", "pay_BKCRTD"}) {
            refundDue(id, 99_900, "SAME_MONTH", 1, 0, twoDaysAgo.minus(Duration.ofHours(1)), twoDaysAgo);
        }
        refundDue("pay_BKOLD", 99_900, "SAME_MONTH", 1, 0, TUESDAY_10_00.minus(Duration.ofDays(30)),
                TUESDAY_10_00.minus(Duration.ofDays(20)));   // outside the 14 days
        jdbc.update("UPDATE subscription_refunds_due SET settled_by = ? WHERE payment_id = 'pay_BKHAND'", boss);
        String t = ",\"created_at\":" + twoDaysAgo.getEpochSecond() + ",\"receipt\":\"x\"}]}";
        REFUNDS.put("pay_BKFAIL", "{\"items\":[{\"id\":\"rfnd_B1\",\"amount\":99900,\"status\":\"failed\"" + t);
        REFUNDS.put("pay_BKDONE", "{\"items\":[{\"id\":\"rfnd_B2\",\"amount\":99900,\"status\":\"processed\""
                + t);
        REFUNDS.put("pay_BKPEND", "{\"items\":[{\"id\":\"rfnd_B3\",\"amount\":99900,\"status\":\"pending\"" + t);
        // Nikhil: ours (our last receipt, pay_BKPART-1) failed; a part refund made by hand doesn't hide it
        long at = twoDaysAgo.getEpochSecond();
        REFUNDS.put("pay_BKPART", "{\"items\":[{\"id\":\"rfnd_B4\",\"amount\":99900,\"status\":\"failed\","
                + "\"created_at\":" + at + ",\"receipt\":\"pay_BKPART-1\"},{\"id\":\"rfnd_B5\",\"amount\":50000,"
                + "\"status\":\"processed\",\"created_at\":" + at + ",\"receipt\":\"\"}]}");
        // Ours processed: done, whatever else there is
        REFUNDS.put("pay_BKOURS", "{\"items\":[{\"id\":\"rfnd_B6\",\"amount\":99900,\"status\":\"processed\","
                + "\"created_at\":" + at + ",\"receipt\":\"pay_BKOURS-1\"}]}");
        // "created" is no refund state at Razorpay (pending, processed, failed): not counted
        REFUNDS.put("pay_BKCRTD", "{\"items\":[{\"id\":\"rfnd_B7\",\"amount\":99900,\"status\":\"created\"" + t);
        // Razorpay not answering: it stops at once, nothing changed
        refundsDown = true;
        assertThat(planChanges.recheckRefunded(2)).isZero();
        assertThat(count("subscription_refunds_due WHERE refunded_at IS NULL")).isZero();
        refundsDown = false;
        // Pages of 2: the failed one and the one with none at all are due again (as refund.failed makes them), the
        // processed and pending ones stay done, the one settled by hand and the one over 14 days old aren't read
        assertThat(planChanges.recheckRefunded(2)).isEqualTo(4);
        assertThat(jdbc.queryForList("SELECT payment_id FROM subscription_refunds_due WHERE refunded_at IS NULL "
                + "AND tried_at IS NULL AND failures = 1 ORDER BY payment_id", String.class))
                .containsExactly("pay_BKCRTD", "pay_BKFAIL", "pay_BKNONE", "pay_BKPART");
        assertThat(count("subscription_refunds_due WHERE refunded_at IS NOT NULL")).isEqualTo(5);
        // On the failing list, and tried again by the minute's round (here Razorpay doesn't take refunds: still due)
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> failing = (List<Map<String, Object>>) get("/admin/subscriptions/refunds/failing",
                boss).rawBody();
        assertThat(failing).extracting(f -> f.get("paymentId")).containsExactlyInAnyOrder("pay_BKFAIL", "pay_BKNONE",
                "pay_BKPART", "pay_BKCRTD");
        // A second night changes nothing more
        assertThat(planChanges.recheckRefunded(2)).isZero();
    }

    @Test
    void aRefundRoundStopsAtRazorpaysFirst503AndLeavesTheRestUntried() {
        // Imran's re-check 3: Razorpay not answering refunds: one tried, the rest not touched (their try not counted)
        approve();
        refundDue("pay_RA", 99_900, "SAME_MONTH", 0, 0, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        refundDue("pay_RB", 99_900, "SAME_MONTH", 0, 0, TUESDAY_10_00.minus(Duration.ofHours(2)), null);
        for (String id : new String[] {"pay_RA", "pay_RB"}) {
            PAYMENTS.put(id, "{\"id\":\"" + id + "\",\"amount\":99900,\"amount_refunded\":0,\"status\":"
                    + "\"captured\"}");
        }
        assertThat(planChanges.retryRefunds(50)).isEqualTo(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_RA' AND attempts = 1")).isEqualTo(1);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_RB' AND attempts = 0 AND tried_at = '"
                + TUESDAY_10_00.minus(Duration.ofHours(2)).plus(Duration.ofMinutes(5)) + "'")).isEqualTo(1);
    }

    @Test
    void aCancelRoundStopsAtRazorpaysFirst503AndTheOneTriedGoesToTheBack() {
        // Imran's re-check 3: the rest aren't tried while Razorpay isn't answering; the next round starts with them
        approve();
        for (String id : new String[] {"sub_CA", "sub_CB"}) {
            jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at) VALUES (?, ?, ?)",
                    id, salon, java.sql.Timestamp.from(TUESDAY_10_00.minus(Duration.ofHours("sub_CA".equals(id) ? 2
                            : 1))));
        }
        cancelStatus = 503;
        assertThat(subscriptions.retryCancellations(10)).isZero();
        assertThat(count("razorpay_cancellations WHERE subscription_id = 'sub_CA' AND tries = 1")).isEqualTo(1);
        assertThat(count("razorpay_cancellations WHERE subscription_id = 'sub_CB' AND tries = 0")).isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(subscriptions.retryCancellations(10)).isZero();
        assertThat(count("razorpay_cancellations WHERE subscription_id = 'sub_CB' AND tries = 1")).isEqualTo(1);
        assertThat(count("razorpay_cancellations WHERE subscription_id = 'sub_CA' AND tries = 1")).isEqualTo(1);
        cancelStatus = 200;
        assertThat(subscriptions.retryCancellations(10)).isEqualTo(2);
        assertThat(CANCELLED).contains("sub_CA", "sub_CB");
    }

    @Test
    void aRefundPartPaidInRazorpaysDashboardStaysOnTheListWithWhatRemainsUntilTheRestIsRefundedThere() {
        // Imran's round (30.6): a dashboard refund for less than is due never clears the row, and paying it all back
        // by hand is refused with the right words
        approve();
        refundDue("pay_PART", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        PAYMENTS.put("pay_PART", "{\"id\":\"pay_PART\",\"amount\":99900,\"amount_refunded\":50000,\"status\":"
                + "\"captured\"}");
        REFUNDS.put("pay_PART", "{\"items\":[{\"id\":\"rfnd_P1\",\"amount\":50000,\"status\":\"processed\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"\"}]}");
        Reply byHand = post("/admin/subscriptions/refunds/pay_PART/settled", Map.of("note", "Sent by UPI"), boss);
        assertThat(byHand.code()).isEqualTo("REFUND_AT_RAZORPAY");
        assertThat(byHand.text()).contains("Razorpay already has a refund of ₹500 of this payment's ₹999 (processed): "
                + "don't pay it back by hand. Refund the remaining ₹499 in Razorpay's dashboard");
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.retryRefunds(50);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_PART' AND refunded_at IS NULL "
                + "AND paid_elsewhere_paise = 50000")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> failing = (List<Map<String, Object>>) get("/admin/subscriptions/refunds/failing",
                boss).rawBody();
        assertThat(failing).singleElement().satisfies(f -> {
            assertThat(f).containsEntry("paymentId", "pay_PART").containsEntry("paidElsewherePaise", 50000)
                    .containsEntry("remainingPaise", 49900);
            assertThat((String) f.get("todo")).contains("Part-paid").contains("Refund the remaining ₹499 in "
                    + "Razorpay's dashboard");
        });
        // The rest refunded there, still pending: left alone (J2: only processed ones make it done)
        REFUNDS.put("pay_PART", "{\"items\":[{\"id\":\"rfnd_P1\",\"amount\":50000,\"status\":\"processed\","
                + "\"created_at\":" + TUESDAY_10_00.getEpochSecond() + ",\"receipt\":\"\"},{\"id\":\"rfnd_P2\","
                + "\"amount\":49900,\"status\":\"pending\",\"created_at\":" + TUESDAY_10_00.getEpochSecond()
                + ",\"receipt\":\"\"}]}");
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.retryRefunds(50);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_PART' AND refunded_at IS NULL "
                + "AND paid_elsewhere_paise = 50000")).isEqualTo(1);
        // Processed: the next try clears it
        REFUNDS.put("pay_PART", REFUNDS.get("pay_PART").replace("\"pending\"", "\"processed\""));
        CLOCK.advance(Duration.ofMinutes(11));
        planChanges.retryRefunds(50);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_PART' AND refunded_at IS NOT NULL"))
                .isEqualTo(1);
        assertThat((List<?>) get("/admin/subscriptions/refunds/failing", boss).rawBody()).isEmpty();
    }

    @Test
    void aRefundFailedArrivingAfterItWasSettledByHandNeverMakesItDueAgain() {
        // H1b: settled by hand, then Razorpay's refund.failed for an old try comes in
        approve();
        refundDue("pay_HAND", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        assertThat(post("/admin/subscriptions/refunds/pay_HAND/settled", Map.of("note", "Sent by UPI"), boss)
                .status()).isEqualTo(204);
        long t = TUESDAY_10_00.getEpochSecond();
        String failed = "{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"refund.failed\",\"contains\":"
                + "[\"refund\",\"payment\"],\"payload\":{\"refund\":{\"entity\":{\"id\":\"rfnd_OLD\",\"entity\":"
                + "\"refund\",\"amount\":99900,\"currency\":\"INR\",\"payment_id\":\"pay_HAND\",\"status\":\"failed\","
                + "\"created_at\":" + t + "}}},\"created_at\":" + t + "}";
        assertThat(webhook(failed, sign(failed), "evt_h1").body()).containsEntry("result", "SETTLED_BY_HAND");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_HAND' AND refunded_at IS NOT NULL "
                + "AND settled_by IS NOT NULL AND failures = 1")).isEqualTo(1);
        // Nor does the job pick it up
        CLOCK.advance(Duration.ofHours(1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM subscription_refunds_due WHERE refunded_at IS NULL",
                Long.class)).isZero();
    }

    @Test
    void aRefundSettledByHandIsAMinusRowOfTheLedgerMarkedByHand() {
        // M1: revenue and the salon's history show the money given back
        approve();
        jdbc.update("INSERT INTO subscription_payments (id, shop_id, source, kind, external_id, amount_paise, paid_at, "
                        + "period_end, test, imported, created_at) VALUES (?, ?, 'WEBSITE', 'CHARGE', 'pay_TWICE', 99900, ?, ?, "
                        + "false, false, ?)", UUID.randomUUID(), salon, java.sql.Timestamp.from(TUESDAY_10_00),
                java.sql.Timestamp.from(TUESDAY_10_00.plus(Duration.ofDays(30))), java.sql.Timestamp.from(TUESDAY_10_00));
        refundDue("pay_TWICE", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        assertThat(post("/admin/subscriptions/refunds/pay_TWICE/settled", Map.of("note", "Sent by UPI"), boss)
                .status()).isEqualTo(204);
        Map<String, Object> row = jdbc.queryForMap("SELECT shop_id, kind, charge_id, amount_paise, by_hand, external_id "
                + "FROM subscription_payments WHERE kind = 'REFUND'");
        assertThat(row).containsEntry("shop_id", salon).containsEntry("charge_id", "pay_TWICE")
                .containsEntry("amount_paise", -99_900L).containsEntry("by_hand", true)
                .containsEntry("external_id", "hand:pay_TWICE");
        assertThat(jdbc.queryForObject("SELECT sum(amount_paise) FROM subscription_payments WHERE shop_id = ?",
                Long.class, salon)).isZero();
    }

    @Test
    void aStoppedAutoPayIsStopPendingUntilRazorpayConfirmsAndAStuckCancelIsOnTheAlert() {
        // M3: Razorpay down at Stop AutoPay: the answer says the cancel is pending
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_p1");
        cancelStatus = 500;
        Reply r = post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("autoPayStopPending", true);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("autoPayStopPending", true);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("cancelsStuck", 0);
        // Razorpay's other 400s (another operation in progress) are not a cancel: tried again
        cancelStatus = 400;
        cancelBody = "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Request failed because another "
                + "subscription operation is in progress.\"}}";
        subscriptions.retryCancellations(10);
        subscriptions.retryCancellations(10);
        // 3 tries failed: on the alert (and an ERROR each try from now)
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("cancelsStuck", 1);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("autoPayStopPending", true);
        // Razorpay says it is cancelled already: done
        cancelBody = "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Subscription is not cancellable "
                + "in cancelled status.\"}}";
        assertThat(subscriptions.retryCancellations(10)).isEqualTo(1);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("autoPayStopPending", false);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("cancelsStuck", 0);
    }

    @Test
    void aDroppedPlanChangesCancelStillWaitingIsntTheSalonsAutoPayStopping() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_p3");
        // Neha's re-check: a plan change dropped, its new subscription's cancel still waiting at Razorpay (as
        // PlanChanges leaves it while Razorpay is down); the salon's own AutoPay is on
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at) "
                + "VALUES ('sub_DROPPEDCHANGE', ?, ?)", salon, java.sql.Timestamp.from(TUESDAY_10_00));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("autoPayStopPending", false);
        // Its own AutoPay stopped while Razorpay is down: pending (it has no current subscription now)
        cancelStatus = 500;
        Reply r = post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("autoPayStopPending", true);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("autoPayStopPending", true);
    }

    @Test
    void aStoppedGooglePlaySubscriptionIsStopPendingUntilGoogleConfirms() {
        // A2 (Neha): Google Play renews the salon; a super admin stops it; Google isn't reached here
        approve();
        jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = 'play-token-a2', play_auto_renewing = true, "
                + "play_expires_at = ? WHERE shop_id = ?", java.sql.Timestamp.from(TUESDAY_10_00.plus(Duration.ofDays(20))),
                salon);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlayStopPending", false);
        Reply r = post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("googlePlayStopPending", true).containsEntry("autoPayStopPending", false);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlayStopPending", true);
        assertThat(get("/admin/shops/" + salon + "/subscription", boss).body())
                .containsEntry("googlePlayStopPending", true);
        // Google confirmed (the retry job marks it cancelled): no longer pending
        jdbc.update("UPDATE play_dropped_purchases SET cancelled = true WHERE purchase_token = 'play-token-a2'");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlayStopPending", false);
    }

    @Test
    void stuckRefundsAndCancelsAreEmailedToSuperAdminsAtMostEverySixHours() {
        // Deepak's 2: a refund not going through; the super admin has a verified email
        jdbc.update("UPDATE users SET email = 'boss@example.com', email_verified_at = now() WHERE id = ?", boss);
        approve();
        CapturingSenders.ALERTS.clear();
        notices.runOnce();
        assertThat(CapturingSenders.ALERTS).as("nothing waits: no email").isEmpty();
        refundDue("pay_STUCK", 99_900, "SAME_MONTH", 3, 1, TUESDAY_10_00.minus(Duration.ofHours(3)), null);
        notices.runOnce();
        CapturingSenders.Email digest = waitForAlert(1);
        assertThat(digest.to()).isEqualTo("boss@example.com");
        assertThat(digest.subject()).isEqualTo("Clozest security: payments need a look");
        assertThat(digest.body()).contains("1 refund isn't going through").contains("0 AutoPay cancels aren't")
                .contains("More → Payments").doesNotContain("pay_STUCK").doesNotContain("@")
                .doesNotContainPattern("\\d{10}");
        // The next hours: not again
        CLOCK.advance(Duration.ofHours(5));
        notices.runOnce();
        quietFor(Duration.ofMillis(500));
        assertThat(CapturingSenders.ALERTS).hasSize(1);
        // Six hours on, still waiting: again
        CLOCK.advance(Duration.ofMinutes(61));
        notices.runOnce();
        assertThat(waitForAlert(2).body()).contains("1 refund isn't going through");
        // Settled: nothing waits, no more
        jdbc.update("UPDATE subscription_refunds_due SET refunded_at = now()");
        CLOCK.advance(Duration.ofHours(7));
        notices.runOnce();
        quietFor(Duration.ofMillis(500));
        assertThat(CapturingSenders.ALERTS).hasSize(2);
    }

    private static CapturingSenders.Email waitForAlert(int count) {
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (CapturingSenders.ALERTS.size() < count && System.nanoTime() < until) {
            quietFor(Duration.ofMillis(50));
        }
        assertThat(CapturingSenders.ALERTS).hasSizeGreaterThanOrEqualTo(count);
        return CapturingSenders.ALERTS.get(count - 1);
    }

    private static void quietFor(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aChargeForAClosedShopOrADeletedOwnersShopIsRefundedInFullAndPaysForNothing() {
        // Deepak's 5: AutoPay on; the salon closes (its subscription is dropped) and Razorpay charges it anyway
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_c5a");
        // Closed at t + 50 s; the charge was made after it (t + 90 s)
        jdbc.update("UPDATE shops SET status = 'CLOSED', status_since = ? WHERE id = ?",
                java.sql.Timestamp.from(TUESDAY_10_00.plusSeconds(50)), salon);
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        String charged = withPayment(event("subscription.charged", sub, "active", paidTo, t + 100), "pay_CLOSED",
                99_900, 1_180, t + 90);
        assertThat(webhook(charged, sign(charged), "evt_c5b").body()).containsEntry("result", "REFUNDING_CLOSED");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_CLOSED' AND reason = 'SHOP_CLOSED' "
                + "AND amount_paise = 99900")).isEqualTo(1);
        assertThat(count("subscription_payments WHERE external_id = 'pay_CLOSED' AND kind = 'CHARGE'"))
                .as("in the ledger, then given back").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions WHERE shop_id = ?",
                java.sql.Timestamp.class, salon)).as("it pays for nothing").isNull();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isZero();

        // A shop still open whose owner deleted their account: the same
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        jdbc.update("UPDATE users SET deleted_at = ?, phone = NULL WHERE id = ?",
                java.sql.Timestamp.from(TUESDAY_10_00.plusSeconds(150)), owner);   // deleted before the charge
        String again = withPayment(event("subscription.charged", sub, "active", paidTo + 86_400L * 30, t + 200),
                "pay_GONE", 99_900, 1_180, t + 190);
        assertThat(webhook(again, sign(again), "evt_c5c").body()).containsEntry("result", "REFUNDING_CLOSED");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_GONE' AND reason = 'SHOP_CLOSED'"))
                .isEqualTo(1);
    }

    @Test
    void aChargeMadeBeforeTheClosingIsKeptEvenWhenItsWebhookComesAfter() {
        // B1 (Neha): Razorpay charged at t + 90 s; the shop closed at t + 1 h; the webhook came only after that
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_b1a");
        jdbc.update("UPDATE shops SET status = 'CLOSED', status_since = ? WHERE id = ?",
                java.sql.Timestamp.from(TUESDAY_10_00.plus(Duration.ofHours(1))), salon);
        CLOCK.advance(Duration.ofHours(2));
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        String late = withPayment(event("subscription.charged", sub, "active", paidTo, t + 100), "pay_BEFORE",
                99_900, 1_180, t + 90);
        assertThat(webhook(late, sign(late), "evt_b1b").body().get("result")).isNotEqualTo("REFUNDING_CLOSED");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_BEFORE'")).as("kept").isZero();
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions WHERE shop_id = ?",
                java.sql.Timestamp.class, salon).toInstant()).isEqualTo(Instant.ofEpochSecond(paidTo));
        // "Check payment again" follows the same rule: a lost charge made after the closing goes back
        subscriptionEntity = "{\"id\":\"" + sub + "\",\"entity\":\"subscription\",\"plan_id\":\"plan_g\","
                + "\"status\":\"active\",\"current_end\":" + (paidTo + 86_400L * 30) + ",\"notes\":{}}";
        invoices = "{\"items\":[{\"id\":\"inv_1\",\"status\":\"paid\",\"payment_id\":\"pay_BEFORE\",\"billing_end\":"
                + paidTo + "},{\"id\":\"inv_2\",\"status\":\"paid\",\"payment_id\":\"pay_AFTERCLOSE\",\"billing_end\":"
                + (paidTo + 86_400L * 30) + "}]}";
        PAYMENTS.put("pay_AFTERCLOSE", "{\"id\":\"pay_AFTERCLOSE\",\"entity\":\"payment\",\"amount\":99900,"
                + "\"currency\":\"INR\",\"status\":\"captured\",\"fee\":1180,\"tax\":180,\"created_at\":"
                + (t + 7_200) + "}");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> applied = (List<Map<String, Object>>) post("/admin/shops/" + salon
                + "/subscription/check-payment", null, boss).body().get("applied");
        assertThat(applied).extracting(a -> a.get("paymentId") + ":" + a.get("result"))
                .containsExactly("pay_AFTERCLOSE:REFUNDING_CLOSED");
    }

    @Test
    void aChargeMadeAfterTheAutoPayStopWasAskedIsRefundedAndOneMadeBeforeIsKept() {
        // B2 (Neha): a super admin stops AutoPay at 10:00 (Razorpay confirms the cancel at once)
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t - 7_200);
        webhook(authenticated, sign(authenticated), "evt_b2a");
        // A charge made an hour before the stop, its webhook still to come
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        // (the stop drops the subscription from the salon: its charges are matched by the salon in their notes)
        String before = withPayment(event("subscription.charged", sub, "active", paidTo, t - 3_500, salon),
                "pay_PRESTOP", 99_900, 1_180, t - 3_600);
        assertThat(post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss)
                .status()).isEqualTo(200);
        assertThat(count("razorpay_cancellations WHERE subscription_id = '" + sub + "' AND confirmed_at IS NOT NULL"))
                .as("confirmed, and kept").isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(30));
        assertThat(webhook(before, sign(before), "evt_b2b").body()).containsEntry("result", "CREDITED");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_PRESTOP'")).as("made before: kept").isZero();
        // Razorpay charges anyway, 20 minutes after the stop: given back in full, pays for nothing
        String after = withPayment(event("subscription.charged", sub, "active", paidTo + 86_400L * 30, t + 1_300,
                salon), "pay_POSTSTOP", 99_900, 1_180, t + 1_200);
        assertThat(webhook(after, sign(after), "evt_b2c").body()).containsEntry("result", "REFUNDING_AFTER_STOP");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_POSTSTOP' AND reason = 'AFTER_STOP' "
                + "AND amount_paise = 99900")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions WHERE shop_id = ?",
                java.sql.Timestamp.class, salon).toInstant()).as("the month before the stop only")
                .isEqualTo(Instant.ofEpochSecond(paidTo));
    }

    @Test
    void theOwnerStopsAutoPayInTheAppOnceEvenWithTwoTapsAtOnceKeepsThePaidMonthAndALateChargeIsRefunded()
            throws Exception {
        // Pooja's M2: the owner's own Stop AutoPay, the same effects as support's
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body()
                .get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t - 7_200);
        webhook(authenticated, sign(authenticated), "evt_m2a");
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        String charged = withPayment(event("subscription.charged", sub, "active", paidTo, t - 3_500, salon),
                "pay_M2PAID", 99_900, 1_180, t - 3_600);
        assertThat(webhook(charged, sign(charged), "evt_m2b").body()).containsEntry("result", "UPDATED");
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions WHERE shop_id = ?",
                java.sql.Timestamp.class, salon).toInstant()).isEqualTo(Instant.ofEpochSecond(paidTo));
        assertThat(post("/shops/me/subscription/stop-autopay", null, helper).code()).isEqualTo("OWNER_ONLY");
        // Two taps at once (two servers): stopped once, Razorpay asked once
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Reply>> taps = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                taps.add(pool.submit(() -> {
                    go.await();
                    return post("/shops/me/subscription/stop-autopay", null, owner);
                }));
            }
            go.countDown();
            for (Future<Reply> tap : taps) {
                Reply r = tap.get();
                assertThat(r.status()).as(r.text()).isEqualTo(200);
                assertThat(r.body()).containsEntry("state", "PAID").containsEntry("canPay", true);
            }
        } finally {
            pool.shutdown();
        }
        assertThat(CANCELLED).containsExactly(sub);
        assertThat(count("razorpay_cancellations WHERE subscription_id = '" + sub + "'")).isEqualTo(1);
        // Deepak's 3: on the salon's timeline, once
        assertThat(count("shop_events WHERE shop_id = '" + salon + "' AND event = 'NOTE' AND by_user = '" + owner
                + "' AND note = 'AutoPay stopped by the owner in the app'")).isEqualTo(1);
        // A third tap later: nothing more, the same answer
        Reply again = post("/shops/me/subscription/stop-autopay", null, owner);
        assertThat(again.status()).isEqualTo(200);
        assertThat(CANCELLED).containsExactly(sub);
        // The month paid stays the salon's
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions WHERE shop_id = ?",
                java.sql.Timestamp.class, salon).toInstant()).isEqualTo(Instant.ofEpochSecond(paidTo));
        // Razorpay charges anyway after the stop: refunded in full (AFTER_STOP), pays for nothing
        CLOCK.advance(Duration.ofMinutes(20));
        long at = CLOCK.instant().getEpochSecond();
        String after = withPayment(event("subscription.charged", sub, "active", paidTo + 86_400L * 30, at + 60,
                salon), "pay_M2LATE", 99_900, 1_180, at);
        assertThat(webhook(after, sign(after), "evt_m2c").body()).containsEntry("result", "REFUNDING_AFTER_STOP");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_M2LATE' AND reason = 'AFTER_STOP'"))
                .isEqualTo(1);
    }

    @Test
    void theFiveRupeeAuthorisationsRefundNeverShowsInTheLedgerIncomeOrFailingRefunds() {
        // Pooja's L8: approving AutoPay takes ₹5 that Razorpay gives back by itself; its refund.processed is no
        // refund of ours
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body()
                .get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t);
        webhook(authenticated, sign(authenticated), "evt_l8a");
        String back = refund("rfnd_AUTH5", "pay_AUTH5", 500, t + 60);
        Reply r = webhook(back, sign(back), "evt_l8b");
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(count("subscription_payments WHERE charge_id = 'pay_AUTH5' OR external_id IN ('pay_AUTH5', "
                + "'rfnd_AUTH5')")).as("not in the ledger, so not in income").isZero();
        assertThat(count("subscription_payments")).isZero();
        assertThat(count("subscription_refunds_due")).isZero();
        assertThat((List<?>) get("/admin/subscriptions/refunds/failing", boss).rawBody()).isEmpty();
        assertThat(count("notification_jobs WHERE type LIKE 'SUBSCRIPTION_REFUND%'")).isZero();
    }

    @Test
    void theOwnerIsToldThreeDaysBeforeAutoPaysFirstChargeOnceAndOnlyByDay() {
        // Pooja's M3
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body()
                .get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t);
        webhook(authenticated, sign(authenticated), "evt_m3a");
        Instant firstCharge = TUESDAY_10_00.plus(Duration.ofDays(30));   // the trial's end, 10:00 India time
        String told = "notification_jobs WHERE type = 'SUBSCRIPTION_FIRST_CHARGE'";
        // 3 days before, less a second: not yet
        CLOCK.set(firstCharge.minus(Duration.ofDays(3)).minusSeconds(1));
        notices.runOnce();
        assertThat(count(told)).isZero();
        // exactly 3 days before: told, with the plan, its price and the day
        CLOCK.set(firstCharge.minus(Duration.ofDays(3)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count(told + " AND title = 'AutoPay''s first payment is on 10 Dec 2026' AND body = 'Your free "
                + "trial ends on 10 Dec 2026: Clozest Grow, ₹999, is taken by AutoPay then. To stop it, open "
                + "Subscription in the app.'")).as(String.valueOf(jdbc.queryForList("SELECT title, body FROM "
                        + told))).isEqualTo(1);
        // once only: the next rounds, a second later and hours later, add nothing
        CLOCK.set(firstCharge.minus(Duration.ofDays(3)).plusSeconds(1));
        assertThat(notices.runOnce()).isZero();
        CLOCK.advance(Duration.ofHours(5));
        assertThat(notices.runOnce()).isZero();
        assertThat(count(told)).isEqualTo(1);

        // Only between 9 AM and 9 PM India time: a subscription not told yet, at 10 PM, waits for 9 AM
        jdbc.update("UPDATE salon_subscriptions SET first_charge_told_for = NULL WHERE shop_id = ?", salon);
        jdbc.update("DELETE FROM notification_jobs WHERE type = 'SUBSCRIPTION_FIRST_CHARGE'");
        CLOCK.set(firstCharge.minus(Duration.ofDays(2)).plus(Duration.ofHours(12)));   // 22:00
        assertThat(notices.runOnce()).isZero();
        CLOCK.set(firstCharge.minus(Duration.ofDays(2)).plus(Duration.ofHours(22)).plus(Duration.ofMinutes(59)));
        assertThat(notices.runOnce()).as("08:59").isZero();
        CLOCK.set(firstCharge.minus(Duration.ofDays(2)).plus(Duration.ofHours(23)));   // 09:00
        assertThat(notices.runOnce()).isEqualTo(1);

        // After a paid month: "Your paid month ends on …"
        Instant paidTo = firstCharge.plus(Duration.ofDays(30));
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, first_charge_told_for = NULL WHERE shop_id = ?",
                java.sql.Timestamp.from(paidTo), salon);
        jdbc.update("DELETE FROM notification_jobs WHERE type = 'SUBSCRIPTION_FIRST_CHARGE'");
        CLOCK.set(paidTo.minus(Duration.ofDays(3)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count(told + " AND body = 'Your paid month ends on 9 Jan 2027: Clozest Grow, ₹999, is taken by "
                + "AutoPay then. To stop it, open Subscription in the app.'")).isEqualTo(1);
        // Charged (ACTIVE): never told again
        jdbc.update("UPDATE salon_subscriptions SET razorpay_status = 'ACTIVE', first_charge_told_for = NULL");
        CLOCK.advance(Duration.ofHours(1));
        assertThat(notices.runOnce()).isZero();
    }

    @Test
    void googlePlayStopPendingOnlyWhileNoPlayPurchaseOfTheSalonStillRenews() {
        // B3 (Neha): an old purchase's stop waits at Google, but the salon's current Play purchase renews
        approve();
        jdbc.update("INSERT INTO play_dropped_purchases (purchase_token, shop_id, cancelled, next_try_at, created_at) "
                + "VALUES ('play-old-b3', ?, false, ?, ?)", salon, java.sql.Timestamp.from(TUESDAY_10_00),
                java.sql.Timestamp.from(TUESDAY_10_00));
        jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = 'play-new-b3', play_auto_renewing = true, "
                + "play_expires_at = ? WHERE shop_id = ?", java.sql.Timestamp.from(TUESDAY_10_00.plus(Duration.ofDays(20))),
                salon);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlayStopPending", false);
        // The current one stops renewing too: now the stop is pending
        jdbc.update("UPDATE salon_subscriptions SET play_auto_renewing = false WHERE shop_id = ?", salon);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlayStopPending", true);
    }

    @Test
    void aCancelWaitingAnHourIsOnTheAlertEvenAfterOneTry() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t + 10);
        webhook(authenticated, sign(authenticated), "evt_p2");
        cancelStatus = 503;
        post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "Owner asked"), boss);
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("cancelsStuck", 0);
        CLOCK.advance(Duration.ofMinutes(61));
        assertThat(get("/admin/subscriptions/waiting", boss).body()).containsEntry("cancelsStuck", 1);
        cancelStatus = 200;
        assertThat(subscriptions.retryCancellations(10)).isEqualTo(1);
        assertThat(CANCELLED).containsExactly(sub);
    }

    private void refundDue(String paymentId, long amount, String reason, int attempts, int failures, Instant created,
                           Instant refunded) {
        jdbc.update("INSERT INTO subscription_refunds_due (payment_id, shop_id, amount_paise, reason, refunded_at, "
                        + "tried_at, attempts, failures, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", paymentId, salon,
                amount, reason, refunded == null ? null : java.sql.Timestamp.from(refunded),
                java.sql.Timestamp.from(created.plus(Duration.ofMinutes(5))), attempts, failures,
                java.sql.Timestamp.from(created));
    }

    // ---------- the payments ledger (analytics) ----------

    @Test
    void everyChargeAndRefundIsKeptOnceWithItsSourceAndFee() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();

        String charged = withPayment(event("subscription.charged", sub, "active", paidTo, t + 100),
                "pay_FIRST", 99_900, 1_180, t + 90);
        assertThat(webhook(charged, sign(charged), "evt_l1").body()).containsEntry("result", "UPDATED");
        // The same charge again (Razorpay retrying under another event id): still one row
        assertThat(webhook(charged, sign(charged), "evt_l2").status()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap("SELECT shop_id, source, kind, amount_paise, fee_paise, paid_at, "
                + "period_end, test, imported FROM subscription_payments WHERE external_id = 'pay_FIRST'");
        assertThat(count("subscription_payments")).isEqualTo(1);
        assertThat(row).containsEntry("shop_id", salon).containsEntry("source", "WEBSITE")
                .containsEntry("kind", "CHARGE").containsEntry("amount_paise", 99_900L)
                .containsEntry("fee_paise", 1_180L).containsEntry("imported", false)
                // Razorpay's test keys here: kept, never counted as money
                .containsEntry("test", true);
        assertThat(((java.sql.Timestamp) row.get("paid_at")).toInstant()).isEqualTo(Instant.ofEpochSecond(t + 90));
        assertThat(((java.sql.Timestamp) row.get("period_end")).toInstant()).isEqualTo(Instant.ofEpochSecond(paidTo));

        // A charge without a payment (an old-style event): paid-until moves, the ledger skips it
        String bare = event("subscription.charged", sub, "active", paidTo + 86_400L * 30, t + 200);
        assertThat(webhook(bare, sign(bare), "evt_l3").body()).containsEntry("result", "UPDATED");
        assertThat(count("subscription_payments")).isEqualTo(1);

        // A refund of it: a minus row pointing at the charge; sent twice, kept once
        String refund = refund("rfnd_ONE", "pay_FIRST", 99_900, t + 300);
        assertThat(webhook(refund, sign(refund), "evt_l4").body()).containsEntry("result", "REFUND_RECORDED");
        assertThat(webhook(refund, sign(refund), "evt_l5").body()).containsEntry("result", "REFUND_RECORDED");
        assertThat(jdbc.queryForMap("SELECT kind, amount_paise, charge_id, test FROM subscription_payments "
                + "WHERE external_id = 'rfnd_ONE'")).containsEntry("kind", "REFUND")
                .containsEntry("amount_paise", -99_900L).containsEntry("charge_id", "pay_FIRST")
                .containsEntry("test", true);
        assertThat(count("subscription_payments")).isEqualTo(2);

        // A refund of a payment that isn't a subscription's (a kirana order's): not ours, left to the rest
        String other = refund("rfnd_TWO", "pay_KIRANA", 10_000, t + 400);
        assertThat(webhook(other, sign(other), "evt_l6").body()).doesNotContainEntry("result", "REFUND_RECORDED");
        assertThat(count("subscription_payments")).isEqualTo(2);
    }

    @Test
    void aChargeOnTheOldSinglePlanAfterTheSwitchesWentIsCreditedAtWhatWasTakenAndNeverRefunded() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        // Razorpay charges a subscription still on the old ₹500 plan (plan_500, no longer one of ours)
        String charged = withPayment(event("subscription.charged", sub, "active", paidTo, t + 100),
                "pay_OLD", 50_000, 1_180, t + 90).replace("\"plan_id\":\"plan_g\"", "\"plan_id\":\"plan_500\"");
        assertThat(charged).contains("\"plan_id\":\"plan_500\"");
        assertThat(webhook(charged, sign(charged), "evt_old1").body()).containsEntry("result", "UPDATED");
        // The month is credited: paid up to the charge's period end
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("paidUntil")))
                .isEqualTo(Instant.ofEpochSecond(paidTo));
        // Exactly one ledger row, at what Razorpay took (50000 paise), and nothing refunded
        assertThat(count("subscription_payments")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT amount_paise FROM subscription_payments WHERE external_id = 'pay_OLD'",
                Long.class)).isEqualTo(50_000L);
        assertThat(count("subscription_payments WHERE kind = 'REFUND'")).isZero();
        assertThat(count("subscription_refunds_due")).isZero();
        // The same charge again (another event id): still one row, still nothing refunded
        assertThat(webhook(charged, sign(charged), "evt_old2").status()).isEqualTo(200);
        assertThat(count("subscription_payments")).isEqualTo(1);
        assertThat(count("subscription_refunds_due")).isZero();
    }

    @Test
    void aRefundThatArrivesBeforeItsChargeIsRecordedWithIt() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long t = TUESDAY_10_00.getEpochSecond();
        // The refund first (the charge's webhook still being retried by Razorpay)
        String refund = refund("rfnd_EARLY", "pay_LATE", 20_000, t + 50);
        assertThat(webhook(refund, sign(refund), "evt_r1").status()).isEqualTo(200);
        assertThat(count("subscription_payments")).isZero();
        String charged = withPayment(event("subscription.charged", sub, "active",
                TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond(), t + 100), "pay_LATE", 99_900, 1_180, t + 40);
        webhook(charged, sign(charged), "evt_r2");
        assertThat(jdbc.queryForObject("SELECT amount_paise FROM subscription_payments WHERE external_id = "
                + "'rfnd_EARLY'", Long.class)).isEqualTo(-20_000L);
        assertThat(count("subscription_refunds_waiting")).isZero();
    }

    @Test
    void aChargeOnTheAppsSubscriptionIsMarkedAsPaidInTheApp() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        // As the Play Store app's checkout leaves it: Razorpay picked in the app (Google's user choice billing)
        jdbc.update("UPDATE salon_subscriptions SET app_billing_subscription_id = ? WHERE shop_id = ?", sub, salon);
        long t = TUESDAY_10_00.getEpochSecond();
        String charged = withPayment(event("subscription.charged", sub, "active",
                TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond(), t + 100), "pay_APP", 99_900, 1_180, t + 90);
        assertThat(webhook(charged, sign(charged), "evt_a1").status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT source FROM subscription_payments WHERE external_id = 'pay_APP'",
                String.class)).isEqualTo("APP_RAZORPAY");
    }

    // ---------- lapsing ----------

    @Test
    void aLapsedSalonIsHiddenAndTakesNoNewBookingsButKeepsItsBookingsUntilItPays() {
        approve();
        UUID haircut = id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 15000),
                owner));
        UUID raju = barber("Raju", List.of(haircut));
        assertThat(raju).isNotNull();
        // Day 32: the trial ended two days ago, still in its grace: bookable. A booking for the day after the grace
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(32)));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "GRACE");
        UUID booking = id(book(at(LocalDate.of(2026, 12, 14), "12:00"), haircut));

        // Sun 13 Dec 23:59, the grace's last day: still visible
        CLOCK.set(HIDDEN.minusSeconds(60));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "GRACE");
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).rawBody()).hasSize(1);
        assertThat(onlineBookings.open(salon)).isTrue();
        String byCode = "/salons/by-code/" + jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?",
                Long.class, salon);
        assertThat(get(byCode, customer).body()).isEqualTo(Map.of("id", salon.toString()));
        jdbc.update("UPDATE shops SET link_code = '87v5vig' WHERE id = ?", salon);
        assertThat(get("/salons/by-code/87v5vig", customer).body()).isEqualTo(Map.of("id", salon.toString()));
        // Midnight: hidden
        CLOCK.set(HIDDEN.plusSeconds(1));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "HIDDEN");
        List<?> near = (List<?>) get("/salons?lat=17.466&lng=78.365", customer).rawBody();
        assertThat(near).isEmpty();
        assertThat(onlineBookings.open(salon)).as("nobody tells its owner it is open for bookings").isFalse();
        assertThat(get("/salons/" + salon, customer).body()).containsEntry("notTakingBookings", true);
        // Its number (clozest.in/?from=) finds nothing while hidden, as the list
        Reply hiddenCode = get(byCode, customer);
        assertThat(hiddenCode.status()).isEqualTo(404);
        assertThat(hiddenCode.code()).isEqualTo("SALON_NOT_FOUND");
        assertThat(get("/salons/by-code/87v5vig", customer).code()).isEqualTo("SALON_NOT_FOUND");
        Reply refused = book(at(LocalDate.of(2026, 12, 15), "12:00"), haircut);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("SALON_NOT_BOOKABLE");
        // The booking made before stays, and its customer may still move it (only new bookings stop)
        assertThat(jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String.class, booking))
                .isEqualTo("CONFIRMED");
        Reply times = get("/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-15&moving="
                + booking, customer);
        assertThat(times.status()).as(times.text()).isEqualTo(200);
        Reply moved = post("/bookings/" + booking + "/reschedule",
                Map.of("startAt", at(LocalDate.of(2026, 12, 15), "13:00").toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);

        // It pays: findable again at once
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        long paidTo = CLOCK.instant().plus(Duration.ofDays(30)).getEpochSecond();
        String charged = event("subscription.charged", sub, "active", paidTo, CLOCK.instant().getEpochSecond());
        webhook(charged, sign(charged), "evt_pay");
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).rawBody()).hasSize(1);
        assertThat(get("/salons/" + salon, customer).body()).containsEntry("notTakingBookings", false);
        assertThat(get(byCode, customer).body()).isEqualTo(Map.of("id", salon.toString()));
        assertThat(book(at(LocalDate.of(2026, 12, 15), "12:00"), haircut).status()).isEqualTo(201);
    }

    @Test
    void ownersAreToldAWeekBeforeAtTheEndAndWhenHiddenEachOnce() {
        approve();
        Instant end = TUESDAY_10_00.plus(Duration.ofDays(30));
        CLOCK.set(end.minus(Duration.ofDays(8)));
        assertThat(notices.runOnce()).isZero();
        CLOCK.set(end.minus(Duration.ofDays(7)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(notices.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDING' AND user_id = '" + owner + "'"))
                .isEqualTo(1);
        // A trial salon that hasn't picked a plan is asked to pick one (no price named)
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDING' AND body = 'Pick your plan and set up "
                + "AutoPay in Clozest so customers can keep booking you. Your first payment is on 10 Dec 2026, or on "
                + "the day you set up AutoPay if that''s later.'"))
                .as(String.valueOf(jdbc.queryForList("SELECT body FROM notification_jobs "
                        + "WHERE type = 'SUBSCRIPTION_ENDING'"))).isEqualTo(1);
        CLOCK.set(end.plusSeconds(60));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDED'")).isEqualTo(1);
        // "Pay by" names the grace's last day: hidden from midnight starting the day after
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDED' AND body LIKE '%by 13 Dec 2026, or "
                + "customers won''t find your salon from the next day.'")).isEqualTo(1);
        // Neha's 1b: no plan picked, so none is named or priced at the end either
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDED' AND title = 'Your free trial has ended' "
                + "AND body = 'Pick your plan and pay in Clozest by 13 Dec 2026, or customers won''t find your salon "
                + "from the next day.'")).as(String.valueOf(jdbc.queryForList("SELECT body FROM notification_jobs "
                        + "WHERE type = 'SUBSCRIPTION_ENDED'"))).isEqualTo(1);
        // The grace's last day, evening: still not hidden, nothing new
        CLOCK.set(HIDDEN.minus(Duration.ofHours(4)));
        assertThat(notices.runOnce()).isZero();
        // Hidden from midnight; told the next morning (no messages at night)
        CLOCK.set(HIDDEN.plus(Duration.ofHours(10)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(notices.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_HIDDEN'")).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_HIDDEN' AND body = 'Your salon is hidden on "
                + "Clozest and takes no new online bookings. Pick your plan and pay in Clozest to show it again. "
                + "Bookings already made stay.'")).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type LIKE 'SUBSCRIPTION_%' AND (body LIKE '%Clozest Grow%' "
                + "OR body LIKE '%₹%')")).as("no plan pushed on a salon that picked none").isZero();
        // The helper is never told: only the owner pays
        assertThat(count("notification_jobs WHERE type LIKE 'SUBSCRIPTION_%' AND user_id = '" + helper + "'"))
                .isZero();
    }

    @Test
    void aTrialSalonThatPickedAPlanIsToldThatPlanAndItsPriceAtTheEndAndWhenHidden() {
        approve();
        // A checkout for Pro opened in the trial and never approved: the plan was picked, AutoPay isn't running
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = 'sub_PICKED', subscription_made_at = ?, "
                + "razorpay_status = 'CREATED', plan = 'PRO' WHERE shop_id = ?", Timestamp.from(TUESDAY_10_00), salon);
        Instant end = TUESDAY_10_00.plus(Duration.ofDays(30));
        CLOCK.set(end.plusSeconds(60));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDED' AND body = 'Pay ₹1,999 for Clozest Pro "
                + "in Clozest by 13 Dec 2026, or customers won''t find your salon from the next day.'"))
                .as(String.valueOf(jdbc.queryForList("SELECT body FROM notification_jobs"))).isEqualTo(1);
        CLOCK.set(HIDDEN.plus(Duration.ofHours(10)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_HIDDEN' AND body = 'Your salon is hidden on "
                + "Clozest and takes no new online bookings. Pay for Clozest Pro (₹1,999 a month) in Clozest to show it "
                + "again. Bookings already made stay.'")).isEqualTo(1);
    }

    @Test
    void noMessagesAtNightNorWithAutoPayOnAndASalonThatSkippedStepsGetsOnlyTheLatest() {
        approve();
        Instant end = TUESDAY_10_00.plus(Duration.ofDays(30));
        // 22:30 in India: nothing
        CLOCK.set(LocalDate.ofInstant(end, INDIA).atTime(22, 30).atZone(INDIA).toInstant().plus(Duration.ofDays(5)));
        assertThat(notices.runOnce()).isZero();
        // Next morning, already hidden: only "hidden"
        CLOCK.set(LocalDate.ofInstant(end, INDIA).atTime(10, 0).atZone(INDIA).toInstant().plus(Duration.ofDays(6)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_HIDDEN'")).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type IN ('SUBSCRIPTION_ENDING', 'SUBSCRIPTION_ENDED')")).isZero();

        // Another salon with AutoPay on: never told
        UUID other = UUID.randomUUID();
        UUID otherOwner = person("9000000003");
        TestData.salon(jdbc, other, otherOwner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", other);
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, razorpay_status, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', now(), now())", other,
                Timestamp.from(CLOCK.instant().minus(Duration.ofHours(12))), Timestamp.from(CLOCK.instant().plus(
                        Duration.ofDays(2))));
        assertThat(notices.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE user_id = '" + otherOwner + "'")).isZero();
    }

    // ---------- admin ----------

    @Test
    void theTeamSeesItAndASuperAdminCanEndOnlyATestSalonsTrial() {
        approve();
        assertThat(get("/admin/shops/" + salon + "/subscription", boss).body()).containsEntry("state", "TRIAL")
                .containsEntry("canPay", false).containsEntry("testSalon", false);
        assertThat(post("/admin/shops/" + salon + "/subscription/end-trial", null, boss).code())
                .isEqualTo("NOT_A_TEST_SALON");

        UUID agent = person("9000000008");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", owner);
        assertThat(get("/admin/shops/" + salon + "/subscription", boss).body()).containsEntry("testSalon", true);
        // The reviewer opened the payment screen during the trial (first charge: the trial's end)
        String early = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        assertThat(post("/admin/shops/" + salon + "/subscription/end-trial", null, agent).code())
                .isEqualTo("SUPER_ADMIN_ONLY");
        Reply ended = post("/admin/shops/" + salon + "/subscription/end-trial", null, boss);
        assertThat(ended.status()).as(ended.text()).isEqualTo(200);
        assertThat(ended.body()).containsEntry("state", "GRACE");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "GRACE")
                .containsEntry("canPay", true);
        assertThat(count("shop_events WHERE shop_id = '" + salon + "' AND note LIKE 'Test salon%'")).isEqualTo(1);
        // That checkout is dropped and cancelled at Razorpay (the reviewer can't approve the old one later); paying now
        // makes a new subscription charged today, not on the old trial's end
        assertThat(CANCELLED).containsExactly(early);
        Reply now = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(now.body().get("subscriptionId")).isNotEqualTo(early);
        assertThat((String) now.body().get("description")).contains("first payment today");
        assertThat(RAZORPAY_BODIES.get(RAZORPAY_BODIES.size() - 1)).doesNotContain("start_at");
    }

    // ---------- 30 more free days (FreeDays), and what Clozest brought ----------

    @Test
    void thirtyMoreFreeDaysOnceASalonWithProTheMessagesAndTheTimelineFollowing() {
        assertThat(freeDays().code()).isEqualTo("SUBSCRIPTION_NOT_STARTED");
        approve();
        assertThat(freeDays().body()).containsEntry("newCustomers", 0).containsEntry("trialEndsAt", "2026-12-10T04:30:00Z")
                .containsEntry("until", "2027-01-09T04:30:00Z").doesNotContainKey("autoPay").containsEntry("blocked", null)
                .containsEntry("given", null);
        UUID agent = person("9000000010");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(give(Map.of("reason", "No new customer yet"), agent).code()).isEqualTo("SUPER_ADMIN_ONLY");
        assertThat(get(FREE_DAYS + salon + "/subscription/free-days", agent).code()).isEqualTo("SUPER_ADMIN_ONLY");
        assertThat(give(Map.of("reason", "no"), boss).code()).isEqualTo("VALIDATION_FAILED");
        // A payment screen he opened and left: nobody can approve it after an hour, and it goes
        String open = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        subscriptionEntity = "{\"status\":\"expired\"}";
        // A week before the end he is asked to pay; then the days are given
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(23)));
        assertThat(notices.runOnce()).isEqualTo(1);
        Reply given = give(Map.of("reason", "No new customer yet"), boss);
        assertThat(given.status()).as(given.text()).isEqualTo(200);
        assertThat(given.body()).containsEntry("trialEndsAt", "2027-01-09T04:30:00Z").containsEntry("blocked", "ALREADY_GIVEN");
        assertThat(given.text()).contains("\"by\":\"Prem\"").contains("No new customer yet");
        assertThat(CANCELLED).containsExactly(open);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FREE_DAYS' AND user_id = '" + owner + "' AND title = '30 more free "
                + "days' AND body = 'Your free trial now ends on 9 Jan 2027. Nothing to pay before then.'")).isEqualTo(1);
        assertThat(count("shop_events WHERE note = '30 more free days given by a super admin, to 9 Jan 2027: No new customer yet. "
                + "New customers through Clozest: 0 (booked online 0: came 0, missed 0, of them never started 0, cancelled by the salon 0, by "
                + "customers 0, to come 0)'")).isEqualTo(1);
        assertThat(give(Map.of("reason", "Once more, please"), boss).code()).isEqualTo("ALREADY_GIVEN");
        // The old end passes: still the trial, with Pro; the week before the new one he is asked again
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(35)));
        Map<String, Object> view = get("/shops/me/subscription", owner).body();
        assertThat(view).containsEntry("state", "TRIAL");
        assertThat(String.valueOf(view.get("plans"))).contains("plan=PRO");
        assertThat(notices.runOnce()).isZero();
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(53)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDING' AND title = 'Your free trial ends on 9 Jan 2027'")).isEqualTo(1);
    }

    @Test
    void withNewCustomersOnlyWithASecondReasonAndTheMessagesSayHowManyCame() {
        approve();
        UUID haircut = id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 15000), owner));
        UUID raju = barber("Raju", List.of(haircut));
        UUID asha = person("9000000102");
        visit(raju, asha, "COMPLETED", 3);
        visit(raju, asha, "COMPLETED", 5);      // the same person again
        visit(raju, helper, "COMPLETED", 4);    // works there
        visit(raju, customer, "NO_SHOW", 4);    // never came
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(23)));
        assertThat(freeDays().body()).containsEntry("newCustomers", 1).containsEntry("bookings", Map.of("made", 3, "came", 2, "missed", 1,
                "neverStarted", 0, "cancelledBySalon", 0, "cancelledByCustomer", 0, "toCome", 0));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDING' AND body LIKE '1 person booked you on Clozest for the first "
                + "time. Pick your plan and set up AutoPay%'")).isEqualTo(1);
        visit(raju, customer, "COMPLETED", 6);
        jdbc.update("UPDATE salon_subscriptions SET notice_level = 0, notice_for = NULL");
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", owner);
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDING' AND body LIKE 'Clozest पर 2 लोगों ने % बुक किया। Clozest में%'"))
                .as(String.valueOf(jdbc.queryForList("SELECT body FROM notification_jobs WHERE type = 'SUBSCRIPTION_ENDING'"))).isEqualTo(1);
        Reply refused = give(Map.of("reason", "He asked for it"), boss);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("HAS_NEW_CUSTOMERS");
        assertThat(refused.text()).contains("\"newCustomers\":2");
        assertThat(give(Map.of("reason", "He asked for it", "overrideReason", "x"), boss).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(count("salon_free_days")).isZero();
        Reply given = give(Map.of("reason", "He asked for it", "overrideReason", "His shop was flooded for two weeks"), boss);
        assertThat(given.status()).as(given.text()).isEqualTo(200);
        assertThat(count("salon_free_days WHERE new_customers = 2 AND override_reason LIKE 'His shop%'")).isEqualTo(1);
        assertThat(count("shop_events WHERE note LIKE '%Given all the same: His shop was flooded%'")).isEqualTo(1);
    }

    @Test
    void anAutoPayApprovedForTheOldDayStopsFirstAndItsFirstPaymentNamesHowManyCame() {
        approve();
        String sub = autoPayOn();
        UUID raju = barber("Raju", List.of(id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 15000),
                owner))));
        visit(raju, customer, "COMPLETED", 3);
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(27)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FIRST_CHARGE' AND body LIKE '1 person booked you on Clozest for the "
                + "first time. Your free trial ends on 10 Dec 2026: Clozest Grow, ₹999,%'")).isEqualTo(1);
        jdbc.update("DELETE FROM appointments");
        assertThat(freeDays().body()).containsEntry("blocked", "AUTOPAY_ON");
        assertThat(give(Map.of("reason", "No new customer yet"), boss).code()).isEqualTo("AUTOPAY_ON");
        assertThat(CANCELLED).as("this tool stops nothing").isEmpty();
        // Our team stops it with its own button; Razorpay doesn't answer: not yet
        cancelStatus = 500;
        stopAutoPay();
        subscriptionEntity = "{\"status\":\"authenticated\"}";
        assertThat(give(Map.of("reason", "No new customer yet"), boss).code()).isEqualTo("AUTOPAY_STOPPING");
        cancelStatus = 200;
        assertThat(subscriptions.retryCancellations(10)).isEqualTo(1);
        assertThat(CANCELLED).containsExactly(sub);
        Reply given = give(Map.of("reason", "No new customer yet"), boss);
        assertThat(given.status()).as(given.text()).isEqualTo(200);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "TRIAL");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FREE_DAYS' AND body = 'Your free trial now ends on 9 Jan 2027. Nothing "
                + "to pay before then.'")).isEqualTo(1);
        // He sets it up again: charged on the new day
        String again = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        assertThat(again).isNotEqualTo(sub);
        assertThat(RAZORPAY_BODIES.get(RAZORPAY_BODIES.size() - 1)).contains("" + Instant.parse("2027-01-09T04:30:00Z").getEpochSecond());
    }

    @Test
    void aSalonHiddenForNotPayingIsFoundAgainAtOnceForThirtyFullDays() {
        approve();
        barber("Raju", List.of(id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 15000), owner))));
        Instant later = HIDDEN.plus(Duration.ofDays(10));
        CLOCK.set(later);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).rawBody()).isEmpty();
        assertThat(freeDays().body()).containsEntry("until", later.plus(Duration.ofDays(30)).toString());
        assertThat(give(Map.of("reason", "Trial ran out while nobody could book"), boss).status()).isEqualTo(200);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "TRIAL");
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).rawBody()).hasSize(1);
    }

    @Test
    void notForOneThatPaidOrWhosePaymentIsDueNowOrThatClosed() {
        approve();
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = 'sub_DUE', razorpay_status = 'AUTHENTICATED', "
                + "subscription_made_at = ?", Timestamp.from(TUESDAY_10_00));
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(30)).plusSeconds(60));
        assertThat(give(Map.of("reason", "No new customer yet"), boss).code()).isEqualTo("PAYMENT_ON_ITS_WAY");
        jdbc.update("UPDATE salon_subscriptions SET razorpay_status = 'ACTIVE', paid_until = trial_ends_at + interval '30 days'");
        assertThat(give(Map.of("reason", "No new customer yet"), boss).code()).isEqualTo("ALREADY_PAID");
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = NULL, razorpay_status = NULL, paid_until = NULL");
        jdbc.update("UPDATE shops SET status = 'CLOSED' WHERE id = ?", salon);
        assertThat(give(Map.of("reason", "No new customer yet"), boss).code()).isEqualTo("SALON_CLOSED");
        assertThat(count("salon_free_days")).isZero();
    }

    // Neha's cases: what Razorpay takes and when, around the moment the days are given. The trial ended on 10 December, 10:00 in India

    static final Instant TRIAL_OVER = TUESDAY_10_00.plus(Duration.ofDays(30));

    @Test
    void aFailedFirstPaymentRazorpayTriesAgainMustStopFirstAndOnePaidJustBeforeIsOurTeamsToGiveBack() {
        jdbc.update("UPDATE users SET email = 'boss@example.com', email_verified_at = now() WHERE id = ?", boss);
        approve();
        String sub = autoPayOn();
        CLOCK.set(TRIAL_OVER.plusSeconds(60));
        String failed = event("subscription.pending", sub, "pending", 0, CLOCK.instant().getEpochSecond());
        webhook(failed, sign(failed), "evt_f1");
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("AUTOPAY_ON");
        // The next day Razorpay takes the Rs 999 at 10:58, our team stops AutoPay at 11:00, and the message comes at 11:05
        CLOCK.set(TRIAL_OVER.plus(Duration.ofHours(25)));
        long made = CLOCK.instant().getEpochSecond() - 120;
        stopAutoPay();
        assertThat(CANCELLED).containsExactly(sub);
        long paidTo = made + 31 * 86_400L;
        invoices = invoice("pay_JUST", paidTo);
        assertThat(give(NO_CUSTOMER, boss).code()).as("Razorpay has it, we don't").isEqualTo("PAYMENT_ON_ITS_WAY");
        assertThat(count("salon_free_days")).isZero();
        // Razorpay's own list was behind too: the days are given, then it comes
        invoices = "{\"items\":[]}";
        assertThat(give(NO_CUSTOMER, boss).status()).isEqualTo(200);
        CapturingSenders.ALERTS.clear();
        CLOCK.advance(Duration.ofMinutes(5));
        String charged = withPayment(event("subscription.charged", sub, "cancelled", paidTo, CLOCK.instant().getEpochSecond(), salon),
                "pay_JUST", 99_900, 1_180, made);
        assertThat(webhook(charged, sign(charged), "evt_f2").body()).containsEntry("result", "CREDITED");
        assertPaidForFreeDays("pay_JUST", "\u20b9999 paid on 11 Dec 2026 with Razorpay, free until 10 Jan 2027");
        CapturingSenders.Email mail = waitForAlert(1);
        assertThat(mail.subject()).isEqualTo("Clozest security: give a salon its money back");
        assertThat(mail.body()).contains("\u20b9999 paid on 11 Dec 2026").contains("pay_JUST").contains("Give the whole amount back");
        // The same payment told again: once on the list, one email
        webhook(charged, sign(charged), "evt_f3");
        quietFor(Duration.ofMillis(300));
        assertThat(CapturingSenders.ALERTS).hasSize(1);
        // Given back in Razorpay's dashboard, then marked done
        assertThat(post("/admin/subscriptions/by-hand/PAID_FOR_FREE_DAYS/pay_JUST/done", Map.of("note", "Given back in Razorpay"), boss)
                .status()).isLessThan(300);
        assertThat(get("/admin/subscriptions/by-hand", boss).text()).doesNotContain("pay_JUST");
    }

    @Test
    void oneMadeAfterTheStopIsStillGivenBackByItselfAndNotTwice() {
        approve();
        String sub = autoPayOn();
        CLOCK.set(TRIAL_OVER.plus(Duration.ofHours(25)));
        stopAutoPay();
        assertThat(give(NO_CUSTOMER, boss).status()).isEqualTo(200);
        long made = CLOCK.instant().getEpochSecond() + 60;
        CLOCK.advance(Duration.ofMinutes(5));
        String charged = withPayment(event("subscription.charged", sub, "active", made + 31 * 86_400L, made, salon), "pay_AFTER", 99_900,
                1_180, made);
        assertThat(webhook(charged, sign(charged), "evt_g1").body()).containsEntry("result", "REFUNDING_AFTER_STOP");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_AFTER' AND amount_paise = 99900")).isEqualTo(1);
        assertThat(count("payment_attention")).isZero();
    }

    @Test
    void whilePaymentScreenIsOpenOrOpeningAndOnePaidAMinuteAgo() {
        approve();
        CLOCK.set(TRIAL_OVER.plus(Duration.ofDays(6)));
        jdbc.update("UPDATE salon_subscriptions SET creating_since = ?", Timestamp.from(CLOCK.instant().minusSeconds(5)));
        assertThat(give(NO_CUSTOMER, boss).code()).as("Razorpay is being asked for it").isEqualTo("PAYMENT_SCREEN_OPEN");
        jdbc.update("UPDATE salon_subscriptions SET creating_since = NULL");
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        CLOCK.advance(Duration.ofMinutes(69));
        assertThat(freeDays().body()).containsEntry("blocked", "PAYMENT_SCREEN_OPEN");
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PAYMENT_SCREEN_OPEN");
        // He paid Rs 999 at the last minute and neither his phone nor Razorpay's message told us
        CLOCK.advance(Duration.ofMinutes(2));
        assertThat(freeDays().body()).containsEntry("blocked", null);
        invoices = invoice("pay_QUIET", CLOCK.instant().getEpochSecond() + 31 * 86_400L);
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PAYMENT_ON_ITS_WAY");
        // Approved, not charged yet: kept, so "Stop AutoPay" can stop it
        invoices = "{\"items\":[]}";
        subscriptionEntity = "{\"status\":\"authenticated\"}";
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PAYMENT_ON_ITS_WAY");
        assertThat(count("salon_subscriptions WHERE razorpay_status = 'AUTHENTICATED' AND razorpay_subscription_id = '" + sub + "'"))
                .isEqualTo(1);
        assertThat(count("salon_free_days")).isZero();
        stopAutoPay();
        assertThat(CANCELLED).containsExactly(sub);
        assertThat(give(NO_CUSTOMER, boss).status()).isEqualTo(200);
    }

    @Test
    void aPaymentWhoseMessageWasLostADayAgoIsFoundAtRazorpayAndRazorpaySilentGivesNothing() {
        approve();
        String sub = autoPayOn();
        CLOCK.set(TRIAL_OVER.plus(Duration.ofHours(30)));
        assertThat(give(NO_CUSTOMER, boss).code()).as("a day late: on all the same").isEqualTo("AUTOPAY_ON");
        long made = TRIAL_OVER.getEpochSecond();
        stopAutoPay();
        invoices = invoice("pay_LOST2", made + 31 * 86_400L);
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PAYMENT_ON_ITS_WAY");
        invoices = "not json";
        Reply silent = give(NO_CUSTOMER, boss);
        assertThat(silent.status()).isEqualTo(503);
        assertThat(silent.code()).isEqualTo("PAYMENTS_UNAVAILABLE");
        assertThat(count("salon_free_days")).isZero();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FREE_DAYS'")).isZero();
        assertThat(count("salon_subscriptions WHERE trial_ends_at = '" + TRIAL_OVER + "'")).isEqualTo(1);
        // The payment is told after all: it has paid
        String charged = withPayment(event("subscription.charged", sub, "cancelled", made + 31 * 86_400L, made, salon), "pay_LOST2", 99_900,
                1_180, made);
        webhook(charged, sign(charged), "evt_h1");
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("ALREADY_PAID");
        assertThat(count("payment_attention")).as("no free days: nothing to give back").isZero();
    }

    @Test
    void whileAPlanChangeWaitsOrGooglePlayRunsNothingIsGiven() {
        approve();
        // Grow's AutoPay cancelled in the UPI app; the change to Pro (Rs 1,999, first on the old day) still waits
        jdbc.update("INSERT INTO salon_plan_changes (id, shop_id, from_plan, to_plan, status, amount_paise, days_left, cycle_days, period_end, "
                + "subscription_id, created_at, updated_at) VALUES (?, ?, 'GROW', 'PRO', 'OPEN', 0, 0, 0, ?, 'sub_CHANGE', ?, ?)",
                UUID.randomUUID(), salon, Timestamp.from(TRIAL_OVER), Timestamp.from(TUESDAY_10_00), Timestamp.from(TUESDAY_10_00));
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PLAN_CHANGE_WAITING");
        jdbc.update("DELETE FROM salon_plan_changes");
        jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = 'play-tok-1', play_auto_renewing = true, play_expires_at = ?",
                Timestamp.from(TRIAL_OVER));
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("GOOGLE_PLAY_ON");
        // A slow way to pay: Google told us of it, it may still go through, and it has no end yet
        jdbc.update("UPDATE salon_subscriptions SET play_auto_renewing = false, play_expires_at = NULL, play_state = 'SUBSCRIPTION_STATE_PENDING'");
        assertThat(freeDays().body()).containsEntry("blocked", "GOOGLE_PLAY_PENDING");
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("GOOGLE_PLAY_PENDING");
        jdbc.update("UPDATE salon_subscriptions SET play_state = 'SUBSCRIPTION_STATE_EXPIRED', play_expires_at = ?", Timestamp.from(TUESDAY_10_00));
        assertThat(give(NO_CUSTOMER, boss).status()).as("over at Google").isEqualTo(200);
    }

    @Test
    void aPaymentScreenMadeAtThatVeryMomentNeverKeepsTheOldDay() throws Exception {
        approve();
        razorpayDelayMs = 3000;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<Reply> tap = pool.submit(() -> post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner));
        Thread.sleep(500);
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PAYMENT_SCREEN_OPEN");
        // A server so slow that its mark is over 30 s old: given, and what it made for 10 December is never offered
        jdbc.update("UPDATE salon_subscriptions SET creating_since = creating_since - interval '40 seconds'");
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(give(NO_CUSTOMER, boss).status()).isEqualTo(200);
        assertThat(count("salon_subscriptions WHERE creating_since IS NOT NULL")).isZero();
        Reply r = tap.get(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(r.code()).isEqualTo("SUBSCRIPTION_CHANGED");
        assertThat(CANCELLED).containsExactly("sub_TEST" + NEXT_SUB.get());
    }

    // Neha's re-check (27 Dec, night): the first Rs 999 is taken and Razorpay's message never comes

    @Test
    void aPaymentWhoseMessageIsLostIsSaidBeforeAnybodyStopsAutoPayAndIsStillFoundAfterTheStop() {
        approve();
        String sub = autoPayOn();
        CLOCK.set(TRIAL_OVER.plus(Duration.ofHours(30)));
        long made = TRIAL_OVER.getEpochSecond();
        long paidTo = made + 31 * 86_400L;
        invoices = invoice("pay_GONE", paidTo);
        PAYMENTS.put("pay_GONE", payment("pay_GONE", made));
        assertThat(give(NO_CUSTOMER, boss).code()).as("before anybody is told to stop it").isEqualTo("PAYMENT_ON_ITS_WAY");
        // Our person stops it all the same: the salon's row forgets it, the check doesn't
        stopAutoPay();
        subscriptionEntity = "{\"id\":\"" + sub + "\",\"plan_id\":\"plan_g\",\"status\":\"cancelled\",\"notes\":{}}";
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("PAYMENT_ON_ITS_WAY");
        Reply checked = checkPayment();
        assertThat(checked.status()).as(checked.text()).isEqualTo(200);
        assertThat(checked.text()).contains("\"paymentId\":\"pay_GONE\"").contains("\"result\":\"CREDITED\"").contains("\"notAtRazorpay\":[]");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("paidUntil", Instant.ofEpochSecond(paidTo).toString());
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(1);
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("ALREADY_PAID");
        assertThat(count("payment_attention")).isZero();
        assertThat(count("subscription_refunds_due")).isZero();
        assertThat((List<?>) checkPayment().body().get("applied")).as("once").isEmpty();
        // One Razorpay made after the stop goes back by itself, found the same way
        long after = CLOCK.instant().getEpochSecond() + 60;
        invoices = invoice("pay_LATER", paidTo + 30 * 86_400L);
        PAYMENTS.put("pay_LATER", payment("pay_LATER", after));
        assertThat(checkPayment().text()).contains("\"result\":\"REFUNDING_AFTER_STOP\"");
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_LATER' AND reason = 'AFTER_STOP'")).isEqualTo(1);
    }

    @Test
    void aSubscriptionRazorpayDoesntKnowNeedsSomebodyWhoSearchedForIt() {
        approve();
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        CLOCK.advance(Duration.ofHours(2));
        UNKNOWN.add(sub);   // made while other keys were set
        Reply refused = give(NO_CUSTOMER, boss);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).as("trying again in a minute would never help").isEqualTo("NOT_AT_RAZORPAY");
        assertThat(refused.text()).contains(sub);
        assertThat(checkPayment().text()).contains("\"notAtRazorpay\":[\"" + sub + "\"]").contains("\"paidInvoices\":0");
        assertThat(give(searched("not an id"), boss).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(give(searched("sub_ANOTHER"), boss).code()).as("another one was searched for").isEqualTo("NOT_AT_RAZORPAY");
        assertThat(count("salon_free_days")).isZero();
        assertThat(give(searched(sub), boss).status()).isEqualTo(200);
        assertThat(count("shop_events WHERE note LIKE '%Searched for in Razorpay and not there: " + sub + "'")).isEqualTo(1);
    }

    @Test
    void theWordOfWhoSearchedNeverHidesWhatRazorpayKnowsOfAnother() {
        approve();
        stopped("sub_TESTKEYS", false);
        stopped("sub_REAL", false);
        UNKNOWN.add("sub_TESTKEYS");
        subscriptionEntity = "{\"status\":\"active\"}";
        assertThat(give(searched("sub_TESTKEYS"), boss).code()).isEqualTo("AUTOPAY_STOPPING");
        subscriptionEntity = "{\"status\":\"cancelled\"}";
        invoices = invoice("pay_REAL", TRIAL_OVER.getEpochSecond());
        assertThat(give(searched("sub_TESTKEYS"), boss).code()).isEqualTo("PAYMENT_ON_ITS_WAY");
        assertThat(count("salon_free_days")).isZero();
    }

    @Test
    void allQuestionsTogetherTakeTenSecondsAtMostAndNobodyWaitsForThem() throws Exception {
        approve();
        for (int i = 0; i < 5; i++) {
            stopped("sub_OLD" + i, true);
        }
        readDelayMs = 4_000;
        long began = System.nanoTime();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Reply> giving = pool.submit(() -> give(NO_CUSTOMER, boss));
            Thread.sleep(1_500);
            assertThat(READS.get()).isEqualTo(1);
            // A payment's message and the owner's taps take this row: it is free while Razorpay is asked
            assertThat(jdbc.queryForList("SELECT shop_id FROM salon_subscriptions WHERE shop_id = ? FOR UPDATE NOWAIT", UUID.class, salon)).hasSize(1);
            Reply slow = giving.get(20, TimeUnit.SECONDS);
            assertThat(slow.status()).isEqualTo(503);
            assertThat(slow.code()).isEqualTo("PAYMENTS_UNAVAILABLE");
        } finally {
            pool.shutdownNow();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - began)).isBetween(Duration.ofSeconds(9), Duration.ofSeconds(13));
        assertThat(count("salon_free_days")).isZero();
    }

    @Test
    void aPaymentToldWhileRazorpayIsAskedIsSeenBeforeAnythingIsGiven() {
        approve();
        CLOCK.set(TRIAL_OVER.plus(Duration.ofDays(1)));
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        CLOCK.advance(Duration.ofHours(2));
        long made = CLOCK.instant().getEpochSecond() - 60;
        String charged = withPayment(event("subscription.charged", sub, "active", made + 31 * 86_400L, made), "pay_NOW", 99_900, 1_180, made);
        List<Reply> told = new CopyOnWriteArrayList<>();
        subscriptionEntity = "{\"status\":\"created\"}";
        // Razorpay's list, read a moment before, has nothing; its message arrives before we have the answer
        MEANWHILE.set(() -> told.add(webhook(charged, sign(charged), "evt_n1")));
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("ALREADY_PAID");
        assertThat(told).extracting(Reply::status).as("not turned away").containsExactly(200);
        assertThat(count("salon_free_days")).isZero();
        assertThat(count("payment_attention")).isZero();
        assertThat(count("subscription_payments WHERE external_id = 'pay_NOW'")).isEqualTo(1);
    }

    @Test
    void twoClicksWhileRazorpayIsAskedGiveThemOnceAndAnythingElseThatChangedMeansLookAgain() {
        approve();
        stopped("sub_OLD", true);
        subscriptionEntity = "{\"status\":\"cancelled\"}";
        // The owner opens the payment screen and stops it again, all while we ask
        MEANWHILE.set(() -> {
            post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
            post("/shops/me/subscription/stop-autopay", null, owner);
        });
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("TRY_AGAIN");
        assertThat(count("salon_free_days")).isZero();
        List<Reply> second = new CopyOnWriteArrayList<>();
        MEANWHILE.set(() -> second.add(give(NO_CUSTOMER, boss)));
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("ALREADY_GIVEN");
        assertThat(second).extracting(Reply::status).containsExactly(200);
        assertThat(freeDays().body()).containsEntry("trialEndsAt", "2027-01-09T04:30:00Z");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FREE_DAYS'")).isEqualTo(1);
    }

    @Test
    void theDayToldAfterAStopIsTheLastOneCustomersFindTheSalonAndNoneOnceItIsHidden() {
        approve();
        String sub = autoPayOn();
        CLOCK.set(TRIAL_OVER.plusSeconds(60));
        String failed = event("subscription.pending", sub, "pending", 0, CLOCK.instant().getEpochSecond());
        webhook(failed, sign(failed), "evt_d1");
        CLOCK.set(TRIAL_OVER.plus(Duration.ofDays(1)));
        stopAutoPay();
        assertThat(told("SUBSCRIPTION_STOPPED_CLOZEST")).containsExactly("Clozest support stopped your salon's AutoPay, so nothing more is charged. "
                + "Your salon stays on Clozest until 13 Dec 2026; open Clozest to set up AutoPay again.");
        assertThat(get("/shops/me/subscription", owner).body()).as("the midnight that closes that day").containsEntry("hiddenFrom",
                "2026-12-13T18:30:00Z");
        // Hidden already: no day at all, in the owner's language too. The same when Razorpay or his UPI app stopped it
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = 'sub_LATE', razorpay_status = 'PENDING', razorpay_status_at = NULL");
        CLOCK.set(HIDDEN);
        String halted = event("subscription.halted", "sub_LATE", "halted", 0, CLOCK.instant().getEpochSecond());
        webhook(halted, sign(halted), "evt_d2");
        assertThat(told("SUBSCRIPTION_STOPPED")).containsExactly("AutoPay for your salon has stopped. Your salon is hidden on Clozest and takes no "
                + "new online bookings; open Clozest to pay and show it again.");
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", owner);
        stopAutoPay();
        assertThat(told("SUBSCRIPTION_STOPPED_CLOZEST")).hasSize(2).last().asString().contains("छिपा है").doesNotContain("2026");
    }

    @Test
    void whenNobodyIsCountedOurTeamSeesWhatBecameOfTheBookingsAndMayStillGiveTheDays() {
        approve();
        UUID raju = barber("Raju", List.of(id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 15000), owner))));
        for (int i = 0; i < 3; i++) {
            visit(raju, customer, "NO_SHOW", 3 + i);
        }
        visit(raju, customer, "CANCELLED_BY_SALON", 6);
        visit(raju, customer, "CANCELLED_BY_CUSTOMER", 7);
        visit(raju, customer, "CONFIRMED", 60);
        visit(raju, helper, "NO_SHOW", 5);   // works there
        // Two were closed by themselves, as nobody tapped Start; one the salon marked as missed
        jdbc.update("INSERT INTO appointment_events (appointment_id, happened_at, by_user, event, detail) SELECT id, now(), NULL, 'NO_SHOW', "
                + "'automatic' FROM appointments WHERE status = 'NO_SHOW' AND customer_id = ? ORDER BY starts_at LIMIT 2", customer);
        assertThat(freeDays().body()).containsEntry("newCustomers", 0).containsEntry("blocked", null).containsEntry("bookings", Map.of("made", 6,
                "came", 0, "missed", 3, "neverStarted", 2, "cancelledBySalon", 1, "cancelledByCustomer", 1, "toCome", 1));
        Reply given = give(NO_CUSTOMER, boss);
        assertThat(given.status()).as("it says why, it refuses nothing: " + given.text()).isEqualTo(200);
        assertThat(count("shop_events WHERE note LIKE '%New customers through Clozest: 0 (booked online 6: came 0, missed 3, of them never started 2, "
                + "cancelled by the salon 1,%'")).isEqualTo(1);
    }

    /** Nikhil's N11: his own one and 20 stopped ones, all made with other keys. */
    @Test
    void theSalonsOwnAndTwentyStoppedOnesCanAllBeSearchedFor() {
        approve();
        List<String> all = new ArrayList<>();
        all.add((String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId"));
        for (int i = 0; i < 20; i++) {
            stopped("sub_OLD" + i, true);
            all.add("sub_OLD" + i);
        }
        CLOCK.advance(Duration.ofHours(2));
        UNKNOWN.addAll(all);
        assertThat(give(NO_CUSTOMER, boss).code()).isEqualTo("NOT_AT_RAZORPAY");
        List<String> more = new ArrayList<>(all);
        more.add("sub_MORE");
        assertThat(give(Map.of("reason", "No new customer yet", "notAtRazorpay", more), boss).code()).isEqualTo("VALIDATION_FAILED");
        Reply given = give(Map.of("reason", "No new customer yet", "notAtRazorpay", all), boss);
        assertThat(given.status()).as(given.text()).isEqualTo(200);
    }

    /** Vikram's walk: notifications off, and the messages about money were in no list. */
    @Test
    void theOwnerFindsEveryMessageAboutMoneyInTheAppAndNobodyElseDoes() {
        approve();
        UUID barber = person("9000000003");
        TestData.member(jdbc, salon, barber, "BARBER");
        CLOCK.set(TUESDAY_10_00.plus(Duration.ofDays(23)));
        assertThat(notices.runOnce()).isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(give(NO_CUSTOMER, boss).status()).isEqualTo(200);
        Reply list = get("/me/notifications?app=partner", owner);
        List<String> types = ((List<?>) list.body().get("items")).stream().map(i -> String.valueOf(((Map<?, ?>) i).get("type"))).toList();
        assertThat(types).as(list.text()).startsWith("SUBSCRIPTION_FREE_DAYS", "SUBSCRIPTION_ENDING");
        assertThat(list.body()).containsEntry("unread", types.size());
        assertThat(get("/me/notifications?app=customer", owner).text()).doesNotContain("SUBSCRIPTION_");
        for (UUID other : List.of(helper, barber)) {
            assertThat(get("/me/notifications?app=partner", other).text()).doesNotContain("SUBSCRIPTION_");
        }
        assertThat(post("/me/notifications/read?app=partner", Map.of(), owner).status()).isEqualTo(204);
        assertThat(get("/me/notifications/unread-count?app=partner", owner).body()).containsEntry("unread", 0);
    }

    private Reply checkPayment() {
        return post("/admin/shops/" + salon + "/subscription/check-payment", null, boss);
    }

    private static Map<String, Object> searched(String subscription) {
        return Map.of("reason", "No new customer yet", "notAtRazorpay", List.of(subscription));
    }

    /** An AutoPay of this salon that was stopped before; confirmed: Razorpay said so. */
    private void stopped(String subscription, boolean confirmed) {
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at, confirmed_at) VALUES (?, ?, ?, ?)", subscription, salon,
                Timestamp.from(TUESDAY_10_00), confirmed ? Timestamp.from(TUESDAY_10_00) : null);
    }

    private static String payment(String id, long made) {
        return "{\"id\":\"" + id + "\",\"entity\":\"payment\",\"amount\":99900,\"currency\":\"INR\",\"status\":\"captured\",\"fee\":1180,\"tax\":180,"
                + "\"created_at\":" + made + "}";
    }

    private List<String> told(String type) {
        return jdbc.queryForList("SELECT body FROM notification_jobs WHERE type = ? ORDER BY created_at, id",
                String.class, type);
    }

    static final Map<String, Object> NO_CUSTOMER = Map.of("reason", "No new customer yet");

    private void stopAutoPay() {
        Reply r = post("/admin/shops/" + salon + "/subscription/stop-autopay", Map.of("reason", "For 30 more free days"), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private static String invoice(String paymentId, long paidTo) {
        return "{\"items\":[{\"id\":\"inv_F\",\"status\":\"paid\",\"payment_id\":\"" + paymentId + "\",\"billing_end\":" + paidTo + "}]}";
    }

    /** On the By hand list with what to give back, counted as always, never refunded by itself. */
    private void assertPaidForFreeDays(String paymentId, String detail) {
        assertThat(get("/admin/subscriptions/by-hand", boss).text()).contains("PAID_FOR_FREE_DAYS").contains(paymentId).contains(detail)
                .contains("Give the whole amount back");
        assertThat(count("subscription_refunds_due")).isZero();
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(1);
    }

    @Test
    void twoSuperAdminsAtOnceGiveThemOnce() throws Exception {
        approve();
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Reply> tap = () -> give(Map.of("reason", "No new customer yet"), boss);
            List<Reply> replies = new ArrayList<>();
            for (java.util.concurrent.Future<Reply> f : two.invokeAll(List.of(tap, tap))) {
                replies.add(f.get());
            }
            assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        } finally {
            two.shutdownNow();
        }
        assertThat(freeDays().body()).containsEntry("trialEndsAt", "2027-01-09T04:30:00Z");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FREE_DAYS'")).isEqualTo(1);
    }

    static final String FREE_DAYS = "/admin/shops/";

    private Reply freeDays() {
        return get(FREE_DAYS + salon + "/subscription/free-days", boss);
    }

    private Reply give(Map<String, Object> body, UUID who) {
        return post(FREE_DAYS + salon + "/subscription/free-days", body, who);
    }

    /** An online booking of this person, so many days after the approval. */
    private void visit(UUID barber, UUID who, String status, int day) {
        Instant at = TUESDAY_10_00.plus(Duration.ofDays(day)).plus(Duration.ofMinutes(count("appointments") * 40));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, ends_at, status, "
                + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, ?, ?, now(), now())", UUID.randomUUID(),
                salon, barber, who, "SB" + count("appointments") + day, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))),
                status, who);
    }

    // ---------- never two subscriptions, never hidden while "AutoPay on" ----------

    @Test
    void aCheckoutOvertakenWhileRazorpayAnswersIsNeverOfferedAndIsCancelled() throws Exception {
        approve();
        razorpayDelayMs = 1500;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<Reply> tap = pool.submit(() -> post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner));
        // Meanwhile the salon is handed over (or closed, or a later tap marks it): this checkout's mark is gone
        Thread.sleep(500);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> subscriptions.stopAutoPay(salon));
        jdbc.update("UPDATE salon_subscriptions SET creating_since = NULL");
        Reply r = tap.get(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(r.status()).as(r.text()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("SUBSCRIPTION_CHANGED");
        assertThat(CANCELLED).containsExactly("sub_TEST" + NEXT_SUB.get());
        assertThat(count("salon_subscriptions WHERE razorpay_subscription_id IS NOT NULL")).isZero();
        assertThat(count("razorpay_cancellations WHERE confirmed_at IS NULL")).as("none left to make").isZero();
    }

    @Test
    void afterAFailedAutoPayPayingAgainCancelsTheOldSubscriptionFirstAndNeverMakesTwo() {
        approve();
        String first = autoPayOn();
        long t = CLOCK.instant().getEpochSecond();
        // The first charge failed: Razorpay retries it; the owner is told and may pay another way
        String pending = event("subscription.pending", first, "pending", 0, t + 5);
        assertThat(webhook(pending, sign(pending), "evt_p").body()).containsEntry("result", "UPDATED");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "TRIAL")
                .containsEntry("autoPayFailed", true).containsEntry("canPay", true);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_FAILED'")).isEqualTo(1);

        // Razorpay can't cancel the old one right now: no new one is made
        cancelStatus = 500;
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).code()).isEqualTo("PAYMENTS_UNAVAILABLE");
        assertThat(RAZORPAY_BODIES).hasSize(1);
        // Once it can: the old one is cancelled, then the new one made
        cancelStatus = 200;
        Reply again = post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner);
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(CANCELLED).containsExactly(first);
        assertThat(RAZORPAY_BODIES).hasSize(2);
        assertThat(count("razorpay_cancellations WHERE confirmed_at IS NULL")).as("none left to make").isZero();
    }

    @Test
    void theCheckoutsAnswerNeverHidesALaterEventAndAnOverdueAutoPayIsTreatedAsUnpaid() {
        approve();
        String sub = autoPayOn();
        // Razorpay's "authenticated", stamped a second before the app's answer, still counts: the owner is told
        long t = CLOCK.instant().getEpochSecond();
        String authenticated = event("subscription.authenticated", sub, "authenticated", 0, t - 1);
        assertThat(webhook(authenticated, sign(authenticated), "evt_a").body()).containsEntry("result", "UPDATED");
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_AUTOPAY'")).isEqualTo(1);

        // The trial ended and no charge came (a lost webhook): AutoPay on until a day late, then treated as unpaid
        Instant end = TUESDAY_10_00.plus(Duration.ofDays(30));
        CLOCK.set(end.plus(Duration.ofHours(20)));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "AUTOPAY");
        CLOCK.set(end.plus(Duration.ofDays(1)).plusSeconds(60));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "GRACE")
                .containsEntry("autoPayFailed", true).containsEntry("canPay", true);
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDED' AND title = "
                + "'Your AutoPay payment didn''t go through'")).isEqualTo(1);
        // Paying again cancels the silent one first
        assertThat(post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).status()).isEqualTo(200);
        assertThat(CANCELLED).containsExactly(sub);
    }

    @Test
    void stoppingAutoPayForAClosingOrNewOwnerCancelsItAtRazorpayAndKeepsWhatWasPaid() {
        approve();
        String sub = autoPayOn();
        long paidTo = TUESDAY_10_00.plus(Duration.ofDays(61)).getEpochSecond();
        String charged = event("subscription.charged", sub, "active", paidTo, CLOCK.instant().getEpochSecond());
        webhook(charged, sign(charged), "evt_c");

        // Razorpay down at that moment: the cancellation waits, and the job makes it later
        cancelStatus = 500;
        Boolean stopped = new TransactionTemplate(transactionManager).execute(s -> subscriptions.stopAutoPay(salon));
        assertThat(stopped).isTrue();
        assertThat(CANCELLED).isEmpty();
        assertThat(count("razorpay_cancellations WHERE subscription_id = '" + sub + "'")).isEqualTo(1);
        Map<String, Object> after = get("/shops/me/subscription", owner).body();
        assertThat(after).containsEntry("state", "PAID");
        assertThat(after.get("razorpayStatus")).isNull();
        assertThat(Instant.parse((String) after.get("paidUntil"))).isEqualTo(Instant.ofEpochSecond(paidTo));
        cancelStatus = 200;
        notices.runOnce();
        assertThat(CANCELLED).containsExactly(sub);
        assertThat(count("razorpay_cancellations WHERE confirmed_at IS NULL")).as("none left to make").isZero();
        // Its later events find no salon; nothing changes
        String cancelled = event("subscription.cancelled", sub, "cancelled", 0, CLOCK.instant().getEpochSecond() + 9);
        assertThat(webhook(cancelled, sign(cancelled), "evt_x").body()).containsEntry("result", "UNKNOWN");
    }

    @Test
    void switchingHidingOnCountsEveryTrialFromThatDaySoNobodyIsHiddenWithoutWarning() {
        approve();
        // Approved long ago, while hiding was off: its trial ran out long before
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, bookable_until = ?, notice_level = 2",
                Timestamp.from(TUESDAY_10_00.minus(Duration.ofDays(60))),
                Timestamp.from(TUESDAY_10_00.minus(Duration.ofDays(57))));
        // A live salon approved by an older version: no row at all
        UUID older = UUID.randomUUID();
        TestData.salon(jdbc, older, person("9000000004"));
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true WHERE id = ?", older);
        jdbc.update("DELETE FROM subscription_enforcement");

        subscriptions.beginEnforcement();
        Map<String, Object> mine = get("/shops/me/subscription", owner).body();
        assertThat(mine).containsEntry("state", "TRIAL");
        assertThat(Instant.parse((String) mine.get("trialEndsAt"))).isEqualTo(TUESDAY_10_00.plus(Duration.ofDays(30)));
        assertThat(Instant.parse((String) mine.get("hiddenFrom"))).isEqualTo(HIDDEN);
        assertThat(count("salon_subscriptions WHERE notice_level = 0")).isEqualTo(2);
        assertThat(count("salon_subscriptions WHERE shop_id = '" + older + "'")).isEqualTo(1);

        // Once only: a server starting later changes nothing
        CLOCK.advance(Duration.ofDays(5));
        subscriptions.beginEnforcement();
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("trialEndsAt")))
                .isEqualTo(TUESDAY_10_00.plus(Duration.ofDays(30)));
    }

    @Test
    void twoServersStartingAtOnceMoveTheTrialsOnce() throws Exception {
        approve();
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, bookable_until = ?, notice_level = 2",
                Timestamp.from(TUESDAY_10_00.minus(Duration.ofDays(60))),
                Timestamp.from(TUESDAY_10_00.minus(Duration.ofDays(57))));
        jdbc.update("DELETE FROM subscription_enforcement");
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<?>> starts = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                starts.add(two.submit(() -> {
                    go.await();
                    subscriptions.beginEnforcement();
                    return null;
                }));
            }
            go.countDown();
            for (java.util.concurrent.Future<?> f : starts) {
                f.get(20, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            two.shutdown();
        }
        assertThat(count("subscription_enforcement")).isEqualTo(1);
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("trialEndsAt")))
                .isEqualTo(TUESDAY_10_00.plus(Duration.ofDays(30)));
        // One move: the reminders start once from the beginning, and a later start changes nothing
        assertThat(count("salon_subscriptions WHERE notice_level = 0")).isEqualTo(1);
        CLOCK.advance(Duration.ofDays(5));
        subscriptions.beginEnforcement();
        assertThat(Instant.parse((String) get("/shops/me/subscription", owner).body().get("trialEndsAt")))
                .isEqualTo(TUESDAY_10_00.plus(Duration.ofDays(30)));
    }

    @Test
    void aPlanChangeFromThePlayStoreAppIsRefusedWhileGooglePlayIsntSetUp() {
        approve();
        // No Google Play settings here: nothing paid in the app could be reported to Google
        Reply r = post("/shops/me/subscription/plan?app=play", Map.of("plan", "PRO",
                "externalTransactionToken", "ext-token-ABCDEFGHIJ"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(503);
        assertThat(r.code()).isEqualTo("IN_APP_PAYMENTS_OFF");
        assertThat(count("salon_plan_changes")).isZero();
        // The website's change (no token) goes on as before (here: no AutoPay yet)
        assertThat(post("/shops/me/subscription/plan", Map.of("plan", "PRO"), owner).code())
                .isEqualTo("PLAN_CHANGE_NEEDS_AUTOPAY");
    }

    @Test
    void withPaymentsSetUpTheViewSaysUnpaidSalonsAreHidden() {
        approve();
        // Razorpay's keys and plans are set here (PaymentsReady): hiding applies (see aLapsedSalonIsHidden...)
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("enforced", true)
                .containsEntry("paymentsReady", true);
    }

    // ---------- helpers ----------

    /** Hidden from (trial end Thu 10 Dec 10:00 + 3 days, to the next midnight in India). */
    static final Instant HIDDEN = SubscriptionStore.bookableAfter(TUESDAY_10_00.plus(Duration.ofDays(30)));

    /** The owner opens the checkout and approves AutoPay (its signed answer); returns the subscription's id. */
    private String autoPayOn() {
        String sub = (String) post("/shops/me/subscription/checkout", Map.of("plan", "GROW"), owner).body().get("subscriptionId");
        Reply ok = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_1",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_1|" + sub)), owner);
        assertThat(ok.body()).as(ok.text()).containsEntry("state", "AUTOPAY");
        return sub;
    }

    private void approve() {
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT' WHERE id = ?", salon);
        Reply r = post("/admin/shops/" + salon + "/approve", Map.of("version", version()), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
    }

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
    }

    private UUID barber(String name, List<UUID> services) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", services), owner);
        List<Map<String, Object>> week = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            week.add(Map.of("weekday", day, "start", "10:00", "end", "21:00"));
        }
        put("/salon/staff/" + id + "/hours", Map.of("version", s.body().get("version"), "hours", week), owner);
        return id;
    }

    private Reply book(Instant start, UUID service) {
        return call(HttpMethod.POST, "/bookings", Map.of("salonId", salon.toString(), "serviceIds", List.of(service),
                "startAt", start.toString()), customer, UUID.randomUUID());
    }

    private static Instant at(LocalDate day, String hhmm) {
        return day.atTime(LocalTime.parse(hhmm)).atZone(INDIA).toInstant();
    }

    private static String event(String event, String sub, String status, long currentEnd, long createdAt) {
        return event(event, sub, status, currentEnd, createdAt, null);
    }

    private static String event(String event, String sub, String status, long currentEnd, long createdAt,
                                UUID shop) {
        return "{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"" + event + "\",\"contains\":"
                + "[\"subscription\"],\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + sub + "\",\"entity\":"
                + "\"subscription\",\"plan_id\":\"plan_g\",\"status\":\"" + status + "\",\"current_end\":"
                + (currentEnd == 0 ? "null" : Long.toString(currentEnd)) + ",\"notes\":{"
                + (shop == null ? "" : "\"shop_id\":\"" + shop + "\"") + "}}}},\"created_at\":"
                + createdAt + "}";
    }

    /** The event with Razorpay's payment entity (as subscription.charged carries it). */
    private static String withPayment(String event, String paymentId, long amount, long fee, long createdAt) {
        return event.replace("\"payload\":{", "\"payload\":{\"payment\":{\"entity\":{\"id\":\"" + paymentId
                + "\",\"entity\":\"payment\",\"amount\":" + amount + ",\"currency\":\"INR\",\"status\":\"captured\","
                + "\"fee\":" + fee + ",\"tax\":180,\"created_at\":" + createdAt + "}},");
    }

    private static String refund(String refundId, String paymentId, long amount, long createdAt) {
        return "{\"entity\":\"event\",\"account_id\":\"acc_1\",\"event\":\"refund.processed\",\"contains\":"
                + "[\"refund\",\"payment\"],\"payload\":{\"refund\":{\"entity\":{\"id\":\"" + refundId
                + "\",\"entity\":\"refund\",\"amount\":" + amount + ",\"currency\":\"INR\",\"payment_id\":\""
                + paymentId + "\",\"status\":\"processed\",\"created_at\":" + createdAt + "}}},\"created_at\":"
                + createdAt + "}";
    }

    private static String sign(String body) {
        return hmac(WEBHOOK_SECRET, body);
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

    private Reply webhook(String body, String signature, String eventId) {
        return http.post().uri("/payments/razorpay/webhook").contentType(MediaType.APPLICATION_JSON).headers(h -> {
            if (signature != null) {
                h.set("X-Razorpay-Signature", signature);
            }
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
        return call(HttpMethod.GET, path, null, who, null);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who, null);
    }

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who, null);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who, UUID key) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
            }
            if (key != null) {
                h.set("Idempotency-Key", key.toString());
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text, res.getHeaders().getFirst("Retry-After"));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) r.body().get("id"));
    }

    private record Reply(int status, Object rawBody, String text, String retryAfter) {

        @SuppressWarnings("unchecked")
        Map<String, Object> body() {
            return rawBody instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        }

        String code() {
            return (String) body().get("code");
        }
    }
}
