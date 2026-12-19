package in.apnidukan.auth;

import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Continue with Google" for the email step, with a fake Google (its keys) and tokens signed here: what makes one count,
 * one use of the value it was asked with, an email somebody else has, and replacing a verified one. Client ids are made
 * up. Scenario rows: docs/scenarios.md section 34e.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, GoogleEmailIntegrationTest.Fakes.class})
class GoogleEmailIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-19T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String OURS = "customer-app.apps.googleusercontent.test";
    static final KeyPair GOOGLE = rsa();
    static final KeyPair OTHER = rsa();
    static HttpServer google;

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) throws IOException {
        TestContainers.register(registry);
        google = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        google.createContext("/certs", exchange -> {
            RSAPublicKey k = (RSAPublicKey) GOOGLE.getPublic();
            byte[] keys = ("{\"keys\":[{\"kty\":\"RSA\",\"alg\":\"RS256\",\"use\":\"sig\",\"kid\":\"k1\",\"n\":\""
                    + number(k.getModulus()) + "\",\"e\":\"" + number(k.getPublicExponent()) + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, keys.length);
            exchange.getResponseBody().write(keys);
            exchange.close();
        });
        google.start();
        registry.add("app.google-sign-in.client-ids", () -> " " + OURS + " , partner-app.apps.googleusercontent.test");
        registry.add("app.google-sign-in.certs-url",
                () -> "http://127.0.0.1:" + google.getAddress().getPort() + "/certs");
    }

    @AfterAll
    static void stopGoogle() {
        google.stop(0);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;

    RestClient http;
    UUID ravi;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1").build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        LAST_SMS.clear();
        ravi = UUID.randomUUID();
        TestData.bareUser(jdbc, ravi, "9000000002");
    }

    @Test
    void aGoogleAccountsEmailBecomesTheVerifiedOneWithoutACode() {
        Reply done = send(ravi, google(nonce(ravi), "Ravi.K@gmail.com").signWith(GOOGLE.getPrivate()).compact());
        assertThat(done.status()).as(done.text()).isEqualTo(200);
        assertThat(done.body().get("email")).isEqualTo("ravi.k@gmail.com");
        assertThat(verified(ravi)).isEqualTo("ravi.k@gmail.com");
        // Told on the account's own devices, as an emailed code's
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE type = 'EMAIL_ADDED'",
                Integer.class)).isPositive();
        // Our second client id, and a Workspace address
        UUID asha = UUID.randomUUID();
        TestData.bareUser(jdbc, asha, "9000000003");
        String work = google(nonce(asha), "asha@salon.example").claim("hd", "salon.example").audience().clear()
                .add("partner-app.apps.googleusercontent.test").and().signWith(GOOGLE.getPrivate()).compact();
        assertThat(send(asha, work).status()).isEqualTo(200);
        assertThat(verified(asha)).isEqualTo("asha@salon.example");
    }

    @Test
    void anyTokenThatIsntGooglesForUsNowAndForThisPersonIsRefusedWithOneAnswer() {
        Map<String, String> bad = new LinkedHashMap<>();
        String nonce = nonce(ravi);
        bad.put("another app's", google(nonce, "r@gmail.com").audience().clear().add("evil.apps.googleusercontent.test")
                .and().signWith(GOOGLE.getPrivate()).compact());
        bad.put("another issuer", google(nonce, "r@gmail.com").issuer("https://evil.example")
                .signWith(GOOGLE.getPrivate()).compact());
        bad.put("run out", google(nonce, "r@gmail.com").expiration(Date.from(NOW.minusSeconds(61)))
                .signWith(GOOGLE.getPrivate()).compact());
        bad.put("no end", google(nonce, "r@gmail.com").expiration(null).signWith(GOOGLE.getPrivate()).compact());
        bad.put("email not verified", google(nonce, "r@gmail.com").claim("email_verified", false)
                .signWith(GOOGLE.getPrivate()).compact());
        bad.put("signed by someone else", google(nonce, "r@gmail.com").signWith(OTHER.getPrivate()).compact());
        bad.put("unsigned", google(nonce, "r@gmail.com").compact());
        bad.put("signed with the public key as a secret", google(nonce, "r@gmail.com").signWith(
                io.jsonwebtoken.security.Keys.hmacShaKeyFor(GOOGLE.getPublic().getEncoded()), Jwts.SIG.HS256)
                .compact());
        bad.put("another value", google("not-the-one-given", "r@gmail.com").signWith(GOOGLE.getPrivate()).compact());
        bad.put("no value", google(null, "r@gmail.com").signWith(GOOGLE.getPrivate()).compact());
        bad.put("not a token", "abc");
        bad.forEach((what, token) -> {
            Reply r = send(ravi, token);
            assertThat(r.status()).as(what + ": " + r.text()).isEqualTo(400);
            assertThat(r.body().get("code")).as(what).isEqualTo("GOOGLE_TOKEN_INVALID");
        });
        assertThat(verified(ravi)).isNull();
        // None of them used the value up
        assertThat(send(ravi, google(nonce, "r@gmail.com").signWith(GOOGLE.getPrivate()).compact()).status())
                .isEqualTo(200);
    }

    @Test
    void aTokenWorksOnceForThePersonWhoAskedWithinTenMinutes() throws Exception {
        String token = google(nonce(ravi), "ravi@gmail.com").signWith(GOOGLE.getPrivate()).compact();
        // Taken by someone else, on their own account
        UUID thief = UUID.randomUUID();
        TestData.bareUser(jdbc, thief, "9000000009");
        assertThat(send(thief, token).body().get("code")).isEqualTo("GOOGLE_TOKEN_INVALID");
        nonce(thief);
        assertThat(send(thief, token).body().get("code")).isEqualTo("GOOGLE_TOKEN_INVALID");
        // Sent twice at the same moment: one of them
        CompletableFuture<Reply> one = CompletableFuture.supplyAsync(() -> send(ravi, token));
        CompletableFuture<Reply> two = CompletableFuture.supplyAsync(() -> send(ravi, token));
        assertThat(List.of(one.get().status(), two.get().status())).containsExactlyInAnyOrder(200, 400);
        assertThat(verified(thief)).isNull();
        // The value runs out
        String late = nonce(ravi);
        redis.expire("google-email-nonce:" + ravi, Duration.ofMillis(1));
        Thread.sleep(20);
        assertThat(send(ravi, google(late, "ravi@gmail.com").signWith(GOOGLE.getPrivate()).compact()).status())
                .isEqualTo(400);
    }

    @Test
    void anEmailAnotherAccountHasAndOneGoogleCantVouchForAreRefused() {
        UUID asha = UUID.randomUUID();
        TestData.user(jdbc, asha, "9000000003");
        jdbc.update("UPDATE users SET email = 'taken@gmail.com' WHERE id = ?", asha);
        Reply taken = send(ravi, google(nonce(ravi), "Taken@gmail.com").signWith(GOOGLE.getPrivate()).compact());
        assertThat(taken.status()).as(taken.text()).isEqualTo(409);
        assertThat(taken.body().get("code")).isEqualTo("EMAIL_IN_USE");
        assertThat(verified(asha)).isEqualTo("taken@gmail.com");

        Reply elsewhere = send(ravi, google(nonce(ravi), "ravi@yahoo.com").signWith(GOOGLE.getPrivate()).compact());
        assertThat(elsewhere.status()).isEqualTo(400);
        assertThat(elsewhere.body().get("code")).isEqualTo("GOOGLE_EMAIL_NOT_PROVEN");
        assertThat(verified(ravi)).isNull();
    }

    @Test
    void replacingAVerifiedEmailNeedsTheCodeSentToTheirPhone() {
        UUID asha = UUID.randomUUID();
        TestData.user(jdbc, asha, "9000000003");
        String before = verified(asha);
        String token = google(nonce(asha), "new@gmail.com").signWith(GOOGLE.getPrivate()).compact();
        Reply refused = send(asha, token);
        assertThat(refused.status()).as(refused.text()).isEqualTo(403);
        assertThat(refused.body().get("code")).isEqualTo("PHONE_CODE_REQUIRED");
        assertThat(verified(asha)).isEqualTo(before);

        assertThat(post("/auth/email/change-phone-code", Map.of(), asha).status()).isEqualTo(202);
        java.util.regex.Matcher code = java.util.regex.Pattern.compile("\\d{6}").matcher(LAST_SMS.get("9000000003"));
        assertThat(code.find()).isTrue();
        Reply done = post("/auth/email/google", Map.of("idToken", token, "phoneCode", code.group()), asha);
        assertThat(done.status()).as(done.text()).isEqualTo(200);   // the same token: the refusal didn't use it up
        assertThat(verified(asha)).isEqualTo("new@gmail.com");
    }

    @Test
    void triesAreLimitedAndSignedOutIsRefused() {
        nonce(ravi);
        for (int i = 0; i < 19; i++) {
            assertThat(send(ravi, "abc").status()).isEqualTo(400);
        }
        assertThat(send(ravi, "abc").status()).isEqualTo(429);
        Integer signedOut = http.post().uri("/auth/email/google/start")
                .exchange((rq, res) -> res.getStatusCode().value());
        assertThat(signedOut).isEqualTo(401);
    }

    // ---------- helpers ----------

    private String verified(UUID who) {
        return jdbc.query("SELECT email FROM users WHERE id = ? AND email_verified_at IS NOT NULL",
                (rs, i) -> rs.getString(1), who).stream().findFirst().orElse(null);
    }

    private String nonce(UUID who) {
        Reply r = post("/auth/email/google/start", Map.of(), who);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(r.body().get("expiresAt")).isEqualTo(NOW.plus(Duration.ofMinutes(10)).toString());
        // Kept in Redis no longer than that, so a nonce left behind is never good later
        assertThat(redis.getExpire("google-email-nonce:" + who)).isBetween(590L, 600L);
        return (String) r.body().get("nonce");
    }

    private Reply send(UUID who, String token) {
        return post("/auth/email/google", Map.of("idToken", token), who);
    }

    /** A token as Google makes one for our customer app; change what a test is about, then sign it. */
    private static JwtBuilder google(String nonce, String email) {
        return Jwts.builder().header().keyId("k1").and().issuer("https://accounts.google.com")
                .audience().add(OURS).and().subject("1234567890").claim("email", email)
                .claim("email_verified", true).claim("nonce", nonce).issuedAt(Date.from(NOW))
                .expiration(Date.from(NOW.plus(Duration.ofHours(1))));
    }

    private static KeyPair rsa() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String number(BigInteger n) {
        byte[] b = n.toByteArray();
        int from = b[0] == 0 ? 1 : 0;   // without the sign byte
        return Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOfRange(b, from, b.length));
    }

    private Reply post(String path, Map<String, ?> body, UUID who) {
        String token = jwt.issue(new AuthPrincipal(who, null, null, false), sessions.currentGeneration(who)).token();
        return http.post().uri(path).headers(h -> h.setBearerAuth(token)).contentType(MediaType.APPLICATION_JSON)
                .body(body).exchange((rq, res) -> {
                    String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
                    return new Reply(res.getStatusCode().value(), text.isBlank() ? new HashMap<>()
                            : (Map<?, ?>) JSON.readValue(text, Object.class), text);
                });
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private record Reply(int status, Map<?, ?> body, String text) {
    }
}
