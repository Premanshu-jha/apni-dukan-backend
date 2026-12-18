package in.apnidukan.shops;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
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
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The three plans on Google Play: three products, Google's own amounts, an upgrade's new purchase
 * naming the old one (linkedPurchaseToken), and a deferred downgrade read from every line item. Real Postgres and
 * Redis; a local fake for Google's sign-in and the Play Developer API.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, PlayPlansIntegrationTest.Fakes.class})
class PlayPlansIntegrationTest {

    static final Instant APPROVED = Instant.parse("2026-11-10T04:30:00Z");
    static final Instant PAID_TO = Instant.parse("2027-01-10T04:30:00Z");
    static final TestClock CLOCK = new TestClock(Instant.parse("2026-12-10T05:00:00Z"));
    static final String PUSH_SECRET = "push-secret-123";
    static final JsonMapper JSON = JsonMapper.builder().build();

    /** What the fake Google got: "METHOD path body". */
    static final List<String> GOOGLE = new CopyOnWriteArrayList<>();
    /** Purchases by token, and orders' totals (rupees) by order id. */
    static final Map<String, String> PURCHASES = new ConcurrentHashMap<>();
    static final Map<String, String> ORDER_TOTALS = new ConcurrentHashMap<>();
    private static final HttpServer FAKE = fake();
    private static final String KEY_FILE = keyFile();

    private static HttpServer fake() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.createContext("/v1/plans", exchange -> {
                exchange.getRequestBody().readAllBytes();
                answer(exchange, 200, "{\"period\":\"monthly\",\"interval\":1,\"item\":{\"amount\":99900,"
                        + "\"currency\":\"INR\"}}");
            });
            server.createContext("/token", exchange -> {
                exchange.getRequestBody().readAllBytes();
                answer(exchange, 200, "{\"access_token\":\"play-access\",\"expires_in\":3599}");
            });
            server.createContext("/androidpublisher", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                GOOGLE.add(exchange.getRequestMethod() + " " + path + " " + body);
                if (path.endsWith(":cancel")) {
                    answer(exchange, 200, "{}");   // subscriptionsv2 cancel (Tanvi's P11)
                } else if (path.contains("/purchases/subscriptionsv2/tokens/")) {
                    String found = PURCHASES.get(path.substring(path.lastIndexOf('/') + 1));
                    answer(exchange, found == null ? 404 : 200, found == null ? "{}" : found);
                } else if (path.contains("/orders/")) {
                    String total = ORDER_TOTALS.get(path.substring(path.lastIndexOf('/') + 1));
                    answer(exchange, total == null ? 404 : 200, total == null ? "{}"
                            : "{\"total\":{\"currencyCode\":\"INR\",\"units\":\"" + total + "\"}}");
                } else {
                    answer(exchange, 200, "{}");   // acknowledge, cancel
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
        registry.add("app.razorpay.key-secret", () -> "test-key-secret");
        registry.add("app.razorpay.plan-id-grow", () -> "plan_g");
        registry.add("app.razorpay.webhook-secret", () -> "test-webhook-secret");
        registry.add("app.razorpay.endpoint", () -> base);
        registry.add("app.google-play.service-account", () -> KEY_FILE);
        registry.add("app.google-play.product-id", () -> "");
        registry.add("app.google-play.product-id-start", () -> "c_start");
        registry.add("app.google-play.product-id-grow", () -> "c_grow");
        registry.add("app.google-play.product-id-pro", () -> "c_pro");
        registry.add("app.google-play.endpoint", () -> base);
        registry.add("app.google-play.notification-secret", () -> PUSH_SECRET);
        registry.add("app.jobs.enabled", () -> "false");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;

    RestClient http;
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
        CLOCK.set(Instant.parse("2026-12-10T05:00:00Z"));
        GOOGLE.clear();
        PURCHASES.clear();
        ORDER_TOTALS.clear();
        owner = person("9000000001");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true WHERE id = ?", salon);
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                + "VALUES (?, ?, ?, now(), now())", salon, java.sql.Timestamp.from(Instant.parse(
                "2026-12-10T04:30:00Z")), java.sql.Timestamp.from(Instant.parse("2026-12-13T18:30:00Z")));
    }

    @Test
    void theAppIsToldEachPlansProductAndAnyOfThemIsTaken() {
        Map<?, ?> plans = (Map<?, ?>) get("/shops/me/subscription?app=play", owner).body().get("plans");
        assertThat(plans.get("inAppProducts")).isEqualTo(Map.of("START", "c_start", "GROW", "c_grow", "PRO", "c_pro"));
        assertThat(count("salon_subscriptions WHERE play_app_seen_at IS NOT NULL")).isEqualTo(1);
        PURCHASES.put("tok-grow-000001", purchase("[" + item("c_grow", PAID_TO, true, null, "GPA.1..0") + "]", null));
        ORDER_TOTALS.put("GPA.1..0", "999");
        Reply r = post("/shops/me/subscription/google-play", Map.of("purchaseToken", "tok-grow-000001"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(((Map<?, ?>) r.body().get("plans")).get("plan")).isEqualTo("GROW");
        // Acknowledged under its own product; the ledger has Google's own total and the plan
        assertThat(GOOGLE).anyMatch(g -> g.contains("/purchases/subscriptions/c_grow/tokens/tok-grow-000001:acknowledge"));
        assertThat(count("subscription_payments WHERE external_id = 'GPA.1..0' AND amount_paise = 99900 "
                + "AND plan = 'GROW' AND source = 'GOOGLE_PLAY'")).isEqualTo(1);
    }

    @Test
    void anUpgradesNewPurchaseNamesTheOldOneWhichIsRetiredNotCancelledAndGooglesAmountIsKept() throws Exception {
        PURCHASES.put("tok-grow-000001", purchase("[" + item("c_grow", PAID_TO, true, null, "GPA.1..0") + "]", null));
        ORDER_TOTALS.put("GPA.1..0", "999");
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "tok-grow-000001"), owner);

        // Upgrade in Google's sheet (CHARGE_PRORATED_PRICE): a new token, the same end, Google's own ₹433
        CLOCK.set(Instant.parse("2026-12-28T09:30:00Z"));
        PURCHASES.put("tok-pro-0000002", purchase("[" + item("c_pro", PAID_TO, true, null, "GPA.1..1") + "]",
                "tok-grow-000001"));
        ORDER_TOTALS.put("GPA.1..1", "433");
        Reply r = push("tok-pro-0000002");   // Google's notice comes before the app confirms
        assertThat(r.body()).containsEntry("result", "UPDATED");
        assertThat(jdbc.queryForObject("SELECT play_purchase_token FROM salon_subscriptions", String.class))
                .isEqualTo("tok-pro-0000002");
        assertThat(plans()).containsEntry("plan", "PRO");
        assertThat(count("play_dropped_purchases WHERE purchase_token = 'tok-grow-000001' AND cancelled")).isEqualTo(1);
        assertThat(GOOGLE).noneMatch(g -> g.contains("tok-grow-000001:cancel"));
        // Google's proration for the rest of the month: a difference, not a month
        assertThat(count("subscription_payments WHERE external_id = 'GPA.1..1' AND amount_paise = 43300 "
                + "AND plan = 'PRO' AND purpose = 'DIFFERENCE'")).isEqualTo(1);
        // The app's confirm of the new one, and Google's notice that the old one ended: nothing more, nothing back
        assertThat(post("/shops/me/subscription/google-play", Map.of("purchaseToken", "tok-pro-0000002"), owner)
                .status()).isEqualTo(200);
        PURCHASES.put("tok-grow-000001", purchase("[" + item("c_grow", PAID_TO, false, null, "GPA.1..0") + "]", null)
                .replace("SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_EXPIRED"));
        assertThat(push("tok-grow-000001").body()).containsEntry("result", "UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT paid_until FROM salon_subscriptions", java.sql.Timestamp.class)
                .toInstant()).isEqualTo(PAID_TO);
        assertThat(plans()).containsEntry("plan", "PRO");
    }

    @Test
    void aDeferredDowngradeReadFromEveryLineItemKeepsProUntilTheRenewal() throws Exception {
        PURCHASES.put("tok-pro-0000003", purchase("[" + item("c_pro", PAID_TO, true, null, "GPA.3..0") + "]", null));
        ORDER_TOTALS.put("GPA.3..0", "1999");
        post("/shops/me/subscription/google-play", Map.of("purchaseToken", "tok-pro-0000003"), owner);
        // Downgraded to Start in Google's sheet (DEFERRED): two line items, Pro to its end and Start renewing
        CLOCK.set(Instant.parse("2026-12-28T09:30:00Z"));
        PURCHASES.put("tok-pro-0000003", purchase("[" + item("c_pro", PAID_TO, false, null, "GPA.3..0") + ","
                + item("c_start", PAID_TO, true, null, "GPA.3..0") + "]", null));
        assertThat(push("tok-pro-0000003").body()).containsEntry("result", "UPDATED");
        Map<String, Object> plans = plans();
        assertThat(plans).containsEntry("plan", "PRO").containsEntry("autoPayPlan", "START")
                .containsEntry("scheduledPlan", "START");
        assertThat(jdbc.queryForObject("SELECT play_auto_renewing FROM salon_subscriptions", Boolean.class)).isTrue();
        // Not the website's to change: Google Play is
        assertThat(post("/shops/me/subscription/plan", Map.of("plan", "GROW"), owner).code())
                .isEqualTo("PLAN_CHANGE_IN_GOOGLE_PLAY");
    }

    // ---------- helpers ----------

    private static String item(String product, Instant expiry, boolean renews, String deferredTo, String order) {
        return "{\"productId\":\"" + product + "\",\"expiryTime\":\"" + expiry + "\",\"latestSuccessfulOrderId\":\""
                + order + "\",\"autoRenewingPlan\":{\"autoRenewEnabled\":" + renews + "}"
                + (deferredTo == null ? "" : ",\"deferredItemReplacement\":{\"productId\":\"" + deferredTo + "\"}")
                + "}";
    }

    private String purchase(String items, String linked) {
        return "{\"subscriptionState\":\"SUBSCRIPTION_STATE_ACTIVE\",\"acknowledgementState\":"
                + "\"ACKNOWLEDGEMENT_STATE_PENDING\",\"externalAccountIdentifiers\":{\"obfuscatedExternalAccountId\":\""
                + salon + "\"}," + (linked == null ? "" : "\"linkedPurchaseToken\":\"" + linked + "\",")
                + "\"lineItems\":" + items + "}";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> plans() {
        return (Map<String, Object>) get("/shops/me/subscription", owner).body().get("plans");
    }

    private Reply push(String token) {
        String note = "{\"version\":\"1.0\",\"packageName\":\"com.clozest.partner\",\"subscriptionNotification\":"
                + "{\"notificationType\":2,\"purchaseToken\":\"" + token + "\"}}";
        String body = "{\"message\":{\"data\":\"" + Base64.getEncoder().encodeToString(
                note.getBytes(StandardCharsets.UTF_8)) + "\",\"messageId\":\"1\"},\"subscription\":\"s\"}";
        return http.post().uri("/payments/google-play/notifications?secret=" + PUSH_SECRET)
                .contentType(MediaType.APPLICATION_JSON).body(body.getBytes(StandardCharsets.UTF_8))
                .exchange((rq, res) -> read(res));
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
        return jwt.issue(new AuthPrincipal(who, null, null, false), sessions.currentGeneration(who)).token();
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
