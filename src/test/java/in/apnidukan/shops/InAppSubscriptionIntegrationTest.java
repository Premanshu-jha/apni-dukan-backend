package in.apnidukan.shops;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.shops.service.PlayReports;
import in.apnidukan.shops.service.PlaySubscriptions;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import in.apnidukan.shops.repo.SubscriptionStore;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Paying the subscription in the Play Store app (user choice billing): Razorpay picked on Google's choice screen (its
 * payments reported to Google), or Google Play picked (its purchase checked, acknowledged, followed). Real Postgres
 * and Redis; one local fake standing in for Razorpay, Google's sign-in and the Google Play Developer API.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, InAppSubscriptionIntegrationTest.Fakes.class})
class InAppSubscriptionIntegrationTest {

    static final Instant TUESDAY_10_00 = Instant.parse("2026-11-10T04:30:00Z");
    static final TestClock CLOCK = new TestClock(TUESDAY_10_00);
    static final String KEY_SECRET = "test-key-secret";
    static final String WEBHOOK_SECRET = "test-webhook-secret";
    static final String PUSH_SECRET = "push-secret-123";
    static final String PRODUCT = "clozest_salon_monthly";
    static final String APP_TOKEN = "ext-token-ABCDEFGHIJ";
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final AtomicInteger NEXT_SUB = new AtomicInteger();
    static final List<String> CANCELLED = new CopyOnWriteArrayList<>();
    /** What the fake Google Play got: "METHOD path?query body". */
    static final List<String> GOOGLE = new CopyOnWriteArrayList<>();
    /** How the fake answers external transaction reports (by default 200). */
    static volatile int reportStatus = 200;
    /** How the fake answers acknowledge and cancel calls (by default 200). */
    static volatile int ackStatus = 200;
    static volatile int cancelStatus = 200;
    /** The Google Play purchases the fake knows: token → its subscriptionsv2 JSON. */
    static final Map<String, String> PURCHASES = new ConcurrentHashMap<>();
    private static final HttpServer FAKE = fake();
    /** The Pub/Sub push's OIDC tokens are signed with this (Google's key "k1" at the fake's certs). */
    static final java.security.KeyPair PUSH_KEYS = rsa();
    static final java.security.KeyPair OTHER_KEYS = rsa();
    /** Imran's re-check 4: Google's certs answering with no keys (the ones known are kept). */
    static volatile boolean certsEmpty;
    static final String PUSH_AUDIENCE = "https://api.clozest.test/play-push";
    static final String PUSH_ACCOUNT = "play-push@clozest-test.iam.gserviceaccount.com";

    private static java.security.KeyPair rsa() {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] unsigned(java.math.BigInteger n) {
        byte[] b = n.toByteArray();
        return b.length > 1 && b[0] == 0 ? java.util.Arrays.copyOfRange(b, 1, b.length) : b;
    }
    private static final String KEY_FILE = keyFile();

    private static HttpServer fake() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.createContext("/v1/subscriptions", exchange -> {
                String path = exchange.getRequestURI().getPath();
                exchange.getRequestBody().readAllBytes();
                if (path.endsWith("/cancel")) {
                    CANCELLED.add(path.split("/")[3]);
                    answer(exchange, 200, "{}");
                    return;
                }
                answer(exchange, 200, "{\"id\":\"sub_APP" + NEXT_SUB.incrementAndGet()
                        + "\",\"entity\":\"subscription\",\"status\":\"created\"}");
            });
            // Grow's Razorpay plan, as PlanCheck reads it before selling on it
            server.createContext("/v1/plans", exchange -> {
                exchange.getRequestBody().readAllBytes();
                String id = exchange.getRequestURI().getPath().split("/")[3];
                answer(exchange, "plan_g".equals(id) ? 200 : 400, "{\"id\":\"" + id + "\",\"period\":\"monthly\","
                        + "\"interval\":1,\"item\":{\"amount\":99900,\"currency\":\"INR\"}}");
            });
            // Google's OIDC certs (Imran's F3): the push token's key as a JWK set
            server.createContext("/oauth2/v3/certs", exchange -> {
                exchange.getRequestBody().readAllBytes();
                java.security.interfaces.RSAPublicKey k = (java.security.interfaces.RSAPublicKey) PUSH_KEYS.getPublic();
                Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
                if (certsEmpty) {
                    answer(exchange, 200, "{\"keys\":[]}");
                    return;
                }
                answer(exchange, 200, "{\"keys\":[{\"kty\":\"RSA\",\"alg\":\"RS256\",\"use\":\"sig\",\"kid\":\"k1\","
                        + "\"n\":\"" + url.encodeToString(unsigned(k.getModulus())) + "\",\"e\":\""
                        + url.encodeToString(unsigned(k.getPublicExponent())) + "\"}]}");
            });
            server.createContext("/token", exchange -> {
                exchange.getRequestBody().readAllBytes();
                answer(exchange, 200, "{\"access_token\":\"play-access\",\"expires_in\":3599}");
            });
            server.createContext("/androidpublisher", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getQuery();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                GOOGLE.add(exchange.getRequestMethod() + " " + path + (query == null ? "" : "?" + query) + " " + body);
                if (path.endsWith(":cancel")) {
                    answer(exchange, cancelStatus, "{}");   // subscriptionsv2 cancel (Tanvi's P11)
                } else if (path.contains("/purchases/subscriptionsv2/tokens/")) {
                    String token = path.substring(path.lastIndexOf('/') + 1);
                    String found = PURCHASES.get(token);
                    answer(exchange, found == null ? 404 : 200, found == null ? "{}" : found);
                } else if (path.endsWith("/externalTransactions")) {
                    answer(exchange, reportStatus, "{\"error\":{\"message\":\"nope\"}}");
                } else if (path.endsWith(":acknowledge")) {
                    answer(exchange, ackStatus, "{}");
                } else {
                    answer(exchange, cancelStatus, "{}");   // cancel
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private static String keyFile() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            String marker = "PRIVATE " + "KEY-----";   // split, so the secret scanner doesn't take a test key for a leak
            String pem = "-----BEGIN " + marker + "\n" + Base64.getMimeEncoder().encodeToString(
                    g.generateKeyPair().getPrivate().getEncoded()) + "\n-----END " + marker + "\n";
            return JSON.writeValueAsString(Map.of("type", "service_account", "project_id", "clozest",
                    "private_key_id", "k1", "private_key", pem, "client_email", "play@clozest.iam.gserviceaccount.com",
                    "token_uri", "http://localhost:" + FAKE.getAddress().getPort() + "/token"));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
        String base = "http://localhost:" + FAKE.getAddress().getPort();
        registry.add("app.razorpay.key-id", () -> "rzp_test_abc");
        registry.add("app.razorpay.key-secret", () -> KEY_SECRET);
        registry.add("app.razorpay.plan-id-grow", () -> "plan_g");
        registry.add("app.razorpay.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("app.razorpay.endpoint", () -> base);
        registry.add("app.google-play.service-account", () -> KEY_FILE);
        registry.add("app.google-play.product-id-grow", () -> PRODUCT);
        registry.add("app.google-play.endpoint", () -> base);
        registry.add("app.google-play.notification-secret", () -> PUSH_SECRET);
        registry.add("app.google-play.push-audience", () -> PUSH_AUDIENCE);
        registry.add("app.google-play.push-service-account", () -> PUSH_ACCOUNT);
        registry.add("app.google-play.push-certs-url", () -> base + "/oauth2/v3/certs");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired PlayReports reports;
    @Autowired PlaySubscriptions play;
    @Autowired in.apnidukan.shops.service.SubscriptionNoticeJob notices;
    @Autowired in.apnidukan.shops.service.PaymentFollowUpJob followUpJob;

    RestClient http;
    UUID boss;
    UUID owner;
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
        CANCELLED.clear();
        GOOGLE.clear();
        PURCHASES.clear();
        reportStatus = 200;
        ackStatus = 200;
        cancelStatus = 200;
        boss = person("9000000009");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem' WHERE id = ?", boss);
        owner = person("9000000001");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT' WHERE id = ?", salon);
        Reply r = post("/admin/shops/" + salon + "/approve", Map.of("version", jdbc.queryForObject(
                "SELECT version FROM shops WHERE id = ?", Long.class, salon)), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    // ---------- Razorpay picked on Google's choice screen ----------

    @Test
    void theAppSaysPayingInTheAppIsPossibleFromWhenAndWhichProductToBuy() {
        Map<String, Object> view = get("/shops/me/subscription", owner).body();
        assertThat(view).containsEntry("inAppProductId", PRODUCT).containsEntry("googlePlay", false);
        // From the trial's end (15 minutes before it: the first payment is then at once)
        assertThat(Instant.parse((String) view.get("inAppPayFrom")))
                .isEqualTo(Instant.parse((String) view.get("accessUntil")).minus(Duration.ofMinutes(15)));
    }

    @Test
    void duringTheTrialTheAppCantOpenAPaymentButTheWebsiteStillCan() {
        Reply r = post("/shops/me/subscription/checkout", Map.of("externalTransactionToken", APP_TOKEN, "plan", "GROW"),
                owner);
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("PAY_IN_APP_LATER");
        assertThat(checkout(null)).isNotNull();
        assertThat(count("salon_subscriptions WHERE app_billing_token IS NOT NULL")).isZero();
    }

    @Test
    void razorpayFromTheAppIsReportedToGoogleTheFirstPaymentWithTheTokenThenEachCharge() throws Exception {
        trialOver();
        String sub = checkout(APP_TOKEN);
        long t = CLOCK.instant().getEpochSecond();
        // Approving AutoPay is no payment: nothing to report
        webhook(event("subscription.authenticated", sub, "authenticated", 0, t, null), "e0");
        assertThat(count("play_external_transactions")).isZero();
        assertThat(webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_A"), "e1").status())
                .isEqualTo(200);
        // A replayed webhook (another event id, the same payment) adds nothing
        webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_A"), "e1b");
        CLOCK.advance(Duration.ofDays(30));
        webhook(event("subscription.charged", sub, "active", t + 60 * 86400, t + 30 * 86400, "pay_B"), "e2");
        assertThat(jdbc.queryForList("SELECT id || ' ' || payment_id || ' ' || amount_paise || ' ' || tax_state FROM "
                + "play_external_transactions ORDER BY created_at, id", String.class))
                .containsExactly("s-" + sub + " pay_A 99900 TELANGANA", "p-pay_B pay_B 99900 TELANGANA");

        assertThat(reports.runOnce()).isEqualTo(2);
        List<String> sent = GOOGLE.stream().filter(g -> g.contains("/externalTransactions")).toList();
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("externalTransactionId=s-" + sub);
        JsonNode first = JSON.readTree(sent.get(0).substring(sent.get(0).indexOf(' ', 5) + 1));
        assertThat(first.path("recurringTransaction").path("externalTransactionToken").asString()).isEqualTo(APP_TOKEN);
        assertThat(first.path("recurringTransaction").path("externalSubscription").path("subscriptionType")
                .asString()).isEqualTo("RECURRING");
        assertThat(first.path("originalPreTaxAmount").path("priceMicros").asString()).isEqualTo("999000000");
        assertThat(first.path("userTaxAddress").path("administrativeArea").asString()).isEqualTo("TELANGANA");
        JsonNode charge = JSON.readTree(sent.get(1).substring(sent.get(1).indexOf(' ', 5) + 1));
        assertThat(charge.path("recurringTransaction").path("initialExternalTransactionId").asString())
                .isEqualTo("s-" + sub);
        assertThat(charge.path("originalPreTaxAmount").path("priceMicros").asString()).isEqualTo("999000000");
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM play_external_transactions", String.class))
                .containsExactly("DONE");
    }

    @Test
    void theWebsiteNeverReusesTheAppsCheckoutSoItsPaymentsAreNeverReported() {
        trialOver();
        String app = checkout(APP_TOKEN);
        // The owner then pays on the website within the hour: a new subscription of its own; the app's is cancelled
        String web = checkout(null);
        assertThat(web).isNotEqualTo(app);
        assertThat(CANCELLED).contains(app);
        webhook(event("subscription.charged", web, "active", CLOCK.instant().getEpochSecond() + 30 * 86400,
                CLOCK.instant().getEpochSecond(), "pay_W"), "w1");
        assertThat(count("play_external_transactions")).isZero();
        // And the app, back again, gets its own (with the new token), never the website's
        CLOCK.advance(Duration.ofMinutes(1));
        jdbc.update("UPDATE salon_subscriptions SET paid_until = NULL, razorpay_status = 'CREATED'");
        assertThat(checkout(APP_TOKEN)).isNotEqualTo(web);
    }

    @Test
    void googleNotAnsweringIsTriedAgainLaterARefusalIsKeptWithItsChargesAndA409CountsAsDone() {
        trialOver();
        String sub = checkout(APP_TOKEN);
        long t = CLOCK.instant().getEpochSecond();
        webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_1"), "x1");
        reportStatus = 503;
        assertThat(reports.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT status || ' ' || attempts FROM play_external_transactions",
                String.class)).isEqualTo("PENDING 1");
        // Not due yet: nothing sent
        GOOGLE.clear();
        reports.runOnce();
        assertThat(GOOGLE).isEmpty();
        CLOCK.advance(Duration.ofMinutes(5));
        reportStatus = 409;
        assertThat(reports.runOnce()).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM play_external_transactions", String.class))
                .isEqualTo("DONE");

        String second = checkoutAfterReset();
        long t2 = CLOCK.instant().getEpochSecond();
        webhook(event("subscription.charged", second, "active", t2 + 30 * 86400, t2, "pay_2"), "x2");
        reportStatus = 400;
        reports.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM play_external_transactions WHERE id = ?", String.class,
                "s-" + second)).isEqualTo("REFUSED");
        // A refused first takes the app's billing off the salon (its token is no good): its next charge isn't
        // queued against it at all, Google not asked, never retried every minute
        assertThat(count("salon_subscriptions WHERE app_billing_token IS NOT NULL")).isZero();
        webhook(event("subscription.charged", second, "active", t2 + 60 * 86400, t2 + 30 * 86400, "pay_3"), "x3");
        GOOGLE.clear();
        reportStatus = 200;
        reports.runOnce();
        assertThat(GOOGLE).isEmpty();
        assertThat(count("play_external_transactions WHERE payment_id = 'pay_3'")).isZero();
    }

    @Test
    void twoServersRunningTheReportsAtOnceNeverSendOneTwice() throws Exception {
        trialOver();
        String sub = checkout(APP_TOKEN);
        long t = CLOCK.instant().getEpochSecond();
        webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_1"), "y1");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> reports.runOnce());
            var b = pool.submit(() -> reports.runOnce());
            assertThat(a.get() + b.get()).isOne();
        } finally {
            pool.shutdown();
        }
        assertThat(GOOGLE.stream().filter(g -> g.contains("/externalTransactions")).count()).isOne();
    }

    @Test
    void notGooglesTokenIsRefused() {
        trialOver();
        Reply r = post("/shops/me/subscription/checkout", Map.of("externalTransactionToken", "bad token!"), owner);
        assertThat(r.status()).isEqualTo(400);
        assertThat(count("salon_subscriptions WHERE app_billing_token IS NOT NULL")).isZero();
    }

    // ---------- Google Play picked ----------

    @Test
    void aGooglePlayPurchaseIsCheckedAcknowledgedAndPaysTheSalon() {
        Instant expires = TUESDAY_10_00.plus(Duration.ofDays(60));
        PURCHASES.put("gp-token-1", purchase(salon, expires, true, false));
        Reply r = post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-token-1"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("state", "AUTOPAY").containsEntry("googlePlay", true);
        assertThat(paidUntil()).isEqualTo(expires);
        assertThat(GOOGLE).anyMatch(g -> g.startsWith("POST") && g.contains("gp-token-1:acknowledge"));
        assertThat(count("salon_subscriptions WHERE play_acknowledged")).isOne();
        // The website's checkout now says there's nothing to pay (it would charge twice)
        assertThat(post("/shops/me/subscription/checkout", null, owner).code()).isEqualTo("ALREADY_SUBSCRIBED");
        // Sent again: fine
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-token-1"), owner).status())
                .isEqualTo(200);
    }

    @Test
    void aPurchaseGoogleTellsUsAfterThirtyMoreFreeDaysWereGivenIsOurTeamsToGiveBackAndItsRenewalIsnt() {
        trialOver();
        Reply given = post("/admin/shops/" + salon + "/subscription/free-days", Map.of("reason", "No new customer yet"), boss);
        assertThat(given.status()).as(given.text()).isEqualTo(200);
        // Bought half a minute earlier in Google's sheet, which we can't close
        String bought = purchase(salon, CLOCK.instant().atZone(java.time.ZoneOffset.UTC).plusMonths(1).toInstant(), true, false);
        PURCHASES.put("gp-free-0001", bought.replace("\"autoRenewingPlan\"", "\"latestSuccessfulOrderId\":\"GPA.1111-2222-3333-44444\","
                + "\"autoRenewingPlan\""));
        for (int i = 0; i < 2; i++) {
            assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-free-0001"), owner).status()).isEqualTo(200);
        }
        assertThat(get("/admin/subscriptions/by-hand", boss).text()).contains("GPA.1111-2222-3333-44444")
                .contains("\u20b9999 paid on 10 Nov 2026 in Google Play, free until 10 Dec 2026").contains("without revoke");
        assertThat(count("payment_attention WHERE kind = 'PAID_FOR_FREE_DAYS'")).isOne();
        assertThat(count("payment_follow_ups")).as("nothing is refunded by itself").isZero();
        // It renews a month later: that is for the time after them
        CLOCK.advance(Duration.ofDays(30));
        String renewed = purchase(salon, TUESDAY_10_00.atZone(java.time.ZoneOffset.UTC).plusMonths(2).toInstant(), true, true);
        PURCHASES.put("gp-free-0001", renewed.replace("\"autoRenewingPlan\"", "\"latestSuccessfulOrderId\":\"GPA.1111-2222-3333-44444..0\","
                + "\"autoRenewingPlan\""));
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-free-0001"), owner).status()).isEqualTo(200);
        assertThat(count("payment_attention")).isOne();
    }

    @Test
    void aPurchaseBeforeTheSalonsTrialStartedSaysOurTeamApprovesIt() {
        jdbc.update("DELETE FROM salon_subscriptions WHERE shop_id = ?", salon);   // not approved yet: no trial
        PURCHASES.put("gp-token-early", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(30)), true, false));
        Reply r = post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-token-early"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("SUBSCRIPTION_NOT_STARTED");
        assertThat(r.body()).containsEntry("message", "Your salon's free trial starts once our team approves it.");
    }

    @Test
    void googleNotTakingTheAcknowledgementIsNoErrorAndTheRecheckDoesItMinutesLater() {
        PURCHASES.put("gp-ack-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, false));
        ackStatus = 503;
        Reply r = post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-ack-00001"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body()).containsEntry("state", "AUTOPAY");
        assertThat(count("salon_subscriptions WHERE play_acknowledged")).isZero();
        // Long before its end: the recheck still asks again within minutes, and acknowledges it
        ackStatus = 200;
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(play.recheck()).isOne();
        assertThat(count("salon_subscriptions WHERE play_acknowledged")).isOne();
        // Acknowledged and far from its end: not asked again
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(play.recheck()).isZero();
    }

    @Test
    void aPurchaseForAnotherSalonOrAnotherProductOrUnknownOrATestOneIsRefused() {
        PURCHASES.put("gp-other-00001", purchase(UUID.randomUUID(), TUESDAY_10_00.plus(Duration.ofDays(30)), true, true));
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-other-00001"), owner).code())
                .isEqualTo("PLAY_PURCHASE_INVALID");
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-unknown"), owner).code())
                .isEqualTo("PLAY_PURCHASE_INVALID");
        PURCHASES.put("gp-wrong-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(30)), true, true)
                .replace(PRODUCT, "something_else"));
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-wrong-00001"), owner).code())
                .isEqualTo("PLAY_PURCHASE_INVALID");
        // A licence tester's free purchase never pays a real salon (GOOGLE_PLAY_ALLOW_TEST_PURCHASES is off)
        PURCHASES.put("gp-test-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(30)), true, true)
                .replace("{\"subscriptionState\"", "{\"testPurchase\":{},\"subscriptionState\""));
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-test-00001"), owner).code())
                .isEqualTo("PLAY_PURCHASE_INVALID");
        assertThat(count("salon_subscriptions WHERE play_purchase_token IS NOT NULL")).isZero();
    }

    @Test
    void aFreeTrialOrGooglesGracePeriodIsNeverCountedAsPaid() {
        PURCHASES.put("gp-free-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(90)), true, false)
                .replace("\"autoRenewingPlan\"", "\"offerPhase\":{\"freeTrial\":{}},\"autoRenewingPlan\""));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-free-00001"), owner);
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions", java.sql.Timestamp.class))
                .isNull();
        PURCHASES.put("gp-free-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(90)), true, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD"));
        push(PUSH_SECRET, "gp-free-00001");
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions", java.sql.Timestamp.class))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE type = 'SUBSCRIPTION_PAID'",
                Integer.class)).isZero();
    }

    @Test
    void buyingWithGooglePlayStopsAnyLiveRazorpaySubscriptionEvenOneNotApprovedYet() {
        String approved = checkout(null);
        assertThat(post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_1",
                "razorpaySubscriptionId", approved, "razorpaySignature", hmac(KEY_SECRET, "pay_1|" + approved)), owner)
                .status()).isEqualTo(200);
        PURCHASES.put("gp-token-2", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-token-2"), owner);
        assertThat(CANCELLED).contains(approved);

        // A checkout opened on the website and not approved yet: cancelled too, and if Razorpay's approval still comes
        // through (it was approved just before), that subscription is cancelled again and nothing is said about it
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = 'sub_LATE', razorpay_status = 'CREATED'");
        CANCELLED.clear();
        webhook(event("subscription.authenticated", "sub_LATE", "authenticated", 0, CLOCK.instant().getEpochSecond(),
                null), "late1");
        assertThat(CANCELLED).contains("sub_LATE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE type = 'SUBSCRIPTION_AUTOPAY'",
                Integer.class)).isZero();
    }

    @Test
    void googlesNotificationsNeedTheSecretAndMoveThePaidEndARenewalAtATime() throws Exception {
        Instant first = TUESDAY_10_00.plus(Duration.ofDays(60));
        PURCHASES.put("gp-token-3", purchase(salon, first, true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-token-3"), owner);
        Instant renewed = first.plus(Duration.ofDays(30));
        PURCHASES.put("gp-token-3", purchase(salon, renewed, true, true));
        assertThat(push("wrong", "gp-token-3").status()).isEqualTo(403);
        assertThat(push(PUSH_SECRET, "gp-token-3").body()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(renewed);
        // Cancelled by the owner in the Play Store: paid time stays, no longer AutoPay
        PURCHASES.put("gp-token-3", purchase(salon, renewed, false, true).replace("SUBSCRIPTION_STATE_ACTIVE",
                "SUBSCRIPTION_STATE_CANCELED"));
        push(PUSH_SECRET, "gp-token-3");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlay", false)
                .containsEntry("state", "PAID");
    }

    @Test
    void anOlderAnswerFromGoogleNeverOverwritesANewerOne() {
        PURCHASES.put("gp-old-000001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-old-000001"), owner);
        // A newer answer is in already (the owner cancelled; written by a notification asked later than this one)
        jdbc.update("UPDATE salon_subscriptions SET play_auto_renewing = false, play_checked_at = ?",
                java.sql.Timestamp.from(TUESDAY_10_00.plus(Duration.ofMinutes(10))));
        push(PUSH_SECRET, "gp-old-000001");   // asked at 10:00, Google still said renewing
        assertThat(count("salon_subscriptions WHERE play_auto_renewing")).isZero();
    }

    @Test
    void aRefundTakesBackTheTimeGooglePlayGave() throws Exception {
        Instant expires = TUESDAY_10_00.plus(Duration.ofDays(60));
        PURCHASES.put("gp-refund-00001", purchase(salon, expires, true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-refund-00001"), owner);
        assertThat(paidUntil()).isEqualTo(expires);
        // Refunded and revoked: Google says it expired now
        CLOCK.advance(Duration.ofHours(1));
        PURCHASES.put("gp-refund-00001", purchase(salon, CLOCK.instant(), false, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_EXPIRED"));
        assertThat(voided("gp-refund-00001").body()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(CLOCK.instant());
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("googlePlay", false)
                .containsEntry("state", "TRIAL");
    }

    @Test
    void anExpiredPurchaseWhoseRefundNoticeWasLostIsTakenBackByTheRecheck() {
        Instant expires = TUESDAY_10_00.plus(Duration.ofDays(60));
        PURCHASES.put("gp-lost-00001", purchase(salon, expires, true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-lost-00001"), owner);
        assertThat(paidUntil()).isEqualTo(expires);
        // Revoked at Google two hours ago, the notice lost; the hourly recheck asks near its end: taken back
        CLOCK.set(expires.minus(Duration.ofHours(12)));
        Instant ended = CLOCK.instant().minus(Duration.ofHours(2));
        PURCHASES.put("gp-lost-00001", purchase(salon, ended, false, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_EXPIRED"));
        play.recheck();
        assertThat(paidUntil()).isEqualTo(ended);
    }

    @Test
    void anExpiredPurchaseReplacedByAPlanChangeTakesNothingBackWhileItsSuccessorMayStillCome() {
        Instant expires = TUESDAY_10_00.plus(Duration.ofDays(60));
        PURCHASES.put("gp-repl-00001", purchase(salon, expires, true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-repl-00001"), owner);
        CLOCK.set(expires.minus(Duration.ofHours(12)));
        Instant ended = CLOCK.instant().minus(Duration.ofHours(2));
        PURCHASES.put("gp-repl-00001", purchase(salon, ended, false, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_EXPIRED")
                .replace("\"lineItems\"", "\"canceledStateContext\":{\"replacementCancellation\":{}},\"lineItems\""));
        play.recheck();
        assertThat(paidUntil()).isEqualTo(expires);
        // A day on and still the salon's (no successor came): taken back then
        CLOCK.advance(Duration.ofHours(25));
        play.recheck();
        assertThat(paidUntil()).isEqualTo(ended);
    }

    @Test
    void aSecondPurchaseReplacesTheFirstWhichStopsRenewingAndIsNeverAttachedAgain() {
        PURCHASES.put("gp-a-0000001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-a-0000001"), owner);
        // Another Google account on the counter phone buys too
        PURCHASES.put("gp-b-0000001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(61)), true, true));
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-b-0000001"), owner).status())
                .isEqualTo(200);
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-b-0000001'")).isOne();
        assertThat(count("play_dropped_purchases WHERE purchase_token = 'gp-a-0000001'")).isOne();
        play.recheck();
        assertThat(GOOGLE).anyMatch(g -> g.contains("gp-a-0000001:cancel"));
        // The first one's later notice changes nothing
        assertThat(push(PUSH_SECRET, "gp-a-0000001").body()).containsEntry("result", "UNKNOWN");
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-b-0000001'")).isOne();
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-a-0000001"), owner).code())
                .isEqualTo("PLAY_PURCHASE_TAKEN");
    }

    @Test
    void anOldCancelledPurchaseFoundLaterNeverReplacesTheRenewingOneAndIsNotAcknowledged() {
        PURCHASES.put("gp-live-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-live-00001"), owner);
        // Bought earlier on another phone and cancelled there; that phone's app sends it when the page opens
        PURCHASES.put("gp-gone-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(20)), false, false)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_CANCELED"));
        GOOGLE.clear();
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-gone-00001"), owner).status())
                .isEqualTo(200);
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-live-00001'")).isOne();
        assertThat(count("play_dropped_purchases")).isZero();
        assertThat(GOOGLE).noneMatch(g -> g.contains(":acknowledge") || g.contains(":cancel"));
    }

    @Test
    void aNewPurchaseAfterTheOldOneEndedIsFoundThroughGooglesNotification() {
        PURCHASES.put("gp-old2-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), false, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_CANCELED"));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-old2-00001"), owner);
        CLOCK.advance(Duration.ofDays(61));
        // Bought again; the app closed before telling us
        PURCHASES.put("gp-new2-00001", purchase(salon, CLOCK.instant().plus(Duration.ofDays(30)), true, false));
        assertThat(push(PUSH_SECRET, "gp-new2-00001").body()).containsEntry("result", "UPDATED");
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-new2-00001' AND play_acknowledged")).isOne();
        assertThat(paidUntil()).isEqualTo(CLOCK.instant().plus(Duration.ofDays(30)));
    }

    @Test
    void aPurchaseTheAppNeverConfirmedIsFoundThroughGooglesNotificationAndAcknowledged() throws Exception {
        PURCHASES.put("gp-token-4", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, false));
        assertThat(push(PUSH_SECRET, "gp-token-4").body()).containsEntry("result", "UPDATED");
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-token-4'")).isOne();
        assertThat(GOOGLE).anyMatch(g -> g.contains("gp-token-4:acknowledge"));
    }

    @Test
    void googlesNoticeAndTheAppsConfirmArrivingTogetherBothEndWithThePurchaseOnce() throws Exception {
        PURCHASES.put("gp-race-00001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, false));
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-race-00001"),
                    owner).status());
            var b = pool.submit(() -> push(PUSH_SECRET, "gp-race-00001").status());
            assertThat(a.get()).isEqualTo(200);
            assertThat(b.get()).isEqualTo(200);
        } finally {
            pool.shutdown();
        }
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-race-00001'")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE type = 'SUBSCRIPTION_PAID'",
                Integer.class)).isPositive();
    }

    @Test
    void closingTheSalonStopsItsGooglePlaySubscriptionRenewingUntilGoogleTakesItAndNeverAttachesItAgain() {
        PURCHASES.put("gp-token-5", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-token-5"), owner);
        cancelStatus = 503;   // Google not answering at the moment of closing
        TestData.unlockEditing(jdbc, redis);
        Reply closed = post("/shops/me/close", Map.of("version", jdbc.queryForObject(
                "SELECT version FROM shops WHERE id = ?", Long.class, salon), "reason", "Moving"), owner);
        assertThat(closed.status()).as(closed.text()).isEqualTo(200);
        assertThat(GOOGLE).anyMatch(g -> g.contains("gp-token-5:cancel"));
        assertThat(count("salon_subscriptions WHERE play_purchase_token IS NOT NULL")).isZero();
        assertThat(count("play_dropped_purchases WHERE NOT cancelled")).isOne();
        // Tried again by the recheck until Google takes it
        cancelStatus = 200;
        CLOCK.advance(Duration.ofHours(1));
        play.recheck();
        assertThat(count("play_dropped_purchases WHERE cancelled")).isOne();
        // Google's notice about the cancellation never brings it back
        PURCHASES.put("gp-token-5", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), false, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_CANCELED"));
        assertThat(push(PUSH_SECRET, "gp-token-5").body()).containsEntry("result", "UNKNOWN");
        assertThat(count("salon_subscriptions WHERE play_purchase_token IS NOT NULL")).isZero();
    }

    // ---------- N1: Google Play retrying a failed renewal (its grace period) ----------

    /** A Google Play purchase paid up to {@code paidTo}; then, an hour after it, the renewal fails: Google's grace. */
    private Instant inGooglesGrace(String token, Instant paidTo) {
        PURCHASES.put(token, purchase(salon, paidTo, true, true));
        Reply bought = post("/shops/me/subscription/google-play", Map.of("purchaseToken", token), owner);
        assertThat(bought.body()).as(bought.text()).containsEntry("state", "AUTOPAY").containsEntry("googlePlay", true);
        // Google retries the payment for days; its expiry is the grace's end, still renewing, but nothing is paid
        CLOCK.set(paidTo.plus(Duration.ofHours(1)));
        PURCHASES.put(token, purchase(salon, paidTo.plus(Duration.ofDays(7)), true, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD"));
        assertThat(push(PUSH_SECRET, token).body()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(paidTo);
        return SubscriptionStore.bookableAfter(paidTo);
    }

    @Test
    void aGooglePlaySalonWhoseRenewalFailsIsToldAtEachStepAndHiddenOnTheNormalDay() {
        // Neha's N1: Google's grace period is not AutoPay running: the failed-AutoPay notices go, paying another way
        // opens, and the salon is hidden on the normal day (as anyone whose AutoPay failed)
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));   // Sat 9 Jan 2027, 10:00 India time
        Instant hidden = inGooglesGrace("gp-grace-00001", paidTo);
        Map<String, Object> view = get("/shops/me/subscription", owner).body();
        assertThat(view).containsEntry("state", "GRACE").containsEntry("googlePlay", false)
                .containsEntry("autoPayFailed", true).containsEntry("canPay", true);
        // The end: "Your AutoPay payment didn't go through" with its plan, price and last day
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_ENDED' AND title = 'Your AutoPay payment "
                + "didn''t go through' AND body = 'Pay ₹999 for Clozest Grow in Clozest by 12 Jan 2027, or customers "
                + "won''t find your salon from the next day.'")).as(String.valueOf(jdbc.queryForList(
                        "SELECT title, body FROM notification_jobs WHERE type LIKE 'SUBSCRIPTION_%'"))).isOne();
        assertThat(notices.runOnce()).as("once").isZero();
        // Hidden from midnight starting 13 Jan, India time (bookable_until), and told the next morning
        CLOCK.set(hidden.minusSeconds(1));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "GRACE");
        CLOCK.set(hidden);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "HIDDEN")
                .containsEntry("autoPayFailed", true);
        assertThat(count("shops s WHERE s.id = '" + salon + "' AND EXISTS (SELECT 1 FROM salon_subscriptions ss "
                + "WHERE ss.shop_id = s.id AND ss.bookable_until <= '" + CLOCK.instant() + "')")).as("the directory's own test")
                .isOne();
        CLOCK.set(hidden.plus(Duration.ofHours(10)));
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_HIDDEN' AND body = 'Your salon is hidden on "
                + "Clozest and takes no new online bookings. Pay for Clozest Grow (₹999 a month) in Clozest to show it "
                + "again. Bookings already made stay.'")).isOne();
    }

    @Test
    void aGooglePlaySalonsOwnerIsSentToGooglePlayToStopAndNothingIsChanged() {
        // Pooja's M2: the Play subscription is stopped in Play's subscriptions page, never here
        PURCHASES.put("gp-stop-000001", purchase(salon, TUESDAY_10_00.plus(Duration.ofDays(60)), true, true));
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "gp-stop-000001"), owner);
        GOOGLE.clear();
        Reply stop = post("/shops/me/subscription/stop-autopay", null, owner);
        assertThat(stop.status()).as(stop.text()).isEqualTo(409);
        assertThat(stop.code()).isEqualTo("STOP_IN_GOOGLE_PLAY");
        assertThat(GOOGLE).noneMatch(g -> g.contains(":cancel"));
        assertThat(count("salon_subscriptions WHERE play_purchase_token = 'gp-stop-000001'")).isOne();
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "AUTOPAY")
                .containsEntry("googlePlay", true);
    }

    @Test
    void whileGoogleRetriesTheViewSaysSoAPlanChangeWaitsForThePaymentAndAPlainCheckoutKeepsThePlayPlan() {
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("playRetrying", false);
        inGooglesGrace("gp-grace-00009", paidTo);
        Map<String, Object> view = get("/shops/me/subscription", owner).body();
        // the app no longer guesses: Google is retrying (a Razorpay failure would say playRetrying false)
        assertThat(view).containsEntry("playRetrying", true).containsEntry("autoPayFailed", true);
        assertThat(((Map<?, ?>) view.get("plans")).get("changeBlocked")).isEqualTo("PLAN_CHANGE_NEEDS_PAYMENT");
        // A Razorpay plan change waits until this month is paid another way
        Reply change = post("/shops/me/subscription/plan", Map.of("plan", "GROW"), owner);   // the one plan set up here
        assertThat(change.status()).as(change.text()).isEqualTo(409);
        assertThat(change.code()).isEqualTo("PLAN_CHANGE_NEEDS_PAYMENT");
        assertThat(count("salon_plan_changes")).isZero();
        // Pooja's M6, the Play grace: a checkout naming no plan is for the Play purchase's plan (never refused here)
        Reply pay = post("/shops/me/subscription/checkout", null, owner);
        assertThat(pay.status()).as(pay.text()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT plan FROM salon_subscriptions WHERE shop_id = ?", String.class, salon))
                .isEqualTo(jdbc.queryForObject("SELECT coalesce(play_plan, 'GROW') FROM salon_subscriptions "
                        + "WHERE shop_id = ?", String.class, salon));
        // Google's retry goes through: no longer retrying
        CLOCK.set(paidTo.plus(Duration.ofDays(2)));
        PURCHASES.put("gp-grace-00009", purchase(salon, paidTo.plus(Duration.ofDays(30)), true, true));
        assertThat(push(PUSH_SECRET, "gp-grace-00009").body()).containsEntry("result", "UPDATED");
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("playRetrying", false);
    }

    @Test
    void aGooglePlayRenewalThatGoesThroughInItsGraceShowsTheSalonAgainAndChargesOnce() {
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));
        inGooglesGrace("gp-grace-00002", paidTo);
        // The owner opens the website's checkout meanwhile (pay another way), and doesn't finish it
        String opened = checkout(null);
        // Day 2 of the grace: Google's retry goes through, a new month
        CLOCK.set(paidTo.plus(Duration.ofDays(2)));
        Instant next = paidTo.plus(Duration.ofDays(30));
        PURCHASES.put("gp-grace-00002", purchase(salon, next, true, true));
        assertThat(push(PUSH_SECRET, "gp-grace-00002").body()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(next);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("state", "AUTOPAY")
                .containsEntry("googlePlay", true).containsEntry("autoPayFailed", false);
        // The Razorpay checkout left open can't charge too
        assertThat(CANCELLED).contains(opened);
        assertThat(count("salon_subscriptions WHERE bookable_until > '" + CLOCK.instant() + "'")).isOne();
        // Google's word again: nothing more paid or said
        assertThat(push(PUSH_SECRET, "gp-grace-00002").body()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(next);
        assertThat(count("notification_jobs WHERE type = 'SUBSCRIPTION_PAID'")).isEqualTo(2);
    }

    @Test
    void payingAnotherWayInGooglesGraceStopsTheGooglePlayPurchaseSoTheMonthIsNeverChargedTwice() {
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));
        inGooglesGrace("gp-grace-00003", paidTo);
        String sub = checkout(null);
        Reply ok = post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_G1",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_G1|" + sub)), owner);
        assertThat(ok.body()).as(ok.text()).containsEntry("state", "AUTOPAY").containsEntry("googlePlay", false);
        // Google's purchase is dropped and stopped at Google (its retries end), Razorpay's AutoPay stays
        assertThat(GOOGLE).anyMatch(g -> g.contains("gp-grace-00003:cancel"));
        assertThat(count("salon_subscriptions WHERE play_purchase_token IS NOT NULL")).isZero();
        assertThat(CANCELLED).doesNotContain(sub);
        // Google's later word on it never attaches it again or pays the salon from it
        PURCHASES.put("gp-grace-00003", purchase(salon, paidTo.plus(Duration.ofDays(30)), false, true)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_CANCELED"));
        assertThat(push(PUSH_SECRET, "gp-grace-00003").body()).containsEntry("result", "UNKNOWN");
        assertThat(paidUntil()).isEqualTo(paidTo);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("razorpayStatus", "AUTHENTICATED");
        // Neha's R1, this order: Razorpay's charge for the month is the one kept, credited, nothing refunded
        long t = CLOCK.instant().getEpochSecond();
        webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_G1C"), "g1c");
        assertThat(paidUntil()).isEqualTo(Instant.ofEpochSecond(t + 30 * 86400));
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_G1C'")).isZero();
    }

    @Test
    void googlesRetryBeforeTheRazorpayApprovalKeepsGooglesMonthAndRefundsRazorpaysCharge() {
        // Neha's R1, the other order: the owner approves Razorpay in Google's grace (Razorpay charges at once), but
        // Google's retry went through first; its notice cancels the Razorpay AutoPay only after Razorpay's payment.
        // One charge is kept: Google's month; Razorpay's goes back in full (SAME_MONTH) and pays for nothing
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));
        inGooglesGrace("gp-r1-0000001", paidTo);
        String sub = checkout(null);
        CLOCK.set(paidTo.plus(Duration.ofDays(1)));
        Instant next = paidTo.plus(Duration.ofDays(30));
        PURCHASES.put("gp-r1-0000001", purchase(salon, next, true, true));
        assertThat(push(PUSH_SECRET, "gp-r1-0000001").body()).containsEntry("result", "UPDATED");
        assertThat(paidUntil()).isEqualTo(next);
        assertThat(CANCELLED).contains(sub);
        long t = CLOCK.instant().getEpochSecond();
        Reply charged = webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_R1"), "r1c");
        assertThat(charged.status()).as(charged.text()).isEqualTo(200);
        assertThat(paidUntil()).as("Google's month, not moved by Razorpay's").isEqualTo(next);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_R1' AND reason = 'SAME_MONTH'")).isOne();
        assertThat(count("subscription_payments WHERE kind = 'CHARGE' AND external_id = 'pay_R1'")).isOne();
        // The same event again: nothing more
        webhook(event("subscription.charged", sub, "active", t + 30 * 86400, t, "pay_R1"), "r1c2");
        assertThat(paidUntil()).isEqualTo(next);
        assertThat(count("subscription_refunds_due WHERE payment_id = 'pay_R1'")).isOne();
    }

    @Test
    void aLateChargeOfAPurchaseGoogleReplacedIsNeverRefundedWithRevoke() {
        // Nikhil's F2: a purchase retired by a plan change in Play (REPLACED) is never refunded through the Orders
        // API with revoke (that could stop the owner's new plan at Google); one dropped before its reason was kept is
        // left to a person. A purchase dropped for Razorpay keeps its reason (refunded: the test below)
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));
        inGooglesGrace("gp-repl-000001", paidTo);
        String sub = checkout(null);
        assertThat(post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_REPL",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_REPL|" + sub)), owner)
                .status()).isEqualTo(200);
        assertThat(count("play_dropped_purchases WHERE purchase_token = 'gp-repl-000001' "
                + "AND reason = 'SWITCHED_TO_RAZORPAY'")).isOne();
        for (String reason : new String[] {"REPLACED", null}) {
            jdbc.update("UPDATE play_dropped_purchases SET reason = ? WHERE purchase_token = 'gp-repl-000001'", reason);
            String order = "GPA.3300-1111-2222-4444" + (reason == null ? "5" : "4") + "..1";
            PURCHASES.put("gp-repl-000001", purchase(salon, paidTo.plus(Duration.ofDays(30)), true, true)
                    .replace("\"autoRenewingPlan\"", "\"latestSuccessfulOrderId\":\"" + order + "\",\"autoRenewingPlan\""));
            assertThat(push(PUSH_SECRET, "gp-repl-000001").body()).containsEntry("result", "UNKNOWN");
            assertThat(count("payment_follow_ups WHERE kind = 'PLAY_ORDER_REFUND'")).as(String.valueOf(reason))
                    .isZero();
        }
        assertThat(paidUntil()).isEqualTo(paidTo);
    }

    @Test
    void googlesRetryGoingThroughJustAfterTheOwnerPaidAnotherWayIsRefundedAtGoogleAndRazorpaysIsKept() {
        // Tanvi's P4 (N1's race): the purchase is dropped (Razorpay's AutoPay approved in Google's grace), but Google's
        // retry went through in that moment: its order is recorded, refunded through Google's Orders API (revoke),
        // and the Razorpay AutoPay stays
        Instant paidTo = TUESDAY_10_00.plus(Duration.ofDays(60));
        inGooglesGrace("gp-race-000001", paidTo);
        String sub = checkout(null);
        assertThat(post("/shops/me/subscription/confirm", Map.of("razorpayPaymentId", "pay_RACE",
                "razorpaySubscriptionId", sub, "razorpaySignature", hmac(KEY_SECRET, "pay_RACE|" + sub)), owner)
                .status()).isEqualTo(200);
        assertThat(count("salon_subscriptions WHERE play_purchase_token IS NOT NULL")).isZero();
        String order = "GPA.3300-1111-2222-33333..1";
        PURCHASES.put("gp-race-000001", purchase(salon, paidTo.plus(Duration.ofDays(30)), true, true)
                .replace("\"autoRenewingPlan\"", "\"latestSuccessfulOrderId\":\"" + order + "\",\"autoRenewingPlan\""));
        assertThat(push(PUSH_SECRET, "gp-race-000001").body()).containsEntry("result", "UNKNOWN");
        assertThat(count("subscription_payments WHERE kind = 'CHARGE' AND external_id = '" + order + "'")).isOne();
        assertThat(count("payment_follow_ups WHERE kind = 'PLAY_ORDER_REFUND' AND ref_id = '" + order + "' AND status = 'WAITING'")).isOne();
        assertThat(paidUntil()).as("Google's month isn't the salon's").isEqualTo(paidTo);
        // Google's word again, at the same moment as another server's: one order, one refund
        assertThat(push(PUSH_SECRET, "gp-race-000001").body()).containsEntry("result", "UNKNOWN");
        assertThat(count("payment_follow_ups WHERE kind = 'PLAY_ORDER_REFUND'")).isOne();
        GOOGLE.clear();
        assertThat(followUpJob.runOnce()).isGreaterThanOrEqualTo(1);
        assertThat(GOOGLE).filteredOn(g -> g.contains("/orders/" + order + ":refund")).singleElement()
                .satisfies(g -> assertThat(g).startsWith("POST ").contains("revoke=true"));
        assertThat(count("subscription_payments WHERE kind = 'REFUND' AND charge_id = '" + order + "'")).isOne();
        followUpJob.runOnce();
        assertThat(GOOGLE.stream().filter(g -> g.contains(":refund")).count()).as("once").isOne();
        // Razorpay's AutoPay is the salon's and is kept
        assertThat(CANCELLED).doesNotContain(sub);
        assertThat(get("/shops/me/subscription", owner).body()).containsEntry("razorpayStatus", "AUTHENTICATED");
    }

    // ---------- helpers ----------

    private String checkout(String token) {
        Reply r = post("/shops/me/subscription/checkout", token == null ? Map.of("plan", "GROW")
                : Map.of("externalTransactionToken", token, "plan", "GROW"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (String) r.body().get("subscriptionId");
    }

    /** The salon's free trial ended yesterday (the app offers paying from then). */
    private void trialOver() {
        Instant ended = CLOCK.instant().minus(Duration.ofDays(1));
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, bookable_until = ?",
                java.sql.Timestamp.from(ended), java.sql.Timestamp.from(ended.plus(Duration.ofDays(4))));
    }

    private Instant paidUntil() {
        return jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions", java.sql.Timestamp.class).toInstant();
    }

    /** A new subscription (the old one is over an hour old) opened from the app. */
    private String checkoutAfterReset() {
        CLOCK.advance(Duration.ofHours(2));
        jdbc.update("UPDATE salon_subscriptions SET razorpay_status = 'CANCELLED', paid_until = NULL");
        trialOver();
        return checkout(APP_TOKEN);
    }

    private static String purchase(UUID shop, Instant expires, boolean autoRenew, boolean acknowledged) {
        return "{\"subscriptionState\":\"SUBSCRIPTION_STATE_ACTIVE\",\"acknowledgementState\":\""
                + (acknowledged ? "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED" : "ACKNOWLEDGEMENT_STATE_PENDING")
                + "\",\"externalAccountIdentifiers\":{\"obfuscatedExternalAccountId\":\"" + shop + "\"},"
                + "\"lineItems\":[{\"productId\":\"" + PRODUCT + "\",\"expiryTime\":\"" + expires + "\","
                + "\"autoRenewingPlan\":{\"autoRenewEnabled\":" + autoRenew + "}}]}";
    }

    @Test
    void aPushWithGooglesOidcTokenForOurAudienceAndAccountIsTakenAndAnyOtherIsRefused() {
        // Imran's F3: Pub/Sub's OIDC token, checked against Google's certs
        Instant exp = CLOCK.instant().plus(Duration.ofMinutes(30));
        assertThat(pushWith(oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true, exp), null)
                .status()).as("valid").isEqualTo(200);
        assertThat(pushWith(oidc(PUSH_KEYS, "accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true, exp), null)
                .status()).as("the other issuer form").isEqualTo(200);
        java.util.Map<String, String> bad = new java.util.LinkedHashMap<>();
        bad.put("wrong aud", oidc(PUSH_KEYS, "https://accounts.google.com", "https://other.example/push", PUSH_ACCOUNT,
                true, exp));
        bad.put("wrong email", oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE,
                "someone@else.iam.gserviceaccount.com", true, exp));
        bad.put("email not verified", oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, false,
                exp));
        bad.put("expired", oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true,
                CLOCK.instant().minusSeconds(61)));   // past the 60 seconds of skew
        bad.put("wrong issuer", oidc(PUSH_KEYS, "https://evil.example", PUSH_AUDIENCE, PUSH_ACCOUNT, true, exp));
        bad.put("another key", oidc(OTHER_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true, exp));
        bad.put("not a token", "not-a-jwt");
        // Imran's re-check 4: only RS256 with one of Google's key ids
        bad.put("alg none", claims(io.jsonwebtoken.Jwts.builder().header().keyId("k1").and(), PUSH_AUDIENCE, exp)
                .compact());
        bad.put("HS256 with the public key's bytes as its secret", claims(io.jsonwebtoken.Jwts.builder().header()
                .keyId("k1").and(), PUSH_AUDIENCE, exp).signWith(new javax.crypto.spec.SecretKeySpec(
                        PUSH_KEYS.getPublic().getEncoded(), "HmacSHA256"), io.jsonwebtoken.Jwts.SIG.HS256).compact());
        bad.put("unknown key id", claims(io.jsonwebtoken.Jwts.builder().header().keyId("k9").and(), PUSH_AUDIENCE,
                exp).signWith(PUSH_KEYS.getPrivate()).compact());
        bad.put("no exp", io.jsonwebtoken.Jwts.builder().header().keyId("k1").and()
                .issuer("https://accounts.google.com").audience().add(PUSH_AUDIENCE).and()
                .claim("email", PUSH_ACCOUNT).claim("email_verified", true).signWith(PUSH_KEYS.getPrivate()).compact());
        bad.forEach((why, token) -> {
            Reply r = pushWith(token, null);
            assertThat(r.status()).as(why).isEqualTo(403);
            assertThat(r.code()).as(why).isEqualTo("BAD_PUSH_TOKEN");
        });
        // A bad token never falls back to the secret
        assertThat(pushWith(bad.get("wrong aud"), PUSH_SECRET).status()).isEqualTo(403);
        // The switch-over: a push without a token still counts with the right ?secret=, not without
        assertThat(pushWith(null, PUSH_SECRET).status()).isEqualTo(200);
        assertThat(pushWith(null, "wrong").code()).isEqualTo("BAD_SECRET");
    }

    @Test
    void googlesCertsAnsweringWithNoKeysKeepTheKeysKnownAndAMinutesSkewIsAllowed() {
        // Imran's re-check 4
        Instant exp = CLOCK.instant().plus(Duration.ofMinutes(30));
        String good = oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true, exp);
        assertThat(pushWith(good, null).status()).isEqualTo(200);
        certsEmpty = true;
        try {
            CLOCK.advance(Duration.ofMinutes(61));   // the keys kept an hour: read again, an empty set
            String later = oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true,
                    CLOCK.instant().plus(Duration.ofMinutes(30)));
            assertThat(pushWith(later, null).status()).isEqualTo(200);
        } finally {
            certsEmpty = false;
        }
        // Expired 30 seconds ago: within the skew; 2 minutes ago: refused
        assertThat(pushWith(oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true,
                CLOCK.instant().minusSeconds(30)), null).status()).isEqualTo(200);
        assertThat(pushWith(oidc(PUSH_KEYS, "https://accounts.google.com", PUSH_AUDIENCE, PUSH_ACCOUNT, true,
                CLOCK.instant().minusSeconds(120)), null).code()).isEqualTo("BAD_PUSH_TOKEN");
    }

    /** A push token's claims (Google's issuer and our account) on a builder, its header set by the caller. */
    private static io.jsonwebtoken.JwtBuilder claims(io.jsonwebtoken.JwtBuilder b, String audience, Instant expires) {
        return b.issuer("https://accounts.google.com").audience().add(audience).and().subject("1234567890")
                .claim("email", PUSH_ACCOUNT).claim("email_verified", true)
                .issuedAt(java.util.Date.from(expires.minus(Duration.ofHours(1))))
                .expiration(java.util.Date.from(expires));
    }

    /** A Pub/Sub push's OIDC token as Google signs it (RS256, key id k1). */
    private static String oidc(java.security.KeyPair keys, String issuer, String audience, String email,
                               boolean verified, Instant expires) {
        return io.jsonwebtoken.Jwts.builder().header().keyId("k1").and()
                .issuer(issuer).audience().add(audience).and().subject("1234567890")
                .claim("email", email).claim("email_verified", verified)
                .issuedAt(java.util.Date.from(expires.minus(Duration.ofHours(1))))
                .expiration(java.util.Date.from(expires))
                .signWith(keys.getPrivate()).compact();
    }

    private Reply pushWith(String token, String secret) {
        String note = "{\"version\":\"1.0\",\"packageName\":\"com.clozest.partner\",\"testNotification\":"
                + "{\"version\":\"1.0\"}}";
        String body = "{\"message\":{\"data\":\"" + Base64.getEncoder().encodeToString(
                note.getBytes(StandardCharsets.UTF_8)) + "\",\"messageId\":\"2\"},\"subscription\":\"s\"}";
        return http.post().uri("/payments/google-play/notifications" + (secret == null ? "" : "?secret=" + secret))
                .contentType(MediaType.APPLICATION_JSON).headers(h -> {
                    if (token != null) {
                        h.setBearerAuth(token);
                    }
                }).body(body.getBytes(StandardCharsets.UTF_8)).exchange((rq, res) -> read(res));
    }

    private Reply push(String secret, String token) {
        String note = "{\"version\":\"1.0\",\"packageName\":\"com.clozest.partner\",\"subscriptionNotification\":"
                + "{\"notificationType\":2,\"purchaseToken\":\"" + token + "\",\"subscriptionId\":\"" + PRODUCT + "\"}}";
        String body = "{\"message\":{\"data\":\"" + Base64.getEncoder().encodeToString(
                note.getBytes(StandardCharsets.UTF_8)) + "\",\"messageId\":\"1\"},\"subscription\":\"s\"}";
        return http.post().uri("/payments/google-play/notifications?secret=" + secret)
                .contentType(MediaType.APPLICATION_JSON).body(body.getBytes(StandardCharsets.UTF_8))
                .exchange((rq, res) -> read(res));
    }

    private Reply voided(String token) {
        String note = "{\"version\":\"1.0\",\"packageName\":\"com.clozest.partner\",\"voidedPurchaseNotification\":"
                + "{\"purchaseToken\":\"" + token + "\",\"orderId\":\"GPA.1\",\"productType\":1}}";
        String body = "{\"message\":{\"data\":\"" + Base64.getEncoder().encodeToString(
                note.getBytes(StandardCharsets.UTF_8)) + "\",\"messageId\":\"2\"},\"subscription\":\"s\"}";
        return http.post().uri("/payments/google-play/notifications?secret=" + PUSH_SECRET)
                .contentType(MediaType.APPLICATION_JSON).body(body.getBytes(StandardCharsets.UTF_8))
                .exchange((rq, res) -> read(res));
    }

    private static String event(String event, String sub, String status, long currentEnd, long createdAt,
                                String paymentId) {
        return "{\"entity\":\"event\",\"event\":\"" + event + "\",\"payload\":{\"subscription\":{\"entity\":{\"id\":\""
                + sub + "\",\"status\":\"" + status + "\",\"current_end\":"
                + (currentEnd == 0 ? "null" : Long.toString(currentEnd)) + ",\"notes\":{}}}"
                + (paymentId == null ? "" : ",\"payment\":{\"entity\":{\"id\":\"" + paymentId
                + "\",\"amount\":99900}}") + "},\"created_at\":" + createdAt + "}";
    }

    private Reply webhook(String body, String eventId) {
        return http.post().uri("/payments/razorpay/webhook").contentType(MediaType.APPLICATION_JSON).headers(h -> {
            h.set("X-Razorpay-Signature", hmac(WEBHOOK_SECRET, body));
            h.set("X-Razorpay-Event-Id", eventId);
        }).body(body.getBytes(StandardCharsets.UTF_8)).exchange((rq, res) -> read(res));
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

    private long count(String fromWhere) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
    }

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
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
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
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
        return new Reply(status, parsed, text);
    }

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
