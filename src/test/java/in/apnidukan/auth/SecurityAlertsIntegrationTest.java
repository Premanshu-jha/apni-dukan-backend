package in.apnidukan.auth;

import in.apnidukan.auth.domain.AdminDesignation;
import in.apnidukan.auth.domain.AdminRole;
import in.apnidukan.auth.service.AdminTeamService;
import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.salon.service.SalonSupportService;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.CapturingSenders.Email;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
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
import java.util.regex.Pattern;

import static in.apnidukan.support.CapturingSenders.ALERTS;
import static in.apnidukan.support.CapturingSenders.LAST_EMAIL;
import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static in.apnidukan.support.CapturingSenders.codeSentTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * H3 and M7 (pre-launch audit), end to end against real Postgres and Redis: the super admins are emailed on an admin
 * sign-in, on team changes, on a copied refresh token, and when one person looks up or deletes many walk-in numbers;
 * no alert carries a phone number, and a flood sends at most the hour's allowance.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(CapturingSenders.class)
class SecurityAlertsIntegrationTest {

    private static final String PHONE = "9848012345";
    private static final String EMAIL = "boss@example.com";
    /** Anything that looks like a phone number: 10 digits in a row. */
    private static final Pattern TEN_DIGITS = Pattern.compile("\\d{10}");

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired AdminTeamService team;
    @Autowired SalonSupportService support;
    @Autowired SecurityAlerts alerts;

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
    }

    @Test
    void anAdminSignInEmailsTheSuperAdminsWithoutTheirNumber() {
        superAdminWithEmail();
        Map<?, ?> signIn = signIn(PHONE, "Office laptop");
        String access = (String) signIn.get("accessToken");
        assertThat(post("/auth/admin-code/send", Map.of(), access).status()).isEqualTo(202);
        // A phone code alone isn't an admin sign-in: nothing yet
        assertThat(ALERTS).isEmpty();
        Reply ok = post("/auth/admin-code/verify", Map.of("code", codeSentTo(LAST_EMAIL, EMAIL)), access);
        assertThat(ok.status()).isEqualTo(200);

        Email alert = waitForAlerts(1).get(0);
        assertThat(alert.to()).isEqualTo(EMAIL);
        assertThat(alert.subject()).isEqualTo("Clozest security: Prem (super admin) signed in to the admin website");
        assertThat(alert.body()).contains("Prem (super admin) signed in to the Clozest admin website at")
                .contains("Team page");
        noNumbers(alert);
    }

    @Test
    void addingChangingAndRemovingAnAdminEachEmailWhatChangedButNeverTheNumbers() {
        UUID boss = superAdminWithEmail();
        AdminTeamService.Member ravi = team.add(boss, new AdminTeamService.MemberInput("9848054321",
                "ravi@example.com", "Ravi", AdminRole.ADMIN, AdminDesignation.SUPPORT, List.of()));
        Email added = waitForAlerts(1).get(0);
        assertThat(added.subject()).isEqualTo("Clozest security: an admin was added");
        assertThat(added.body()).startsWith("Prem added Ravi (support) to the Clozest team at");
        noNumbers(added);

        // A new phone number and a role that opens everything: both named, neither number written
        AdminTeamService.Member promoted = team.edit(boss, ravi.userId(), ravi.version(),
                new AdminTeamService.MemberInput("9848065432", "ravi@example.com", "Ravi", AdminRole.SUPER_ADMIN,
                        null, List.of()));
        Email changed = waitForAlerts(2).get(1);
        assertThat(changed.subject()).isEqualTo("Clozest security: an admin's access was changed");
        assertThat(changed.body()).contains("Prem changed Ravi (super admin) on the Clozest team")
                .contains("role support → super admin").contains("phone number changed");
        assertThat(changed.body()).doesNotContain("9848054321").doesNotContain("9848065432")
                .doesNotContain("54321").doesNotContain("65432");
        noNumbers(changed);

        // A rename alone changes nobody's access: no email
        AdminTeamService.Member renamed = team.edit(boss, ravi.userId(), promoted.version(),
                new AdminTeamService.MemberInput("9848065432", "ravi@example.com", "Ravi Kumar",
                        AdminRole.SUPER_ADMIN, null, List.of()));
        quiet();
        assertThat(ALERTS).hasSize(2);

        team.remove(boss, renamed.userId());
        Email removed = waitForAlerts(3).get(2);
        assertThat(removed.subject()).isEqualTo("Clozest security: an admin was removed");
        assertThat(removed.body()).startsWith("Prem removed Ravi Kumar (super admin) from the Clozest team at");
        noNumbers(removed);
    }

    @Test
    void aCopiedRefreshTokenEmailsTheSuperAdminsWithTheAccountIdOnly() {
        superAdminWithEmail();
        String customerPhone = "9848077777";
        Map<?, ?> first = signIn(customerPhone, "Phone");
        String refresh1 = (String) first.get("refreshToken");
        assertThat(post("/auth/refresh", Map.of("refreshToken", refresh1), null).status()).isEqualTo(200);
        // Coming back minutes after it was swapped: a copy
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - interval '2 minutes' "
                + "WHERE revoke_reason = 'ROTATED'");
        Reply reused = post("/auth/refresh", Map.of("refreshToken", refresh1), null);
        assertThat(reused.body().get("code")).isEqualTo("REFRESH_TOKEN_REUSED");

        Email alert = waitForAlerts(1).get(0);
        UUID customer = jdbc.queryForObject("SELECT id FROM users WHERE phone = ?", UUID.class, customerPhone);
        assertThat(alert.subject()).isEqualTo("Clozest security: a sign-in was copied");
        assertThat(alert.body()).contains("account id " + customer).contains("signed out at once")
                .doesNotContain(customerPhone).doesNotContain(refresh1);
        noNumbers(alert);

        // The same copy again is no new alarm (it ended the sessions once)
        post("/auth/refresh", Map.of("refreshToken", refresh1), null);
        quiet();
        assertThat(ALERTS).hasSize(1);
    }

    @Test
    void moreThan20WalkInLookupsInAnHourEmailOnceWithoutTheNumber() {
        UUID boss = superAdminWithEmail();   // super admins handle support too
        String walkIn = "9848011111";
        for (int i = 0; i < 20; i++) {
            support.lookUpWalkInNumber(boss, walkIn);
        }
        quiet();
        assertThat(ALERTS).isEmpty();   // 20 is within what support may need

        support.lookUpWalkInNumber(boss, walkIn);
        Email alert = waitForAlerts(1).get(0);
        assertThat(alert.subject()).isEqualTo("Clozest security: many walk-in number lookups by Prem");
        assertThat(alert.body()).contains("more than 20 walk-in numbers within an hour")
                .contains("the limit is 30 an hour").doesNotContain(walkIn);
        noNumbers(alert);

        for (int i = 0; i < 4; i++) {
            support.lookUpWalkInNumber(boss, walkIn);
        }
        quiet();
        assertThat(ALERTS).hasSize(1);   // once for the hour, not once per lookup
    }

    @Test
    void aBurstOfWalkInDeletesEmailsOnceWithoutTheNumberOrTheSalon() {
        UUID boss = superAdminWithEmail();
        UUID owner = UUID.randomUUID();
        UUID salon = UUID.randomUUID();
        TestData.user(jdbc, owner, "9848022222");
        TestData.salon(jdbc, salon, owner);
        support.deleteWalkInNumber(boss, salon, "9848033331");
        support.deleteWalkInNumber(boss, salon, "9848033332");
        quiet();
        assertThat(ALERTS).isEmpty();

        support.deleteWalkInNumber(boss, salon, "9848033333");
        Email alert = waitForAlerts(1).get(0);
        assertThat(alert.subject()).isEqualTo("Clozest security: walk-in numbers deleted in a burst by Prem");
        assertThat(alert.body()).contains("has deleted 3 walk-in numbers from salons within an hour")
                // Deepak 11: only the number (and what hangs on it) goes; the visits stay
                .contains("takes the walk-in's number out of that salon for good")
                .contains("the visits themselves stay").doesNotContain("walk-in's visits, birthday and messages")
                .doesNotContain("Test Shop").doesNotContain(salon.toString());
        noNumbers(alert);

        support.deleteWalkInNumber(boss, salon, "9848033334");
        quiet();
        assertThat(ALERTS).hasSize(1);
    }

    @Test
    void aFloodSendsAtMostTheHoursAllowanceOfOneKindAndOtherKindsStillGetThrough() {
        superAdminWithEmail();
        int allowance = SecurityAlerts.Kind.TOKEN_REUSED.perHour();
        for (int i = 0; i < allowance + 5; i++) {
            alerts.send(SecurityAlerts.Kind.TOKEN_REUSED, "test " + i, "flood");
        }
        waitForAlerts(allowance);
        quiet();
        assertThat(ALERTS).hasSize(allowance);

        // Another kind has its own allowance: a flood of one can't hide the others
        alerts.send(SecurityAlerts.Kind.ADMIN_CHANGED, "after the flood", "still sent");
        assertThat(waitForAlerts(allowance + 1).get(allowance).subject()).isEqualTo(
                "Clozest security: after the flood");
    }

    @Test
    void aNumberAnyCallerWritesIsHiddenBeforeItIsSent() {
        superAdminWithEmail();
        alerts.send(SecurityAlerts.Kind.ADMIN_CHANGED, "call 9848012345", "+91 98480 12345 or 09848012345, id "
                + "4d2c1a2b-1234-5678-9012-123456789012");
        Email alert = waitForAlerts(1).get(0);
        assertThat(alert.subject()).isEqualTo("Clozest security: call (number hidden)");
        assertThat(alert.body()).startsWith("(number hidden) or (number hidden), id "
                + "4d2c1a2b-1234-5678-9012-123456789012");   // an id is kept whole
        noNumbers(alert);
    }

    @Test
    void theUptimeCheckSeesOnlyUpAndEveryReplyCarriesARequestId() {
        // What an external uptime check calls: no token, and nothing in the answer but UP (no database details)
        RestClient root = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port")).build();
        Map<?, ?> health = root.get().uri("/actuator/health").exchange((rq, res) -> {
            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(res.getHeaders().getFirst("X-Request-Id")).matches("[0-9a-f]{16}");
            return res.bodyTo(Map.class);
        });
        assertThat(health.get("status")).isEqualTo("UP");
        // Only the status (and Spring's probe group names): no components, details, versions or database facts
        assertThat(health.keySet()).allSatisfy(k -> assertThat(k).isIn("status", "groups"));

        String first = http.get().uri("/auth/me").exchange((rq, res) -> res.getHeaders().getFirst("X-Request-Id"));
        String second = http.get().uri("/auth/me").exchange((rq, res) -> res.getHeaders().getFirst("X-Request-Id"));
        assertThat(first).matches("[0-9a-f]{16}");
        assertThat(second).matches("[0-9a-f]{16}").isNotEqualTo(first);   // one per request
    }

    // ---------------- helpers ----------------

    private static void noNumbers(Email alert) {
        String all = alert.subject() + "\n" + alert.body();
        assertThat(TEN_DIGITS.matcher(all.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
                "<id>")).find()).as(all).isFalse();
        assertThat(all).doesNotContain(PHONE).doesNotContain("@");
    }

    /** Waits up to 3 s for at least {@code n} alerts (they are sent in the background). */
    private static List<Email> waitForAlerts(int n) {
        long until = System.nanoTime() + 3_000_000_000L;
        while (ALERTS.size() < n && System.nanoTime() < until) {
            sleep(20);
        }
        assertThat(ALERTS).as("alerts sent").hasSizeGreaterThanOrEqualTo(n);
        return List.copyOf(ALERTS);
    }

    /** Gives a background email that shouldn't come the time it would take to arrive. */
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

    private UUID superAdminWithEmail() {
        signIn(PHONE, "First sign-in");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem', email = ?, email_verified_at = now() "
                + "WHERE phone = ?", EMAIL, PHONE);
        return jdbc.queryForObject("SELECT id FROM users WHERE phone = ?", UUID.class, PHONE);
    }

    private Map<?, ?> signIn(String phone, String device) {
        assertThat(post("/auth/otp/send", Map.of("phone", phone), null).status()).isEqualTo(202);
        Reply r = post("/auth/otp/verify", Map.of("phone", phone, "code", codeSentTo(LAST_SMS, phone),
                "device", device), null);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body();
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
