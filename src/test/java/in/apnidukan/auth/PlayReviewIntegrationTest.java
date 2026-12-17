package in.apnidukan.auth;

import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.CapturingSenders.Email;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static in.apnidukan.support.CapturingSenders.ALERTS;
import static in.apnidukan.support.CapturingSenders.LAST_EMAIL;
import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static in.apnidukan.support.CapturingSenders.codeSentTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * G1, the Play review number, end to end against real Postgres and Redis: Google's reviewer signs in with the
 * configured number and fixed code, no SMS, into a test account that stays signed in without OTP test mode; never
 * into a real account or a real salon; at most 10 tries an hour; every sign-in emailed to the super admins.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(CapturingSenders.class)
class PlayReviewIntegrationTest {

    private static final String REVIEW = "9848099999";
    private static final String CODE = "482915";
    private static final String BOSS = "9848012345";
    private static final String BOSS_EMAIL = "boss@example.com";

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.auth.play-review.phone", () -> REVIEW);
        registry.add("app.auth.play-review.code", () -> CODE);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;

    RestClient http;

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
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        ALERTS.clear();
        CapturingSenders.emailDown = false;
        superAdminWithEmail();
        ALERTS.clear();
    }

    @Test
    void theReviewerSignsInWithTheFixedCodeNoSmsAndTheSuperAdminsAreTold() {
        assertThat(post("/auth/otp/send", Map.of("phone", REVIEW), null).status()).isEqualTo(202);
        assertThat(LAST_SMS).doesNotContainKey(REVIEW);   // no SMS, ever
        Reply in = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE, "device", "Pixel 9"), null);
        assertThat(in.status()).as(in.body().toString()).isEqualTo(200);

        UUID review = id(REVIEW);
        assertThat(jdbc.queryForObject("SELECT test_account FROM users WHERE id = ?", Boolean.class, review)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_events WHERE event = 'PLAY_REVIEW_SIGN_IN' "
                + "AND by_user = ?", Integer.class, review)).isEqualTo(1);
        Email alert = waitForAlert();
        assertThat(alert.to()).isEqualTo(BOSS_EMAIL);
        assertThat(alert.subject()).isEqualTo("Clozest security: the Play review number signed in");
        assertThat(alert.body()).contains("on \"Pixel 9\"").doesNotContain(REVIEW).doesNotContain(CODE);
        assertThat(alert.body()).doesNotContainPattern("\\d{10}");

        // OTP test mode is off: a test account would be signed out at its refresh; the reviewer stays (a 7-day review)
        Reply refreshed = post("/auth/refresh", Map.of("refreshToken", in.body().get("refreshToken")), null);
        assertThat(refreshed.status()).as(refreshed.body().toString()).isEqualTo(200);
    }

    @Test
    void aWrongCodeIsRefusedAndTenTriesAnHourIsTheLimitWithOneAlert() {
        Reply wrong = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", "482916"), null);
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.body().get("code")).isEqualTo("WRONG_CODE");
        for (int i = 0; i < 9; i++) {
            post("/auth/otp/verify", Map.of("phone", REVIEW, "code", "000001"), null);
        }
        // The 11th try is refused even with the right code
        Reply limited = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.body().get("code")).isEqualTo("TOO_MANY_REQUESTS");
        post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        Email alert = waitForAlert();
        assertThat(alert.subject()).isEqualTo("Clozest security: the Play review code is being guessed");
        quiet();
        assertThat(ALERTS).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE phone = ?", Integer.class, REVIEW)).isZero();
    }

    @Test
    void neverARealAccountWithThatNumber() {
        TestData.user(jdbc, UUID.randomUUID(), REVIEW);   // a real person's account (not a test account)
        Reply refused = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body().get("code")).isEqualTo("WRONG_CODE");
        assertThat(ALERTS).isEmpty();
    }

    @Test
    void neverAnAdminEvenOneMarkedAsATestAccount() {
        // 24.7, the admin half: an admin's account with the review number gets no fixed code, test account or not
        UUID admin = UUID.randomUUID();
        TestData.user(jdbc, admin, REVIEW);
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT', test_account = true "
                + "WHERE id = ?", admin);
        Reply refused = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body().get("code")).isEqualTo("WRONG_CODE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_events WHERE event = 'PLAY_REVIEW_SIGN_IN'",
                Integer.class)).isZero();
        assertThat(ALERTS).isEmpty();
    }

    /**
     * N6: a real account with the review number stops a server from starting; leave none behind for a context made
     * later on the same database.
     */
    @AfterEach
    void noRealAccountWithTheReviewNumberLeft() {
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL WHERE phone = ? AND NOT test_account",
                REVIEW);
    }

    @Test
    void neverARealSalonAtSignInOrAtTheNextRefresh() {
        Reply in = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        assertThat(in.status()).isEqualTo(200);
        UUID review = id(REVIEW);
        UUID realOwner = UUID.randomUUID();
        UUID realSalon = UUID.randomUUID();
        TestData.user(jdbc, realOwner, "9848022222");
        TestData.salon(jdbc, realSalon, realOwner);
        TestData.member(jdbc, realSalon, review, "HELPER");   // made a helper in a real salon somehow

        Reply refreshed = post("/auth/refresh", Map.of("refreshToken", in.body().get("refreshToken")), null);
        assertThat(refreshed.status()).isEqualTo(401);
        Reply again = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        assertThat(again.status()).isEqualTo(400);
        assertThat(again.body().get("code")).isEqualTo("WRONG_CODE");
    }

    @Test
    void itsOwnTestSalonsEditCodeIsTheFixedCodeWithNoSms() {
        Reply in = post("/auth/otp/verify", Map.of("phone", REVIEW, "code", CODE), null);
        UUID review = id(REVIEW);
        TestData.salon(jdbc, UUID.randomUUID(), review);   // the approved review salon, owned by the review account
        String access = (String) in.body().get("accessToken");
        assertThat(post("/auth/me/edit-code", Map.of(), access).status()).isEqualTo(202);
        assertThat(LAST_SMS).doesNotContainKey(REVIEW);
        assertThat(post("/auth/me/edit-unlock", Map.of("code", "482916"), access).status()).isEqualTo(400);
        Reply unlocked = post("/auth/me/edit-unlock", Map.of("code", CODE), access);
        assertThat(unlocked.status()).as(unlocked.body().toString()).isEqualTo(200);
    }

    @Test
    void everyOtherNumberSignsInAsBefore() {
        assertThat(post("/auth/otp/send", Map.of("phone", "9848055555"), null).status()).isEqualTo(202);
        String code = codeSentTo(LAST_SMS, "9848055555");
        Reply fixed = post("/auth/otp/verify", Map.of("phone", "9848055555", "code", CODE.equals(code) ? "000001" : CODE),
                null);
        assertThat(fixed.status()).isEqualTo(400);   // the review code is nobody else's
        assertThat(post("/auth/otp/verify", Map.of("phone", "9848055555", "code", code), null).status())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT test_account FROM users WHERE phone = '9848055555'", Boolean.class))
                .isFalse();
    }

    // ---------------- helpers ----------------

    private UUID id(String phone) {
        return jdbc.queryForObject("SELECT id FROM users WHERE phone = ?", UUID.class, phone);
    }

    private static Email waitForAlert() {
        long until = System.nanoTime() + 3_000_000_000L;
        while (ALERTS.isEmpty() && System.nanoTime() < until) {
            sleep(20);
        }
        assertThat(ALERTS).as("alert sent").isNotEmpty();
        return List.copyOf(ALERTS).get(0);
    }

    private static void quiet() {
        sleep(300);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void superAdminWithEmail() {
        assertThat(post("/auth/otp/send", Map.of("phone", BOSS), null).status()).isEqualTo(202);
        Reply r = post("/auth/otp/verify", Map.of("phone", BOSS, "code", codeSentTo(LAST_SMS, BOSS)), null);
        assertThat(r.status()).isEqualTo(200);
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem', email = ?, email_verified_at = now() "
                + "WHERE phone = ?", BOSS_EMAIL, BOSS);
    }

    private Reply post(String path, Object body, String token) {
        return http.post().uri(path)
                .headers(h -> {
                    if (token != null) {
                        h.setBearerAuth(token);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((rq, res) -> reply(res));
    }

    private static Reply reply(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse res)
            throws java.io.IOException {
        int status = res.getStatusCode().value();
        Map<?, ?> body = status == 202 || status == 204 ? Map.of() : res.bodyTo(Map.class);
        return new Reply(status, body == null ? Map.of() : body);
    }

    private record Reply(int status, Map<?, ?> body) {
    }
}
