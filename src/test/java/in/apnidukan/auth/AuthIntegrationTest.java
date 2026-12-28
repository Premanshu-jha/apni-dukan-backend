package in.apnidukan.auth;

import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static in.apnidukan.support.CapturingSenders.LAST_EMAIL;
import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static in.apnidukan.support.CapturingSenders.codeSentTo;
import static in.apnidukan.support.CapturingSenders.messageTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sign-in end to end, against real Postgres and Redis in Docker: OTP, tokens, refresh rotation, sign-out,
 * email verification, recovery, limits and CORS.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, in.apnidukan.support.RecordingPushes.class})
class AuthIntegrationTest {

    private static final String PHONE = "9848012345";

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.auth.ipv6-sends-per-hour", () -> "3");   // configurable, and separate from IPv4's
        registry.add("app.cleanup.batch", () -> "2");   // the cleanup deletes in slices
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired in.apnidukan.auth.service.SignInCleanupJob signInCleanup;
    @Autowired in.apnidukan.common.security.SessionRevocations revocations;
    @Autowired in.apnidukan.auth.service.AuthService authService;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired in.apnidukan.common.security.JwtService jwt;
    @Autowired in.apnidukan.notifications.service.NotificationSendJob sendJob;
    @Autowired in.apnidukan.notifications.repo.NotificationStore notificationStore;
    @Autowired in.apnidukan.notifications.service.AccountWipeJob accountWipe;
    @Autowired in.apnidukan.notifications.service.MessageCleanupJob messageCleanup;

    RestClient http;
    String base;

    @BeforeEach
    void setUp() {
        base = "http://localhost:" + environment.getProperty("local.server.port");
        http = RestClient.builder()
                // JDK client: the Apache client pulled in by Testcontainers silently retries 429 replies
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory()).baseUrl(base + "/api/v1").build();
        in.apnidukan.support.TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        CapturingSenders.LAST_OTP_APP.clear();
        CapturingSenders.emailDown = false;
    }

    @Test
    void theSignInCodeIsSentForTheAppThatAskedAndAnUnknownOrMissingAppGetsThePlainCode() {
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE, "app", "partner"), null).status()).isEqualTo(202);
        assertThat(CapturingSenders.LAST_OTP_APP.get(PHONE)).isEqualTo("PARTNER");
        Reply signIn = post("/auth/otp/verify", Map.of("phone", PHONE, "code", codeSentTo(LAST_SMS, PHONE)), null);
        assertThat(signIn.status()).isEqualTo(200);

        post("/auth/otp/send", Map.of("phone", PHONE, "app", "CUSTOMER"), null);
        assertThat(CapturingSenders.LAST_OTP_APP.get(PHONE)).isEqualTo("CUSTOMER");

        // An older app sends no "app"; a value we don't know is no error either: both get the plain code SMS
        assertThat(post("/auth/otp/send", Map.of("phone", "9848012346"), null).status()).isEqualTo(202);
        assertThat(CapturingSenders.LAST_OTP_APP.get("9848012346")).isEqualTo("none");
        assertThat(post("/auth/otp/send", Map.of("phone", "9848012347", "app", "watch"), null).status()).isEqualTo(202);
        assertThat(CapturingSenders.LAST_OTP_APP.get("9848012347")).isEqualTo("none");
    }

    @Test
    void firstSignInCreatesTheAccountAndTheTokenOpensProtectedEndpoints() {
        assertThat(post("/auth/otp/send", Map.of("phone", "+91 98480 12345"), null).status()).isEqualTo(202);
        String code = codeSentTo(LAST_SMS, PHONE);

        Reply signIn = post("/auth/otp/verify", Map.of("phone", PHONE, "code", code, "device", "Test phone"), null);
        assertThat(signIn.status()).isEqualTo(200);
        assertThat(signIn.body().get("newUser")).isEqualTo(true);
        String access = (String) signIn.body().get("accessToken");

        Reply me = get("/auth/me", access);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.body().get("phone")).isEqualTo(PHONE);

        // Second sign-in with the same phone: same account, not new
        post("/auth/otp/send", Map.of("phone", PHONE), null);
        Reply again = post("/auth/otp/verify", Map.of("phone", PHONE, "code", codeSentTo(LAST_SMS, PHONE)), null);
        assertThat(again.body().get("newUser")).isEqualTo(false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(1);
    }

    @Test
    void codeWorksOnlyOnce() {
        post("/auth/otp/send", Map.of("phone", PHONE), null);
        String code = codeSentTo(LAST_SMS, PHONE);
        assertThat(post("/auth/otp/verify", Map.of("phone", PHONE, "code", code), null).status()).isEqualTo(200);
        Reply reuse = post("/auth/otp/verify", Map.of("phone", PHONE, "code", code), null);
        assertThat(reuse.status()).isEqualTo(400);
        assertThat(reuse.body().get("code")).isEqualTo("CODE_EXPIRED");
    }

    @Test
    void fiveWrongCodesDestroyTheCode() {
        post("/auth/otp/send", Map.of("phone", PHONE), null);
        String real = codeSentTo(LAST_SMS, PHONE);
        String wrong = real.equals("000000") ? "111111" : "000000";
        for (int i = 1; i <= 4; i++) {
            Reply r = post("/auth/otp/verify", Map.of("phone", PHONE, "code", wrong), null);
            assertThat(r.status()).as(r.body().toString()).isEqualTo(400);
            assertThat(r.body().get("code")).isEqualTo("WRONG_CODE");
            assertThat(((Map<?, ?>) r.body().get("details")).get("attemptsLeft")).isEqualTo(5 - i);
        }
        Reply fifth = post("/auth/otp/verify", Map.of("phone", PHONE, "code", wrong), null);
        assertThat(fifth.status()).as(fifth.body().toString()).isEqualTo(429);
        assertThat(fifth.body().get("code")).isEqualTo("TOO_MANY_ATTEMPTS");

        // Even the real code no longer works: a new one has to be requested
        Reply afterwards = post("/auth/otp/verify", Map.of("phone", PHONE, "code", real), null);
        assertThat(afterwards.status()).as(afterwards.body().toString()).isEqualTo(400);
        assertThat(afterwards.body().get("code")).isEqualTo("CODE_EXPIRED");
    }

    @Test
    void everyCounterInRedisAlwaysHasATimer() {
        post("/auth/otp/send", Map.of("phone", PHONE), null);
        post("/auth/otp/verify", Map.of("phone", PHONE, "code", "000000".equals(codeSentTo(LAST_SMS, PHONE))
                ? "111111" : "000000"), null);
        // Counters that never expired would block that phone or network forever
        for (String key : redis.keys("*")) {
            assertThat(redis.getExpire(key)).as(key).isPositive();
        }
        assertThat(redis.keys("*")).contains("rl:otp-send-all:LOGIN:" + PHONE, "rl:otp-fail-all:LOGIN:" + PHONE,
                "rl:sms-day", "otp:LOGIN:" + PHONE, "otp:LOGIN:" + PHONE + ":tries");
        assertThat(redis.keys("rl:otp-send:LOGIN:" + PHONE + ":*")).hasSize(1);
        assertThat(redis.keys("rl:otp-send-day:LOGIN:" + PHONE + ":*")).hasSize(1);
        assertThat(redis.keys("rl:otp-fail:LOGIN:" + PHONE + ":*")).hasSize(1);
        assertThat(redis.keys("rl:ip-send:*")).hasSize(1);
        assertThat(redis.keys("rl:ip-verify:*")).hasSize(1);
    }

    @Test
    void onlyThreeCodesPerTenMinutes() {
        for (int i = 0; i < 3; i++) {
            assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).status()).isEqualTo(202);
        }
        Reply fourth = post("/auth/otp/send", Map.of("phone", PHONE), null);
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(fourth.body().get("code")).isEqualTo("TOO_MANY_CODES");
        // The app is told how long to wait (up to 10 minutes)
        assertThat(Integer.parseInt(fourth.retryAfter())).isBetween(1, 600);
    }

    @Test
    void invalidPhoneIsRefused() {
        Reply r = post("/auth/otp/send", Map.of("phone", "12345"), null);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("code")).isEqualTo("INVALID_PHONE");
    }

    @Test
    void eachSignInIsItsOwnSessionKeptThroughRefreshes() {
        Map<?, ?> first = signIn(PHONE).body();
        java.util.UUID session = jwt.parse((String) first.get("accessToken")).sessionId();
        assertThat(session).isNotNull();
        Reply rotated = post("/auth/refresh", Map.of("refreshToken", first.get("refreshToken")), null);
        assertThat(rotated.status()).as(rotated.body().toString()).isEqualTo(200);
        assertThat(jwt.parse((String) rotated.body().get("accessToken")).sessionId()).isEqualTo(session);
        // Another device (a new sign-in): another session
        Map<?, ?> second = signIn(PHONE).body();
        assertThat(jwt.parse((String) second.get("accessToken")).sessionId()).isNotEqualTo(session);
        // A token from before sessions were named: its next swap starts one, with its own id, and keeps it
        jdbc.update("UPDATE refresh_tokens SET session_id = NULL");
        Reply old = post("/auth/refresh", Map.of("refreshToken", second.get("refreshToken")), null);
        assertThat(old.status()).isEqualTo(200);
        java.util.UUID named = jwt.parse((String) old.body().get("accessToken")).sessionId();
        assertThat(named).isNotNull().isNotEqualTo(session);
        Reply again = post("/auth/refresh", Map.of("refreshToken", old.body().get("refreshToken")), null);
        assertThat(jwt.parse((String) again.body().get("accessToken")).sessionId()).isEqualTo(named);
    }

    @Test
    void refreshRotatesAndAReusedRefreshTokenSignsOutEverywhere() {
        Map<?, ?> first = signIn(PHONE).body();
        String refresh1 = (String) first.get("refreshToken");
        String access1 = (String) first.get("accessToken");

        Reply rotated = post("/auth/refresh", Map.of("refreshToken", refresh1), null);
        assertThat(rotated.status()).isEqualTo(200);
        String refresh2 = (String) rotated.body().get("refreshToken");
        assertThat(refresh2).isNotEqualTo(refresh1);
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - interval '5 seconds' "
                + "WHERE revoke_reason = 'ROTATED'");   // a moment later, as a reload would come

        // Coming back right away, before the new one was used, is the app that reloaded mid-refresh: a new pair
        Reply retry = post("/auth/refresh", Map.of("refreshToken", refresh1), null);
        assertThat(retry.status()).isEqualTo(200);
        assertThat(get("/auth/me", (String) rotated.body().get("accessToken")).status()).isEqualTo(200);
        refresh2 = (String) retry.body().get("refreshToken");

        // Coming back minutes later means it was copied: refused, and the new one stops working too
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - interval '2 minutes' WHERE revoke_reason = 'ROTATED'");
        Reply reused = post("/auth/refresh", Map.of("refreshToken", refresh1), null);
        assertThat(reused.status()).isEqualTo(401);
        assertThat(reused.body().get("code")).isEqualTo("REFRESH_TOKEN_REUSED");
        assertThat(post("/auth/refresh", Map.of("refreshToken", refresh2), null).status()).isEqualTo(401);

        // ...and the access tokens already handed out stop at once, not after 15 minutes
        Reply me = get("/auth/me", access1);
        assertThat(me.status()).isEqualTo(401);
        assertThat(me.body().get("code")).isEqualTo("SIGNED_OUT");
        assertThat(get("/auth/me", (String) rotated.body().get("accessToken")).status()).isEqualTo(401);

        // Signing in again works normally
        Map<?, ?> fresh = signIn(PHONE).body();
        assertThat(get("/auth/me", (String) fresh.get("accessToken")).status()).isEqualTo(200);

        // Whoever holds the copied token can't keep signing the owner out: it works as an alarm only once
        Reply again = post("/auth/refresh", Map.of("refreshToken", refresh1), null);
        assertThat(again.body().get("code")).isEqualTo("INVALID_REFRESH_TOKEN");
        assertThat(get("/auth/me", (String) fresh.get("accessToken")).status()).isEqualTo(200);
        assertThat(post("/auth/refresh", Map.of("refreshToken", fresh.get("refreshToken")), null).status())
                .isEqualTo(200);
    }

    // ---------- the refresh grace ----------

    /** Signs in and swaps the first refresh token once: [old token, its successor]. */
    private String[] swappedOnce() {
        String r1 = (String) signIn(PHONE).body().get("refreshToken");
        Reply swapped = post("/auth/refresh", Map.of("refreshToken", r1), null);
        assertThat(swapped.status()).isEqualTo(200);
        return new String[] {r1, (String) swapped.body().get("refreshToken")};
    }

    /** Moves the swap of every swapped token this far into the past. */
    private void swappedAgo(int seconds) {
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - make_interval(secs => ?) "
                + "WHERE revoke_reason = 'ROTATED'", seconds);
    }

    @Test
    void anAppThatReloadedMidRefreshGetsANewPairAndTheUnusedSuccessorStops() {
        String[] t = swappedOnce();
        swappedAgo(5);
        Reply again = post("/auth/refresh", Map.of("refreshToken", t[0]), null);
        assertThat(again.status()).isEqualTo(200);
        String r3 = (String) again.body().get("refreshToken");
        // The successor the app never saved no longer works, and is no alarm (just "sign in again")
        Reply lost = post("/auth/refresh", Map.of("refreshToken", t[1]), null);
        assertThat(lost.body().get("code")).isEqualTo("INVALID_REFRESH_TOKEN");
        assertThat(post("/auth/refresh", Map.of("refreshToken", r3), null).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE revoked_at IS NULL", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void aThiefUsingTheGraceIsCaughtWhenTheRealPhoneShowsTheReplacedToken() {
        String[] t = swappedOnce();   // the real phone holds t[1]
        swappedAgo(5);
        Reply thief = post("/auth/refresh", Map.of("refreshToken", t[0]), null);   // a copy of the old token
        assertThat(thief.status()).isEqualTo(200);
        String stolen = (String) thief.body().get("refreshToken");
        assertThat(jdbc.queryForObject("SELECT revoke_reason FROM refresh_tokens WHERE token_hash = ?", String.class,
                in.apnidukan.auth.service.Hashing.sha256Hex(t[1]))).isEqualTo("GRACE_REPLACED");
        // Within the grace the replaced token is only "sign in again"
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[1]), null).body().get("code"))
                .isEqualTo("INVALID_REFRESH_TOKEN");
        // After it, the real phone sending it means someone else had the old token: everything is signed out
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - interval '31 seconds' "
                + "WHERE revoke_reason = 'GRACE_REPLACED'");
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[1]), null).body().get("code"))
                .isEqualTo("REFRESH_TOKEN_REUSED");
        assertThat(post("/auth/refresh", Map.of("refreshToken", stolen), null).status()).isEqualTo(401);
        // Only once: it can't be used to keep signing the owner out
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[1]), null).body().get("code"))
                .isEqualTo("INVALID_REFRESH_TOKEN");
    }

    @Test
    void theGraceGivesNoPairToAnExpiredTokenOrATestAccountOutOfTestMode() {
        String[] t = swappedOnce();
        swappedAgo(5);
        jdbc.update("UPDATE refresh_tokens SET expires_at = now() - interval '1 second' WHERE revoke_reason = 'ROTATED'");
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[0]), null).body().get("code"))
                .isEqualTo("REFRESH_TOKEN_EXPIRED");
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[1]), null).status()).isEqualTo(200);   // untouched

        String[] u = swappedOnce();
        swappedAgo(5);
        jdbc.update("UPDATE refresh_tokens SET expires_at = now() + interval '1 day' WHERE revoke_reason = 'ROTATED'");
        jdbc.update("UPDATE users SET test_account = true WHERE phone = ?", PHONE);   // test mode is off
        assertThat(post("/auth/refresh", Map.of("refreshToken", u[0]), null).body().get("code"))
                .isEqualTo("TEST_MODE_OFF");
    }

    @Test
    void swapTimesAreTheDatabasesClock() {
        java.time.OffsetDateTime before = jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class);
        String[] t = swappedOnce();
        java.time.OffsetDateTime after = jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class);
        java.time.OffsetDateTime swapped = jdbc.queryForObject("SELECT revoked_at FROM refresh_tokens "
                + "WHERE token_hash = ?", java.time.OffsetDateTime.class, in.apnidukan.auth.service.Hashing.sha256Hex(t[0]));
        assertThat(swapped).isBetween(before, after);
    }

    @Test
    void anOldTokenWithin60SecondsAfterItsSuccessorWasUsedOnlyGetsSignInAgain() {
        String[] t = swappedOnce();
        String r3 = (String) post("/auth/refresh", Map.of("refreshToken", t[1]), null).body().get("refreshToken");
        swappedAgo(5);
        Reply old = post("/auth/refresh", Map.of("refreshToken", t[0]), null);
        assertThat(old.status()).isEqualTo(401);
        assertThat(old.body().get("code")).isEqualTo("INVALID_REFRESH_TOKEN");
        assertThat(post("/auth/refresh", Map.of("refreshToken", r3), null).status()).isEqualTo(200);   // intact
    }

    @Test
    void anOldTokenBetween30And60SecondsOnlyGetsSignInAgainAndLaterIsACopy() {
        String[] t = swappedOnce();
        swappedAgo(31);
        Reply late = post("/auth/refresh", Map.of("refreshToken", t[0]), null);
        assertThat(late.body().get("code")).isEqualTo("INVALID_REFRESH_TOKEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE revoked_at IS NULL", Integer.class))
                .isEqualTo(1);   // the successor still works
        swappedAgo(30);   // 61 s
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[0]), null).body().get("code"))
                .isEqualTo("REFRESH_TOKEN_REUSED");
        assertThat(post("/auth/refresh", Map.of("refreshToken", t[1]), null).status()).isEqualTo(401);
    }

    @Test
    void withNoGraceASwappedTokenGetsNoNewPair() throws Exception {
        Object service = org.springframework.test.util.AopTestUtils.getTargetObject(authService);
        Object grace = org.springframework.test.util.ReflectionTestUtils.getField(service, "refreshGrace");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "refreshGrace", java.time.Duration.ZERO);
        try {
            String[] t = swappedOnce();
            swappedAgo(1);   // no grace: just "sign in again" (the 60 s retry rule), no new pair
            assertThat(post("/auth/refresh", Map.of("refreshToken", t[0]), null).body().get("code"))
                    .isEqualTo("INVALID_REFRESH_TOKEN");
            swappedAgo(60);
            assertThat(post("/auth/refresh", Map.of("refreshToken", t[0]), null).body().get("code"))
                    .isEqualTo("REFRESH_TOKEN_REUSED");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "refreshGrace", grace);
        }
    }

    @Test
    void twoRefreshesWithTheSameTokenAtOnceNeverForkTheChain() throws Exception {
        Map<?, ?> session = signIn(PHONE).body();
        String r1 = (String) session.get("refreshToken");
        String userId = (String) ((Map<?, ?>) session.get("user")).get("id");
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
        java.util.concurrent.CountDownLatch holding = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(3);
        try {
            // Both arrive while the person's row is held (as by a refresh in progress), then run one after the other
            Future<?> holder = threads.submit(() -> tx.executeWithoutResult(s -> {
                jdbc.queryForList("SELECT id FROM users WHERE id = ?::uuid FOR UPDATE", userId);
                holding.countDown();
                try {
                    release.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(holding.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Future<Reply> a = threads.submit(() -> post("/auth/refresh", Map.of("refreshToken", r1), null));
            Future<Reply> b = threads.submit(() -> post("/auth/refresh", Map.of("refreshToken", r1), null));
            for (int i = 0; i < 100 && waitingForLocks() < 2; i++) {
                Thread.sleep(50);
            }
            assertThat(waitingForLocks()).isEqualTo(2);
            release.countDown();
            holder.get(30, java.util.concurrent.TimeUnit.SECONDS);
            List<Reply> both = List.of(a.get(30, java.util.concurrent.TimeUnit.SECONDS),
                    b.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(both).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
            assertThat(both.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().body().get("code"))
                    .isEqualTo("TRY_AGAIN");
        } finally {
            release.countDown();
            threads.shutdown();
        }
        // One live token: the chain didn't fork
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE revoked_at IS NULL", Integer.class))
                .isEqualTo(1);
    }

    private int waitingForLocks() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                + "AND query ILIKE '%from users%update%'", Integer.class);
        return n == null ? 0 : n;
    }

    @Test
    void anOldDeviceTryingItsSignedOutTokenDoesNotSignOutTheOthers() {
        Map<?, ?> phoneA = signIn(PHONE).body();
        Map<?, ?> phoneB = signIn(PHONE).body();
        post("/auth/logout", Map.of("refreshToken", phoneA.get("refreshToken")), null);

        Reply r = post("/auth/refresh", Map.of("refreshToken", phoneA.get("refreshToken")), null);
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.body().get("code")).isEqualTo("INVALID_REFRESH_TOKEN");
        assertThat(get("/auth/me", (String) phoneB.get("accessToken")).status()).isEqualTo(200);
        assertThat(post("/auth/refresh", Map.of("refreshToken", phoneB.get("refreshToken")), null).status())
                .isEqualTo(200);
    }

    @Test
    void logoutEndsTheSession() {
        String refresh = (String) signIn(PHONE).body().get("refreshToken");
        assertThat(post("/auth/logout", Map.of("refreshToken", refresh), null).status()).isEqualTo(204);
        assertThat(post("/auth/refresh", Map.of("refreshToken", refresh), null).status()).isEqualTo(401);
    }

    @Test
    void protectedEndpointsNeedAValidToken() {
        Reply none = get("/auth/me", null);
        assertThat(none.status()).isEqualTo(401);
        assertThat(none.body().get("code")).isEqualTo("NOT_SIGNED_IN");

        Reply forged = get("/auth/me", "not.a.real.token");
        assertThat(forged.status()).isEqualTo(401);
        assertThat(forged.body().get("code")).isEqualTo("INVALID_TOKEN");
    }

    @Test
    void adminPagesNeedAnAdminAccount() {
        String access = (String) signIn(PHONE).body().get("accessToken");
        Reply r = get("/admin/shops", access);
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.body().get("code")).isEqualTo("FORBIDDEN");
    }

    @Test
    void emailIsVerifiedWithACode() {
        String access = (String) signIn(PHONE).body().get("accessToken");
        assertThat(post("/auth/email/send-code", Map.of("email", " Sharma.Store@Gmail.com "), access).status())
                .isEqualTo(202);
        String code = codeSentTo(LAST_EMAIL, "sharma.store@gmail.com");

        Reply verified = post("/auth/email/verify", Map.of("email", "sharma.store@gmail.com", "code", code), access);
        assertThat(verified.status()).isEqualTo(200);
        assertThat(verified.body().get("email")).isEqualTo("sharma.store@gmail.com");
        assertThat(verified.body().get("emailVerified")).isEqualTo(true);
    }

    @Test
    void emailAlreadyVerifiedByAnotherAccountIsRefused() {
        verifyEmail(signIn(PHONE), "shop@gmail.com");
        String other = (String) signIn("9000000001").body().get("accessToken");
        // Sending answers like for any email (otherwise anyone could test which emails have accounts)...
        assertThat(post("/auth/email/send-code", Map.of("email", "shop@gmail.com"), other).status()).isEqualTo(202);
        // ...the clash shows only to someone who has the code from that inbox
        Reply r = post("/auth/email/verify",
                Map.of("email", "shop@gmail.com", "code", codeSentTo(LAST_EMAIL, "shop@gmail.com")), other);
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.body().get("code")).isEqualTo("EMAIL_IN_USE");
        // Says what to do: usually one person with two numbers (customer app on one SIM, partner app on the other)
        assertThat((String) r.body().get("message")).contains("Sign in with that number instead, or use another email");
    }

    @Test
    void recoveryMovesTheAccountToANewPhoneAndSignsOutOldSessions() {
        Reply first = signIn(PHONE);
        String oldRefresh = (String) first.body().get("refreshToken");
        String oldAccess = (String) first.body().get("accessToken");
        verifyEmail(first, "shop@gmail.com");
        settle(PHONE);   // F4: an email verified under 24 hours ago doesn't recover
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        Object userId = ((Map<?, ?>) first.body().get("user")).get("id");
        in.apnidukan.support.RecordingPushes.devices(jdbc, java.util.UUID.fromString((String) userId), "rec");

        String newPhone = "9700000002";
        assertThat(post("/auth/recover/start", Map.of("email", "shop@gmail.com", "newPhone", newPhone), null)
                .status()).isEqualTo(202);
        Reply done = post("/auth/recover/complete", Map.of(
                "email", "shop@gmail.com",
                "emailCode", codeSentTo(LAST_EMAIL, "shop@gmail.com"),
                "newPhone", newPhone,
                "phoneCode", codeSentTo(LAST_SMS, newPhone)), null);
        assertThat(done.status()).isEqualTo(200);
        assertThat(((Map<?, ?>) done.body().get("user")).get("phone")).isEqualTo(newPhone);
        // The lost phone trying its old token gets "sign in again" and does not end the new session
        Reply oldTry = post("/auth/refresh", Map.of("refreshToken", oldRefresh), null);
        assertThat(oldTry.status()).isEqualTo(401);
        assertThat(oldTry.body().get("code")).isEqualTo("INVALID_REFRESH_TOKEN");
        // Old sessions end at once; the new one works
        assertThat(get("/auth/me", oldAccess).body().get("code")).isEqualTo("SIGNED_OUT");
        assertThat(get("/auth/me", (String) done.body().get("accessToken")).status()).isEqualTo(200);
        // The real owner is told on the old phone and by email
        assertThat(messageTo(LAST_SMS, PHONE)).contains("account moved to a new number ending 0002");
        long until = System.currentTimeMillis() + 3000;
        while (!LAST_EMAIL.getOrDefault("shop@gmail.com", "").contains("ending 0002")
                && System.currentTimeMillis() < until) {
            Thread.yield();
        }
        assertThat(LAST_EMAIL.get("shop@gmail.com")).contains("ending 0002");
        // The coordinator's decision: in the app too, to the devices from before the move, and in its bell
        assertMovedInTheApp(userId, "rec", "0002");
    }

    /**
     * Nikhil's F1 and F4: this number's sign-ins began, and its verified email (if any) was verified, over 24 hours
     * ago (a number moves, and an email recovers, only then).
     */
    private void settle(String phone) {
        jdbc.update("UPDATE refresh_tokens SET created_at = created_at - interval '25 hours' WHERE user_id = "
                + "(SELECT id FROM users WHERE phone = ?)", phone);
        jdbc.update("UPDATE users SET email_verified_at = email_verified_at - interval '25 hours' WHERE phone = ? "
                + "AND email_verified_at IS NOT NULL", phone);
    }

    /** The account-moved message: pushed to the devices from before the move (now forgotten), and in the bell. */
    private void assertMovedInTheApp(Object userId, String tag, String last4) {
        sendJob.runOnce();   // the send job sends it (a row written with the move, F2)
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-" + tag, "ending " + last4)).as("browser")
                .isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-" + tag, "ACCOUNT_MOVED Your Clozest account "
                + "was moved to a new phone number ending " + last4 + ". If this wasn't you, contact us at once: "
                + "+91 63016 47629.")).as("app").isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?::uuid", Long.class,
                userId.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE user_id = ?::uuid AND type = "
                + "'ACCOUNT_MOVED' AND channel = 'PUSH' AND body LIKE ?", Long.class, userId.toString(),
                "%ending " + last4 + "%")).isEqualTo(1);
    }

    @Test
    void signedInThePhoneMovesToANewNumberTheSameAccountAndOtherDevicesAreSignedOut() {
        Reply here = signIn(PHONE);
        Reply other = signIn(PHONE);   // a second device
        String access = (String) here.body().get("accessToken");
        Object id = ((Map<?, ?>) here.body().get("user")).get("id");
        String newPhone = "9700000003";
        in.apnidukan.support.RecordingPushes.devices(jdbc, java.util.UUID.fromString((String) id), "chg");
        settle(PHONE);   // no verified email: from a sign-in over 24 hours old (F1)
        LAST_SMS.clear();
        Reply sent = post("/auth/me/phone/send-code", Map.of("newPhone", "+91 97000 00003"), access);
        assertThat(sent.status()).as(sent.body().toString()).isEqualTo(200);
        // No verified email: the second code goes to the number the account has now
        assertThat(sent.body().get("secondCodeTo")).isEqualTo("PHONE");
        assertThat(sent.body().get("sentTo")).isEqualTo("ending 2345");
        String newCode = codeSentTo(LAST_SMS, newPhone);
        String ownCode = codeSentTo(LAST_SMS, PHONE);
        Reply wrong = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", "000000", "secondCode", ownCode),
                access);
        assertThat(wrong.body().get("code")).isEqualTo("WRONG_CODE");
        Reply done = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", newCode, "secondCode", ownCode,
                "device", "Phone"), access);
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        Map<?, ?> user = (Map<?, ?>) done.body().get("user");
        assertThat(user.get("phone")).isEqualTo(newPhone);
        assertThat(user.get("id")).isEqualTo(id);   // the same account: bookings, shop and history stay
        // Every earlier session ends, this device's old tokens included (it carries on with the new ones)
        assertThat(get("/auth/me", (String) other.body().get("accessToken")).body().get("code")).isEqualTo("SIGNED_OUT");
        assertThat(get("/auth/me", access).body().get("code")).isEqualTo("SIGNED_OUT");
        assertThat(post("/auth/refresh", Map.of("refreshToken", other.body().get("refreshToken")), null).status())
                .isEqualTo(401);
        assertThat(get("/auth/me", (String) done.body().get("accessToken")).status()).isEqualTo(200);
        // The old number is told; signing in with the new one finds the same account, the old one a new account
        assertThat(messageTo(LAST_SMS, PHONE)).contains("account moved to a new number ending 0003");
        // No verified email (no email notice): told in the app, on the devices from before the move and in the bell
        assertMovedInTheApp(id, "chg", "0003");
        for (String app : java.util.List.of("customer", "partner")) {
            assertThat(String.valueOf(get("/me/notifications?app=" + app, (String) done.body().get("accessToken")).body()))
                    .as(app).contains("ACCOUNT_MOVED");
        }
        assertThat(((Map<?, ?>) signIn(newPhone).body().get("user")).get("id")).isEqualTo(id);
        assertThat(((Map<?, ?>) signIn(PHONE).body().get("user")).get("id")).isNotEqualTo(id);
    }

    @Test
    void aNumberMovesOnlyFromASignInOver24HoursOld() {
        // Nikhil's F1 (option a): a SIM swap gets the number and its code, not a day-old sign-in
        String access = (String) signIn(PHONE).body().get("accessToken");
        LAST_SMS.clear();
        java.time.Instant asked = java.time.Instant.now();
        Reply soon = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000031"), access);
        assertThat(soon.status()).as(String.valueOf(soon.body())).isEqualTo(409);
        assertThat(soon.body().get("code")).isEqualTo("PHONE_CHANGE_TOO_SOON");
        assertThat((String) soon.body().get("message")).matches("For your safety, you can change your number after "
                + "\\d{1,2} [A-Z][a-z]{2} \\d{4}, \\d{1,2}:\\d{2} [AP]M\\.");
        assertThat(soon.retryAfter()).isNotNull();
        java.time.Instant retryAt = java.time.Instant.parse((String) ((Map<?, ?>) soon.body().get("details"))
                .get("retryAt"));
        assertThat(retryAt).isBetween(asked.plus(java.time.Duration.ofHours(24)).minusSeconds(60),
                asked.plus(java.time.Duration.ofHours(24)).plusSeconds(60));
        assertThat(LAST_SMS).isEmpty();   // no code sent to either number
        // Step 2 is refused the same way
        Reply step2 = post("/auth/me/phone", Map.of("newPhone", "9700000031", "phoneCode", "123456", "secondCode",
                "123456"), access);
        assertThat(step2.body().get("code")).isEqualTo("PHONE_CHANGE_TOO_SOON");
        // A day on: allowed
        settle(PHONE);
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "9700000031"), access).status())
                .isEqualTo(200);
    }

    @Test
    void addingAndVerifyingYourOwnEmailDoesntSkipTheDaysWait() {
        // Nikhil's F4, the exact bypass: the SIM swap signs in, adds its own email (the first email needs no phone
        // code), and moves the account minutes later with the second code sent to that email
        Reply swapped = signIn(PHONE);
        String access = (String) swapped.body().get("accessToken");
        // Even with the sign-in itself a day old, the email verified a moment ago holds it back a day
        jdbc.update("UPDATE refresh_tokens SET created_at = created_at - interval '25 hours' WHERE user_id = "
                + "(SELECT id FROM users WHERE phone = ?)", PHONE);
        java.time.Instant verified = java.time.Instant.now();
        verifyEmail(swapped, "newcomer@gmail.com");
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        Reply soon = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000038"), access);
        assertThat(soon.status()).as(String.valueOf(soon.body())).isEqualTo(409);
        assertThat(soon.body().get("code")).isEqualTo("PHONE_CHANGE_TOO_SOON");
        java.time.Instant retryAt = java.time.Instant.parse((String) ((Map<?, ?>) soon.body().get("details"))
                .get("retryAt"));   // the later of the two: the email's
        assertThat(retryAt).isBetween(verified.plus(java.time.Duration.ofHours(24)).minusSeconds(60),
                verified.plus(java.time.Duration.ofHours(24)).plusSeconds(60));
        assertThat(LAST_EMAIL).doesNotContainKey("newcomer@gmail.com");
        assertThat(LAST_SMS).isEmpty();
        // Account recovery through that email: answered as if no account had it (no code to it)
        assertThat(post("/auth/recover/start", Map.of("email", "newcomer@gmail.com", "newPhone", "9700000039"), null)
                .status()).isEqualTo(202);
        assertThat(LAST_EMAIL).doesNotContainKey("newcomer@gmail.com");
        // 24 hours on (the email's): allowed, the second code to the email
        settle(PHONE);
        Reply later = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000038"), access);
        assertThat(later.status()).as(String.valueOf(later.body())).isEqualTo(200);
        assertThat(later.body().get("secondCodeTo")).isEqualTo("EMAIL");
    }

    @Test
    void devicesRegisteredToPushTheOwnersPhoneOffNeverDoAndItGetsTheAccountMovedMessage() {
        // Nikhil's F1, F1b and F1c, his scenario: the number is SIM-swapped on an account with no verified email;
        // the newcomer signs in and registers 22 devices (over hours), the owner's phone sends its registration
        // again meanwhile (its created_at moves), then the newcomer moves the account
        Reply owner = signIn(PHONE);
        String ownerAccess = (String) owner.body().get("accessToken");
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) owner.body().get("user")).get("id"));
        String p256dh = "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q";
        String auth = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
        String ownerBrowser = "https://fcm.googleapis.com/fcm/send/owner-web";
        java.sql.Timestamp longAgo = java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(20)));
        jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) VALUES "
                + "(?, ?, ?, 'p', 'a', 'WEB', ?)", java.util.UUID.randomUUID(), id, ownerBrowser, longAgo);
        jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) VALUES "
                + "(?, ?, 'app-owner', NULL, NULL, 'APP', ?)", java.util.UUID.randomUUID(), id, longAgo);
        Reply swapped = signIn(PHONE);   // the SIM swap: the number's code
        String access = (String) swapped.body().get("accessToken");
        for (int i = 0; i < 22; i++) {
            if (i == 5) {
                // 5 new devices an hour at most: the sixth is refused now
                assertThat(post("/me/push-subscriptions", Map.of("endpoint", "https://fcm.googleapis.com/fcm/send/"
                        + "fake-" + i, "keys", Map.of("p256dh", p256dh, "auth", auth)), access).status()).isEqualTo(429);
            }
            if (i % 5 == 0) {
                redis.delete("rl:push-devices:" + id);   // an hour on
            }
            Reply r = post("/me/push-subscriptions", Map.of("endpoint", "https://fcm.googleapis.com/fcm/send/fake-" + i,
                    "keys", Map.of("p256dh", p256dh, "auth", auth)), access);
            assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(204);
        }
        // F1c: the owner's phone and browser (registered before this sign-in) were never pushed off; the newcomer's
        // own devices pushed each other off (kept 90 days as TRIMMED)
        assertThat(jdbc.queryForList("SELECT endpoint FROM push_subscriptions WHERE user_id = ? AND endpoint NOT LIKE "
                + "'%fake-%'", String.class, id)).containsExactlyInAnyOrder(ownerBrowser, "app-owner");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?", Long.class, id))
                .isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_devices_retired WHERE user_id = ? AND reason = "
                + "'TRIMMED' AND endpoint LIKE '%fake-%'", Long.class, id)).isEqualTo(14);
        // F1b: the owner's browser registers again (as after every sign-in): its first registration is kept
        assertThat(post("/me/push-subscriptions", Map.of("endpoint", ownerBrowser, "keys", Map.of("p256dh", p256dh,
                "auth", auth)), ownerAccess).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT first_registered_at < now() - interval '19 days' FROM push_subscriptions "
                + "WHERE endpoint = ?", Boolean.class, ownerBrowser)).isTrue();
        // A day on (F1 option a), the move: the second code goes to the number, which the newcomer has
        settle(PHONE);
        LAST_SMS.clear();
        String newPhone = "9700000034";
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access).status()).isEqualTo(200);
        Reply done = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone),
                "secondCode", codeSentTo(LAST_SMS, PHONE)), access);
        assertThat(done.status()).as(String.valueOf(done.body())).isEqualTo(200);
        // Every device from before the moving sign-in (the owner's two), and 20 of the 22 registered after it
        assertThat(jdbc.queryForObject("SELECT cardinality(to_devices) FROM notification_jobs WHERE user_id = ? AND "
                + "type = 'ACCOUNT_MOVED'", Integer.class, id)).isEqualTo(22);
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo(ownerBrowser, "ttl=2419200 ")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo(ownerBrowser, "ending 0034")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-owner", "ACCOUNT_MOVED Your Clozest account was "
                + "moved to a new phone number ending 0034.")).isTrue();
    }

    @Test
    void devicesPushedOffAreKept90DaysAndSignedOutOnes30() {
        // Nikhil's F1c: waiting out the keep takes 90 days for a device pushed off the ten
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        String insert = "INSERT INTO push_devices_retired (id, user_id, endpoint, p256dh, auth, kind, created_at, "
                + "retired_at, reason) VALUES (?, ?, ?, NULL, NULL, 'APP', now() - interval '200 days', now() - ?::interval, ?)";
        jdbc.update(insert, java.util.UUID.randomUUID(), id, "app-trim40", "40 days", "TRIMMED");
        jdbc.update(insert, java.util.UUID.randomUUID(), id, "app-out40", "40 days", "SIGNED_OUT");
        jdbc.update(insert, java.util.UUID.randomUUID(), id, "app-trim100", "100 days", "TRIMMED");
        jdbc.update(insert, java.util.UUID.randomUUID(), id, "app-out20", "20 days", "SIGNED_OUT");
        messageCleanup.runOnce();
        assertThat(jdbc.queryForList("SELECT endpoint FROM push_devices_retired WHERE user_id = ?", String.class, id))
                .containsExactlyInAnyOrder("app-trim40", "app-out20");
    }

    @Test
    void deletingTheAccountStraightAfterMovingItDoesntStopTheWarning() {
        // Nikhil's F2b: the newcomer moves the account, then deletes it at once
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        in.apnidukan.support.RecordingPushes.devices(jdbc, id, "f2b");
        settle(PHONE);
        String access = (String) here.body().get("accessToken");
        LAST_SMS.clear();
        String newPhone = "9700000040";
        post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access);
        Reply moved = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone),
                "secondCode", codeSentTo(LAST_SMS, PHONE)), access);
        assertThat(moved.status()).isEqualTo(200);
        String now = (String) moved.body().get("accessToken");
        LAST_SMS.clear();
        assertThat(post("/auth/me/delete-code", Map.of(), now).status()).isEqualTo(202);
        assertThat(post("/auth/me/delete", Map.of("code", codeSentTo(LAST_SMS, newPhone)), now).status())
                .isEqualTo(204);
        // Not cancelled, its text not emptied by the wipe, its devices kept: it still goes out
        accountWipe.runOnce();
        assertThat(jdbc.queryForMap("SELECT status, body FROM notification_jobs WHERE user_id = ? AND type = "
                + "'ACCOUNT_MOVED'", id)).containsEntry("status", "PENDING")
                .hasEntrySatisfying("body", b -> assertThat((String) b).contains("ending 0040"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_devices_retired WHERE user_id = ?", Long.class, id))
                .isEqualTo(2);
        // Siddharth's L4: the waiting message doesn't hold the wipe open: the account's wipe is finished
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_wipes WHERE user_id = ?", Long.class, id))
                .isZero();
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-f2b", "ending 0040")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-f2b", "ending 0040")).isTrue();
        // Once it has gone it is emptied as its outcome is written (L4), and the clean-up forgets the devices
        long until = System.currentTimeMillis() + 5000;
        while (!"SENT".equals(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE user_id = ? AND type = "
                + "'ACCOUNT_MOVED'", String.class, id)) && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
        assertThat(jdbc.queryForMap("SELECT title, body, url FROM notification_jobs WHERE user_id = ? AND type = "
                + "'ACCOUNT_MOVED'", id)).containsEntry("title", "").containsEntry("body", "")
                .containsEntry("url", null);
        messageCleanup.runOnce();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_devices_retired WHERE user_id = ?", Long.class, id))
                .isZero();
    }

    @Test
    void anEmailVerifiedADayAgoLetsAFreshSignInChangeTheNumberAtOnceAReplacedOneWaits() {
        // Nikhil's final round: the second code goes to an inbox verified a day or more ago
        Reply first = signIn(PHONE);
        verifyEmail(first, "shop@gmail.com");
        settle(PHONE);   // the email (and that sign-in) a day old
        Reply fresh = signIn(PHONE);   // a new sign-in, minutes old
        String access = (String) fresh.body().get("accessToken");
        LAST_EMAIL.clear();
        Reply now = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000041"), access);
        assertThat(now.status()).as(String.valueOf(now.body())).isEqualTo(200);
        assertThat(now.body().get("secondCodeTo")).isEqualTo("EMAIL");
        // The email replaced from this fresh sign-in (its phone code first): the new one is minutes old: 24 hours
        LAST_SMS.clear();
        assertThat(post("/auth/email/change-phone-code", Map.of(), access).status()).isEqualTo(202);
        assertThat(post("/auth/email/send-code", Map.of("email", "other@gmail.com", "phoneCode",
                codeSentTo(LAST_SMS, PHONE)), access).status()).isEqualTo(202);
        Reply replaced = post("/auth/email/verify", Map.of("email", "other@gmail.com", "code",
                codeSentTo(LAST_EMAIL, "other@gmail.com")), access);
        assertThat(replaced.status()).as(String.valueOf(replaced.body())).isEqualTo(200);
        Reply waits = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000042"), access);
        assertThat(waits.status()).isEqualTo(409);
        assertThat(waits.body().get("code")).isEqualTo("PHONE_CHANGE_TOO_SOON");
    }

    @Test
    void anEmailAddedOrReplacedIsToldOnTheAccountsOwnDevices() {
        // Nikhil's final round: the same durable message as an account move, to the devices the account has
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        in.apnidukan.support.RecordingPushes.devices(jdbc, id, "email", java.time.Instant.now()
                .minus(java.time.Duration.ofDays(5)));
        verifyEmail(here, "pritam@gmail.com");
        Map<String, Object> row = jdbc.queryForMap("SELECT title, body, status, cardinality(to_devices) AS n FROM "
                + "notification_jobs WHERE user_id = ? AND type = 'EMAIL_ADDED'", id);
        assertThat(row).containsEntry("title", "Email added to your account").containsEntry("body",
                "pr•••@gmail.com was added to your Clozest account. If this wasn't you, contact us at once: "
                        + "+91 63016 47629.").containsEntry("status", "PENDING").containsEntry("n", 2);
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-email", "ttl=2419200 ")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-email", "pr•••@gmail.com was added")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-email", "EMAIL_ADDED pr•••@gmail.com was "
                + "added to your Clozest account.")).isTrue();
        // Replaced: told again, with the new address
        LAST_SMS.clear();
        String access = (String) here.body().get("accessToken");
        post("/auth/email/change-phone-code", Map.of(), access);
        post("/auth/email/send-code", Map.of("email", "x@gmail.com", "phoneCode", codeSentTo(LAST_SMS, PHONE)),
                access);
        assertThat(post("/auth/email/verify", Map.of("email", "x@gmail.com", "code", codeSentTo(LAST_EMAIL,
                "x@gmail.com")), access).status()).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT body FROM notification_jobs WHERE user_id = ? AND type = 'EMAIL_ADDED' "
                + "ORDER BY created_at", String.class, id)).hasSize(2).last().asString()
                .startsWith("x•••@g•••.com was added");   // a short address: its domain masked too
    }

    @Test
    void theOwnersNewPhoneStaysOnWhenTenDevicesFromBeforeTheSignInFillTheTen() {
        // Nikhil's N1: the device registering is never the one pushed off
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        for (int i = 0; i < 5; i++) {
            in.apnidukan.support.RecordingPushes.devices(jdbc, id, "held" + i, java.time.Instant.now()
                    .minus(java.time.Duration.ofDays(10 + i)));
        }
        Reply again = signIn(PHONE);   // the owner's new phone
        String access = (String) again.body().get("accessToken");
        String p256dh = "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q";
        String auth = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
        String phone1 = "https://fcm.googleapis.com/fcm/send/new-phone-1";
        assertThat(post("/me/push-subscriptions", Map.of("endpoint", phone1, "keys", Map.of("p256dh", p256dh, "auth",
                auth)), access).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?", Long.class, id))
                .isEqualTo(11);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE endpoint = ?", Long.class, phone1))
                .isOne();
        // Another new one from this sign-in: the earlier new one goes (the ten from before stay), still eleven
        String phone2 = "https://fcm.googleapis.com/fcm/send/new-phone-2";
        assertThat(post("/me/push-subscriptions", Map.of("endpoint", phone2, "keys", Map.of("p256dh", p256dh, "auth",
                auth)), access).status()).isEqualTo(204);
        assertThat(jdbc.queryForList("SELECT endpoint FROM push_subscriptions WHERE user_id = ? AND endpoint LIKE "
                + "'https:%'", String.class, id)).containsExactly(phone2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?", Long.class, id))
                .isEqualTo(11);
        assertThat(jdbc.queryForObject("SELECT reason FROM push_devices_retired WHERE endpoint = ?", String.class,
                phone1)).isEqualTo("TRIMMED");
    }

    @Test
    void theAccountMovedMessageGoesToTheFirst50DevicesFromBeforeTheSignInTheOwnersFirst() {
        // L3: a list from before the sign-in is capped too; the owner's long-held phone sorts first
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        in.apnidukan.support.RecordingPushes.devices(jdbc, id, "oldest", java.time.Instant.now()
                .minus(java.time.Duration.ofDays(100)));
        for (int i = 0; i < 31; i++) {
            in.apnidukan.support.RecordingPushes.devices(jdbc, id, "old" + i, java.time.Instant.now()
                    .minus(java.time.Duration.ofDays(30)).plusSeconds(i));
        }
        settle(PHONE);
        String access = (String) here.body().get("accessToken");
        LAST_SMS.clear();
        String newPhone = "9700000043";
        post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access);
        assertThat(post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone),
                "secondCode", codeSentTo(LAST_SMS, PHONE)), access).status()).isEqualTo(200);
        // 64 devices from before the sign-in: the first 50 by first registration (the owner's two first), and the
        // 10 registered most recently (last Lows): 60
        assertThat(jdbc.queryForObject("SELECT cardinality(to_devices) FROM notification_jobs WHERE user_id = ? AND "
                + "type = 'ACCOUNT_MOVED'", Integer.class, id)).isEqualTo(60);
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-oldest", "ending 0043")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-oldest", "ending 0043")).isTrue();
    }

    @Test
    void aDeletedAccountsDevicesAreForgottenOnceNoWaitingMessageNeedsThem() {
        // Siddharth's L2 (DPDP)
        java.util.UUID gone = java.util.UUID.randomUUID();
        java.util.UUID waiting = java.util.UUID.randomUUID();
        in.apnidukan.support.TestData.user(jdbc, gone, "9700000044");
        in.apnidukan.support.TestData.user(jdbc, waiting, "9700000045");
        in.apnidukan.support.RecordingPushes.devices(jdbc, gone, "gone");
        in.apnidukan.support.RecordingPushes.devices(jdbc, waiting, "waiting");
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL WHERE id IN (?, ?)", gone, waiting);
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, attempts, "
                + "next_try_at, created_at, to_devices) SELECT ?, ?, 'PUSH', 'ACCOUNT_MOVED', 't', 'b', now(), 'PENDING', "
                + "0, now() + interval '1 hour', now(), array_agg(id) FROM push_subscriptions WHERE user_id = ?",
                java.util.UUID.randomUUID(), waiting, waiting);
        messageCleanup.runOnce();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?", Long.class, gone))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?", Long.class,
                waiting)).isEqualTo(2);
    }

    @Test
    void atMost15LiveDevicesTheOneRegisteringStaysAndOrdinaryMessagesGoToTheNewestTen() {
        // Siddharth's and Nikhil's last Lows
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        for (int i = 0; i < 15; i++) {   // held from earlier sign-ins (F1c, N1 let them add up)
            jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) VALUES "
                    + "(?, ?, ?, 'p', 'a', 'WEB', now() - ?::interval)", java.util.UUID.randomUUID(), id, "web-cap" + i,
                    (30 - i) + " days");
        }
        Reply again = signIn(PHONE);
        String access = (String) again.body().get("accessToken");
        String p256dh = "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q";
        String auth = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
        String phone = "https://fcm.googleapis.com/fcm/send/in-use";
        assertThat(post("/me/push-subscriptions", Map.of("endpoint", phone, "keys", Map.of("p256dh", p256dh, "auth",
                auth)), access).status()).isEqualTo(204);
        // 16 would be live: the held one registered longest ago goes, never the one registering
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id = ?", Long.class, id))
                .isEqualTo(15);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE endpoint = ?", Long.class, phone))
                .isOne();
        assertThat(jdbc.queryForObject("SELECT reason FROM push_devices_retired WHERE endpoint = 'web-cap0'",
                String.class)).isEqualTo("TRIMMED");
        // An ordinary message goes to the ten registered most recently: the phone in use among them
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, attempts, "
                + "next_try_at, created_at) VALUES (?, ?, 'PUSH', 'SHOP_NEWS', 'News', 'ordinary-news', now(), "
                + "'PENDING', 0, now(), now())", java.util.UUID.randomUUID(), id);
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo(phone, "ordinary-news")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-cap14", "ordinary-news")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.PUSHED).noneMatch(p -> p.startsWith("web-cap5|")
                && p.contains("ordinary-news"));
    }

    @Test
    void aPhoneRegisteredLateStillGetsTheAccountMovedMessageAmongTheTenMostRecent() {
        // Siddharth's last Lows: past the first 50 by first registration, the 10 registered most recently count too
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        for (int i = 0; i < 59; i++) {
            jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) VALUES "
                    + "(?, ?, ?, 'p', 'a', 'WEB', now() - ?::interval)", java.util.UUID.randomUUID(), id, "web-late" + i,
                    (90 - i) + " days");
        }
        jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) VALUES "
                + "(?, ?, 'web-late-phone', 'p', 'a', 'WEB', now() - interval '26 hours')", java.util.UUID.randomUUID(),
                id);
        settle(PHONE);
        String access = (String) here.body().get("accessToken");
        LAST_SMS.clear();
        String newPhone = "9700000046";
        post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access);
        assertThat(post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone),
                "secondCode", codeSentTo(LAST_SMS, PHONE)), access).status()).isEqualTo(200);
        // 60 from before the sign-in: the first 50 by first registration, and the 10 most recent (the late phone)
        assertThat(jdbc.queryForObject("SELECT cardinality(to_devices) FROM notification_jobs WHERE user_id = ? AND "
                + "type = 'ACCOUNT_MOVED'", Integer.class, id)).isEqualTo(60);
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-late-phone", "ending 0046")).isTrue();
    }

    @Test
    void verifyingTheSameEmailAgainKeepsWhenItWasVerified() {
        // Nikhil's last Lows: re-verifying never makes a day-old email look new (nor tells "email added" again)
        Reply here = signIn(PHONE);
        verifyEmail(here, "shop@gmail.com");
        jdbc.update("UPDATE users SET email_verified_at = now() - interval '30 hours' WHERE phone = ?", PHONE);
        java.sql.Timestamp before = jdbc.queryForObject("SELECT email_verified_at FROM users WHERE phone = ?",
                java.sql.Timestamp.class, PHONE);
        verifyEmail(here, "shop@gmail.com");
        assertThat(jdbc.queryForObject("SELECT email_verified_at FROM users WHERE phone = ?", java.sql.Timestamp.class,
                PHONE)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE type = 'EMAIL_ADDED' AND user_id = "
                + "(SELECT id FROM users WHERE phone = ?)", Long.class, PHONE)).isOne();
    }

    @Test
    void aCancelledMessageForExactlySomeDevicesOfADeletedAccountIsEmptied() {
        // Siddharth's M2: the cancels blank it as record and giveUp do
        java.util.UUID gone = java.util.UUID.randomUUID();
        in.apnidukan.support.TestData.user(jdbc, gone, "9700000047");
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL WHERE id = ?", gone);
        java.util.UUID ref = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, ref_id, title, body, url, send_at, "
                + "status, attempts, next_try_at, created_at, to_devices) VALUES (?, ?, 'PUSH', 'ACCOUNT_MOVED', ?, 't', "
                + "'b', '/x', now(), 'PENDING', 0, now(), now(), ARRAY[gen_random_uuid()])", java.util.UUID.randomUUID(),
                gone, ref);
        assertThat(notificationStore.cancelPending(ref, java.time.Instant.now())).isOne();
        assertThat(jdbc.queryForMap("SELECT status, title, body, url FROM notification_jobs WHERE ref_id = ?", ref))
                .containsEntry("status", "CANCELLED").containsEntry("title", "").containsEntry("body", "")
                .containsEntry("url", null);
    }

    @Test
    void aWaitingAccountMovedPushNeverGoesToADeviceSomeoneElseHoldsNow() {
        // Siddharth's K2: the message goes only to devices still its person's
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        in.apnidukan.support.RecordingPushes.devices(jdbc, id, "k2");
        settle(PHONE);
        String access = (String) here.body().get("accessToken");
        LAST_SMS.clear();
        String newPhone = "9700000036";
        post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access);
        assertThat(post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone),
                "secondCode", codeSentTo(LAST_SMS, PHONE)), access).status()).isEqualTo(200);
        // Before the send: the browser's row (the same id) is another person's now
        java.util.UUID someoneElse = java.util.UUID.randomUUID();
        in.apnidukan.support.TestData.user(jdbc, someoneElse, "9700000037");
        java.util.UUID browser = jdbc.queryForObject("SELECT id FROM push_devices_retired WHERE endpoint = 'web-k2'",
                java.util.UUID.class);
        jdbc.update("DELETE FROM push_devices_retired WHERE id = ?", browser);
        jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, kind, created_at) VALUES "
                + "(?, ?, 'web-k2', 'p', 'a', 'WEB', now())", browser, someoneElse);
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-k2", "ending 0036")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.PUSHED).noneMatch(p -> p.startsWith("web-k2|"));
    }

    @Test
    void theAccountMovedMessageIsARowWrittenWithTheMoveSoARestartOrAFailedTryStillSendsIt() {
        // Nikhil's F2: nothing is held in memory between the commit and the send
        Reply here = signIn(PHONE);
        java.util.UUID id = java.util.UUID.fromString((String) ((Map<?, ?>) here.body().get("user")).get("id"));
        in.apnidukan.support.RecordingPushes.devices(jdbc, id, "restart");
        settle(PHONE);
        String access = (String) here.body().get("accessToken");
        LAST_SMS.clear();
        String newPhone = "9700000035";
        post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access);
        assertThat(post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone),
                "secondCode", codeSentTo(LAST_SMS, PHONE)), access).status()).isEqualTo(200);
        // Committed with the move: one waiting row for exactly the two devices from before it (now retired)
        Map<String, Object> row = jdbc.queryForMap("SELECT status, cardinality(to_devices) AS n FROM notification_jobs "
                + "WHERE user_id = ? AND type = 'ACCOUNT_MOVED'", id);
        assertThat(row).containsEntry("status", "PENDING").containsEntry("n", 2);
        assertThat(in.apnidukan.support.RecordingPushes.PUSHED).noneMatch(p -> p.contains("-restart|"));
        // The push services fail the first try (or the server stops): tried again by the send job, from the row
        in.apnidukan.support.RecordingPushes.failing = true;
        try {
            sendJob.runOnce();
        } finally {
            in.apnidukan.support.RecordingPushes.failing = false;
        }
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE user_id = ? AND type = "
                + "'ACCOUNT_MOVED'", String.class, id)).isEqualTo("PENDING");
        jdbc.update("UPDATE notification_jobs SET next_try_at = now() WHERE user_id = ? AND type = 'ACCOUNT_MOVED'",
                id);   // its retry is due (a new server's send job, after a restart, reads the same row)
        sendJob.runOnce();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("web-restart", "ending 0035")).isTrue();
        assertThat(in.apnidukan.support.RecordingPushes.pushedTo("app-restart", "ending 0035")).isTrue();
        long until = System.currentTimeMillis() + 5000;   // its outcome is written just after
        String status;
        do {
            status = jdbc.queryForObject("SELECT status FROM notification_jobs WHERE user_id = ? AND type = "
                    + "'ACCOUNT_MOVED'", String.class, id);
        } while (!"SENT".equals(status) && System.currentTimeMillis() < until);
        assertThat(status).isEqualTo("SENT");
    }

    @Test
    void withAVerifiedEmailTheSecondCodeGoesThereAndBothCodesAreBoundToTheNewNumber() {
        Reply here = signIn(PHONE);
        verifyEmail(here, "shop@gmail.com");
        settle(PHONE);   // F1 and F4: the sign-in and the email over 24 hours old
        String access = (String) here.body().get("accessToken");
        LAST_EMAIL.clear();
        LAST_SMS.clear();
        // Codes asked for number A, then for B: A's email code doesn't move the account to B
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "9700000014"), access).status()).isEqualTo(200);
        String emailForA = codeSentTo(LAST_EMAIL, "shop@gmail.com");
        LAST_EMAIL.clear();
        String newPhone = "9700000004";
        Reply sent = post("/auth/me/phone/send-code", Map.of("newPhone", newPhone), access);
        assertThat(sent.body().get("secondCodeTo")).isEqualTo("EMAIL");
        assertThat(sent.body().get("sentTo")).isEqualTo("s***@gmail.com");
        String phoneCode = codeSentTo(LAST_SMS, newPhone);
        String emailCode = codeSentTo(LAST_EMAIL, "shop@gmail.com");
        assertThat(LAST_SMS).doesNotContainKey(PHONE);   // the email is the second code, not the own phone
        Reply missing = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", phoneCode), access);
        assertThat(missing.status()).isEqualTo(400);
        if (!emailForA.equals(emailCode)) {
            Reply crossed = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", phoneCode, "secondCode",
                    emailForA), access);
            assertThat(crossed.body().get("code")).isEqualTo("WRONG_CODE");
        }
        Reply done = post("/auth/me/phone", Map.of("newPhone", newPhone, "phoneCode", phoneCode, "secondCode",
                emailCode), access);
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        long until = System.currentTimeMillis() + 3000;
        while (!LAST_EMAIL.getOrDefault("shop@gmail.com", "").contains("now uses the phone number ending 0004")
                && System.currentTimeMillis() < until) {
            Thread.yield();
        }
        assertThat(LAST_EMAIL.get("shop@gmail.com")).contains("ending 0004");
    }

    @Test
    void aTakenSameOrInvalidNumberIsRefusedAndARefusalKeepsTheCodes() {
        String access = (String) signIn(PHONE).body().get("accessToken");
        settle(PHONE);
        String taken = "9700000005";
        signIn(taken);
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", PHONE), access).body().get("code"))
                .isEqualTo("SAME_PHONE");
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "12345"), access).body().get("code"))
                .isEqualTo("INVALID_PHONE");
        Reply inUse = post("/auth/me/phone/send-code", Map.of("newPhone", taken), access);
        assertThat(inUse.status()).isEqualTo(409);
        assertThat(inUse.body().get("code")).isEqualTo("PHONE_IN_USE");

        // Free when the codes were sent, taken before they were entered: refused, the account stays, the codes stay
        String later = "9700000006";
        LAST_SMS.clear();
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", later), access).status()).isEqualTo(200);
        String code = codeSentTo(LAST_SMS, later);
        String own = codeSentTo(LAST_SMS, PHONE);
        java.util.UUID squatter = java.util.UUID.randomUUID();
        in.apnidukan.support.TestData.user(jdbc, squatter, later);
        Reply raced = post("/auth/me/phone", Map.of("newPhone", later, "phoneCode", code, "secondCode", own), access);
        assertThat(raced.status()).isEqualTo(409);
        assertThat(raced.body().get("code")).isEqualTo("PHONE_IN_USE");
        assertThat(get("/auth/me", access).body().get("phone")).isEqualTo(PHONE);
        // The number is freed (that account deleted): the same codes still work
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL WHERE id = ?", squatter);
        assertThat(post("/auth/me/phone", Map.of("newPhone", later, "phoneCode", code, "secondCode", own), access)
                .status()).isEqualTo(200);
    }

    @Test
    void anotherAccountsCodeDoesntWorkAndAdminsTestAccountsAndTestNumbersAreRefused() {
        String access = (String) signIn(PHONE).body().get("accessToken");
        String mine = "9700000007";
        String otherAccess = (String) signIn("9700000008").body().get("accessToken");
        settle(PHONE);
        settle("9700000008");
        LAST_SMS.clear();
        post("/auth/me/phone/send-code", Map.of("newPhone", mine), otherAccess);
        Reply stolen = post("/auth/me/phone", Map.of("newPhone", mine, "phoneCode", codeSentTo(LAST_SMS, mine),
                "secondCode", codeSentTo(LAST_SMS, "9700000008")), access);
        assertThat(stolen.status()).isEqualTo(400);
        assertThat(get("/auth/me", access).body().get("phone")).isEqualTo(PHONE);

        jdbc.update("INSERT INTO test_phones (phone, label, added_by, added_at) SELECT '9700000009', 'tester', id, now() "
                + "FROM users WHERE phone = ?", PHONE);
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "9700000009"), access).body().get("code"))
                .isEqualTo("TEST_PHONE");
        jdbc.update("UPDATE users SET test_account = true WHERE phone = ?", PHONE);
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "9700000010"), access).body().get("code"))
                .isEqualTo("TEST_ACCOUNT");
        jdbc.update("UPDATE users SET test_account = false, admin_role = 'ADMIN', admin = true, admin_designation = 'FIELD_AGENT' WHERE phone = ?", PHONE);
        Reply admin = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000010"), access);
        assertThat(admin.status()).isEqualTo(403);
        assertThat(admin.body().get("code")).isEqualTo("ADMIN_PHONE");
    }

    @Test
    void fivePhoneChangeTriesADayAtMostTakenNumbersIncluded() {
        String access = (String) signIn(PHONE).body().get("accessToken");
        settle(PHONE);
        signIn("9700000019");
        for (int i = 0; i < 4; i++) {
            assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "970000001" + i), access).status())
                    .isEqualTo(200);
        }
        // A number with an account counts too: nobody can ask about numbers freely
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "9700000019"), access).body().get("code"))
                .isEqualTo("PHONE_IN_USE");
        Reply sixth = post("/auth/me/phone/send-code", Map.of("newPhone", "9700000018"), access);
        assertThat(sixth.status()).isEqualTo(429);
        assertThat(sixth.body().get("code")).isEqualTo("TOO_MANY_CODES");
        assertThat(sixth.body().get("message").toString()).contains("5 times today");
        assertThat(post("/auth/me/phone/send-code", Map.of("newPhone", "9700000017"), null).status()).isEqualTo(401);
    }

    @Test
    void invitationsAndHandOversWaitingForTheOldNumberAreCancelled() {
        Reply ravi = signIn("9700000020");
        String raviAccess = (String) ravi.body().get("accessToken");
        settle("9700000020");
        java.util.UUID owner = java.util.UUID.randomUUID();
        java.util.UUID shop = java.util.UUID.randomUUID();
        in.apnidukan.support.TestData.user(jdbc, owner, "9700000021");
        in.apnidukan.support.TestData.shop(jdbc, shop, owner);
        jdbc.update("INSERT INTO shop_handovers (id, shop_id, from_user, to_phone, status, created_at, expires_at) "
                + "VALUES (?, ?, ?, '9700000020', 'PENDING', now(), now() + interval '7 days')",
                java.util.UUID.randomUUID(), shop, owner);
        jdbc.update("INSERT INTO shop_invites (id, shop_id, role, to_phone, invited_by, status, created_at, expires_at) "
                + "VALUES (?, ?, 'HELPER', '9700000020', ?, 'PENDING', now(), now() + interval '7 days')",
                java.util.UUID.randomUUID(), shop, owner);
        LAST_SMS.clear();
        post("/auth/me/phone/send-code", Map.of("newPhone", "9700000022"), raviAccess);
        Reply done = post("/auth/me/phone", Map.of("newPhone", "9700000022", "phoneCode",
                codeSentTo(LAST_SMS, "9700000022"), "secondCode", codeSentTo(LAST_SMS, "9700000020")), raviAccess);
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        // Cancelled: the shop doesn't learn the new number, and can ask again
        assertThat(jdbc.queryForObject("SELECT status FROM shop_handovers", String.class)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM shop_invites", String.class)).isEqualTo("CANCELLED");
        // Whoever gets the old number next finds nothing waiting for it
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shop_handovers WHERE to_phone = '9700000020' "
                + "AND status = 'PENDING'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shop_invites WHERE to_phone = '9700000020' "
                + "AND status = 'PENDING'", Integer.class)).isZero();
    }

    @Test
    void recoveryDoesNotRevealWhetherAnEmailHasAnAccount() {
        verifyEmail(signIn(PHONE), "shop@gmail.com");
        settle(PHONE);
        LAST_SMS.clear();
        LAST_EMAIL.clear();

        // Someone tries a real email and a made-up one, using their own phone each time
        Reply real = post("/auth/recover/start", Map.of("email", "shop@gmail.com", "newPhone", "9700000003"), null);
        Reply fake = post("/auth/recover/start", Map.of("email", "nobody@gmail.com", "newPhone", "9700000004"), null);
        assertThat(real.status()).isEqualTo(202);
        assertThat(fake.status()).isEqualTo(202);
        // Both phones get an SMS, so the SMS doesn't give it away; only the real owner's inbox gets a code
        assertThat(LAST_SMS).containsKeys("9700000003", "9700000004");
        messageTo(LAST_EMAIL, "shop@gmail.com"); // sent in the background, so both replies take the same time
        assertThat(LAST_EMAIL).containsOnlyKeys("shop@gmail.com");

        // Guessing the email code gives the same answer for both
        Reply realGuess = post("/auth/recover/complete", Map.of("email", "shop@gmail.com", "emailCode", "123456",
                "newPhone", "9700000003", "phoneCode", codeSentTo(LAST_SMS, "9700000003")), null);
        Reply fakeGuess = post("/auth/recover/complete", Map.of("email", "nobody@gmail.com", "emailCode", "123456",
                "newPhone", "9700000004", "phoneCode", codeSentTo(LAST_SMS, "9700000004")), null);
        assertThat(realGuess.status()).isEqualTo(fakeGuess.status()).isEqualTo(400);
        assertThat(realGuess.body().get("code")).isEqualTo(fakeGuess.body().get("code")).isEqualTo("WRONG_CODE");

        // And the same limits apply to both
        for (int i = 0; i < 2; i++) {
            post("/auth/recover/start", Map.of("email", "shop@gmail.com", "newPhone", "9700000003"), null);
            post("/auth/recover/start", Map.of("email", "nobody@gmail.com", "newPhone", "9700000004"), null);
        }
        assertThat(post("/auth/recover/start", Map.of("email", "shop@gmail.com", "newPhone", "9700000005"), null)
                .body().get("code")).isEqualTo("TOO_MANY_CODES");
        assertThat(post("/auth/recover/start", Map.of("email", "nobody@gmail.com", "newPhone", "9700000006"), null)
                .body().get("code")).isEqualTo("TOO_MANY_CODES");
    }

    @Test
    void guessesSentAllAtOnceCannotSlipPastTheFiveTryLimit() throws Exception {
        post("/auth/otp/send", Map.of("phone", PHONE), null);
        String real = codeSentTo(LAST_SMS, PHONE);
        String wrong = real.equals("000000") ? "111111" : "000000";

        ExecutorService pool = Executors.newFixedThreadPool(25);
        try {
            List<Future<Reply>> replies = new java.util.ArrayList<>();
            for (int i = 0; i < 25; i++) {
                replies.add(pool.submit(() -> post("/auth/otp/verify", Map.of("phone", PHONE, "code", wrong), null)));
            }
            int wrongCodeAnswers = 0;
            for (Future<Reply> f : replies) {
                Reply r = f.get();
                assertThat(r.status()).as(r.body().toString()).isIn(400, 429);
                if ("WRONG_CODE".equals(r.body().get("code"))) {
                    wrongCodeAnswers++;
                }
            }
            // Only the first 5 attempts were ever compared: 4 "wrong", then the code was destroyed
            assertThat(wrongCodeAnswers).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
        assertThat(post("/auth/otp/verify", Map.of("phone", PHONE, "code", real), null).body().get("code"))
                .isEqualTo("CODE_EXPIRED");
    }

    @Test
    void tenWrongCodesInADayLockThePhoneUntilTomorrow() {
        String wrong;
        for (int round = 1; round <= 2; round++) {
            post("/auth/otp/send", Map.of("phone", PHONE), null);
            String real = codeSentTo(LAST_SMS, PHONE);
            wrong = real.equals("000000") ? "111111" : "000000";
            for (int i = 1; i <= 5; i++) {
                post("/auth/otp/verify", Map.of("phone", PHONE, "code", wrong), null);
            }
        }
        Reply send = post("/auth/otp/send", Map.of("phone", PHONE), null);
        assertThat(send.status()).isEqualTo(429);
        assertThat(send.body().get("code")).isEqualTo("LOCKED_FOR_TODAY");
    }

    @Test
    void aStrangerGuessingFromTheirNetworkCannotLockTheOwnerOut() {
        String stranger = "203.0.113.50";
        for (int round = 1; round <= 2; round++) {
            postFrom(stranger, "/auth/otp/send", Map.of("phone", PHONE));
            String real = codeSentTo(LAST_SMS, PHONE);
            String wrong = real.equals("000000") ? "111111" : "000000";
            for (int i = 1; i <= 5; i++) {
                postFrom(stranger, "/auth/otp/verify", Map.of("phone", PHONE, "code", wrong));
            }
        }
        assertThat(postFrom(stranger, "/auth/otp/send", Map.of("phone", PHONE)).body().get("code"))
                .isEqualTo("LOCKED_FOR_TODAY");
        // The owner, on their own network, still signs in normally
        assertThat(signIn(PHONE).status()).isEqualTo(200);
    }

    @Test
    void pastTheDaysWrongCodesStrangersNetworksWaitInsteadOfLockingTheNumberAndTheOwnersNetworkNeverWaits() {
        assertThat(signIn(PHONE).status()).isEqualTo(200);   // a right code from this network: it is known now
        // 50 wrong codes from other networks today (more than one network can lock)
        redis.opsForValue().set("rl:otp-fail-all:LOGIN:" + PHONE, "50", java.time.Duration.ofHours(20));
        String stranger = "203.0.113.60";
        assertThat(postFrom(stranger, "/auth/otp/send", Map.of("phone", PHONE)).status()).isEqualTo(202);
        String wrong = codeSentTo(LAST_SMS, PHONE).equals("000000") ? "111111" : "000000";
        // The 51st is still compared, and starts a 1-minute wait for networks that never gave a right code
        assertThat(postFrom(stranger, "/auth/otp/verify", Map.of("phone", PHONE, "code", wrong)).body().get("code"))
                .isEqualTo("WRONG_CODE");
        Reply waits = postFrom("203.0.113.61", "/auth/otp/verify", Map.of("phone", PHONE, "code", wrong));
        assertThat(waits.status()).isEqualTo(429);
        assertThat(waits.body().get("code")).isEqualTo("TRY_LATER");
        assertThat(Integer.parseInt(waits.retryAfter())).isBetween(1, 60);
        assertThat(redis.getExpire("otp-wait:fail:LOGIN:" + PHONE)).isBetween(1L, 120L);   // restarted: 2 minutes
        // No lock for the day: the owner, on their own network, signs in at once
        assertThat(signIn(PHONE).status()).isEqualTo(200);
        // And someone on a network never seen before (a new phone on mobile data), during the wait: a fresh network
        // still gets a code, and the right code works at once; only wrong tries wait
        String fresh = "203.0.113.80";
        assertThat(postFrom(fresh, "/auth/otp/send", Map.of("phone", PHONE)).status()).isEqualTo(202);
        assertThat(redis.getExpire("otp-wait:fail:LOGIN:" + PHONE)).isPositive();
        assertThat(postFrom(fresh, "/auth/otp/verify", Map.of("phone", PHONE, "code", codeSentTo(LAST_SMS, PHONE)))
                .status()).isEqualTo(200);
        for (String key : redis.keys("otp-*")) {
            assertThat(redis.getExpire(key)).as(key).isPositive();   // every one with a timer
        }
    }

    @Test
    void pastTheDaysCodesStrangersNetworksWaitBetweenSendsAndTheOwnersNetworkStillGetsOne() {
        assertThat(signIn(PHONE).status()).isEqualTo(200);
        redis.opsForValue().set("rl:otp-send-all:LOGIN:" + PHONE, "20", java.time.Duration.ofHours(20));
        assertThat(postFrom("203.0.113.70", "/auth/otp/send", Map.of("phone", PHONE)).status()).isEqualTo(202);
        // A network that already gave a wrong code waits; a fresh one still gets its first codes
        redis.opsForValue().set("rl:otp-fail:LOGIN:" + PHONE + ":203.0.113.71", "1", java.time.Duration.ofHours(20));
        Reply waits = postFrom("203.0.113.71", "/auth/otp/send", Map.of("phone", PHONE));
        assertThat(waits.status()).isEqualTo(429);
        assertThat(waits.body().get("code")).isEqualTo("TRY_LATER");
        assertThat(postFrom("203.0.113.72", "/auth/otp/send", Map.of("phone", PHONE)).status()).isEqualTo(202);
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).status()).isEqualTo(202);
    }

    @Test
    void oneNetworkCannotSprayCodesToManyNumbers() {
        for (int i = 0; i < 10; i++) {
            assertThat(post("/auth/otp/send", Map.of("phone", "90000000" + String.format("%02d", i)), null).status())
                    .isEqualTo(202);
        }
        Reply eleventh = post("/auth/otp/send", Map.of("phone", "9000000099"), null);
        assertThat(eleventh.status()).isEqualTo(429);
        assertThat(eleventh.body().get("code")).isEqualTo("TOO_MANY_REQUESTS");

        // Another caller (IP passed on by the proxy) is not affected
        Reply other = postFrom("203.0.113.9", "/auth/otp/send", Map.of("phone", "9000000099"));
        assertThat(other.status()).isEqualTo(202);
    }

    @Test
    void madeUpForwardedForEntriesDontDodgeTheNetworkLimit() {
        // The caller writes anything on the left; the proxy's own entry (the last one) is what counts
        for (int i = 0; i < 10; i++) {
            assertThat(postFrom("10.0.0." + i + ", 198.51.100.7", "/auth/otp/send",
                    Map.of("phone", "90000001" + String.format("%02d", i))).status()).isEqualTo(202);
        }
        Reply eleventh = postFrom("10.9.9.9, 198.51.100.7", "/auth/otp/send", Map.of("phone", "9000000199"));
        assertThat(eleventh.status()).isEqualTo(429);
    }

    @Test
    void ipv6CallersAreCountedPerSlash64WithTheirOwnLimit() {
        for (int i = 0; i < 3; i++) {
            assertThat(postFrom("2001:db8:1:2::" + (i + 1), "/auth/otp/send",
                    Map.of("phone", "90000002" + String.format("%02d", i))).status()).isEqualTo(202);
        }
        // Another address in the same /64 (one phone or home picking a new address): the same counter
        Reply fourth = postFrom("2001:db8:1:2::99", "/auth/otp/send", Map.of("phone", "9000000299"));
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(fourth.body().get("code")).isEqualTo("TOO_MANY_REQUESTS");
        // Another /64 and IPv4 callers have their own
        assertThat(postFrom("2001:db8:1:3::1", "/auth/otp/send", Map.of("phone", "9000000298")).status())
                .isEqualTo(202);
        assertThat(postFrom("203.0.113.9", "/auth/otp/send", Map.of("phone", "9000000297")).status())
                .isEqualTo(202);
    }

    @Test
    void anEmailCodeThatCantBeSentTellsTheAppToTryAgainAndASentOneAnswers202() {
        String access = (String) signIn(PHONE).body().get("accessToken");
        CapturingSenders.emailDown = true;   // Resend (or Gmail) refuses or doesn't answer in time
        Reply refused = post("/auth/email/send-code", Map.of("email", "shop@gmail.com"), access);
        assertThat(refused.status()).isEqualTo(503);
        assertThat(refused.body().get("code")).isEqualTo("EMAIL_FAILED");
        assertThat(LAST_EMAIL).isEmpty();

        CapturingSenders.emailDown = false;
        assertThat(post("/auth/email/send-code", Map.of("email", "shop@gmail.com"), access).status()).isEqualTo(202);
        // Sent before the 202: it is there already, no waiting
        assertThat(LAST_EMAIL.get("shop@gmail.com")).containsPattern("\\d{6}");
    }

    @Test
    void sessionNumbersInRedisExpireAfterTheRefreshLifetime() {
        Reply phone = signIn(PHONE);
        String userId = (String) ((Map<?, ?>) phone.body().get("user")).get("id");
        assertThat(post("/auth/logout-all", Map.of(), (String) phone.body().get("accessToken")).status())
                .isEqualTo(204);
        assertThat(Long.parseLong(redis.opsForValue().get("session-gen:" + userId)))
                .isGreaterThan(System.currentTimeMillis() - 60_000);   // Redis's clock, in milliseconds
        assertThat(redis.getExpire("session-gen:" + userId))
                .isBetween(java.time.Duration.ofDays(30).toSeconds(), java.time.Duration.ofDays(31).toSeconds());
    }

    @Test
    void aSessionNumberThatExpiredNeverLetsAnOlderTokenSurviveTheNextSignOutEverywhere() {
        Reply first = signIn(PHONE);
        String userId = (String) ((Map<?, ?>) first.body().get("user")).get("id");
        redis.opsForValue().set("session-gen:" + userId, "5");
        String issuedAt5 = (String) signIn(PHONE).body().get("accessToken");
        redis.delete("session-gen:" + userId);   // the key expired (31 days without a change)
        revocations.forgetRemembered();          // ...so long ago that no copy of the backend still remembers it

        // A sign-out everywhere afterwards must still end the token issued at 5 (a counter restarting at 0
        // would only reach 1)
        assertThat(post("/auth/logout-all", Map.of(), (String) first.body().get("accessToken")).status())
                .isEqualTo(204);
        Reply me = get("/auth/me", issuedAt5);
        assertThat(me.status()).isEqualTo(401);
        assertThat(me.body().get("code")).isEqualTo("SIGNED_OUT");
    }

    @Test
    void theEightyPercentSmsWarningIsLoggedOnceADay(CapturedOutput output) {
        redis.opsForValue().set("rl:sms-day", "398", java.time.Duration.ofHours(20));   // the cap here is 500
        for (String phone : List.of("9000000301", "9000000302")) {   // 399, 400
            assertThat(post("/auth/otp/send", Map.of("phone", phone), null).status()).isEqualTo(202);
        }
        // From 80%, a number that never signed in waits (see the next tests); the warning came once
        assertThat(post("/auth/otp/send", Map.of("phone", "9000000303"), null).body().get("code"))
                .isEqualTo("SMS_PAUSED");
        assertThat(output.getAll().split("80% of the daily SMS limit used", -1)).hasSize(2);
    }

    @Test
    void nearTheDailyBudgetPeopleWhoSignedInRecentlyStillGetCodesAndNewNumbersWaitWithAnAlert(
            CapturedOutput output) {
        signIn(PHONE);   // a sign-in this month
        LAST_SMS.clear();
        redis.opsForValue().set("rl:sms-day", "450", java.time.Duration.ofHours(20));   // 90% of 500
        Reply stranger = post("/auth/otp/send", Map.of("phone", "9000000401"), null);
        assertThat(stranger.status()).isEqualTo(503);
        assertThat(stranger.body().get("code")).isEqualTo("SMS_PAUSED");
        assertThat(Long.parseLong(stranger.retryAfter())).isPositive();
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).status()).isEqualTo(202);
        assertThat(codeSentTo(LAST_SMS, PHONE)).hasSize(6);
        // Refused ones used nothing up; the one sent did
        assertThat(redis.opsForValue().get("rl:sms-day")).isEqualTo("451");
        assertThat(output.getAll().split("SMS for new numbers paused", -1)).hasSize(2);   // once an hour
        assertThat(post("/auth/otp/send", Map.of("phone", "9000000402"), null).status()).isEqualTo(503);
        assertThat(output.getAll().split("SMS for new numbers paused", -1)).hasSize(2);
        // A whole budget: everyone stops, with its own alert
        redis.opsForValue().set("rl:sms-day", "500", java.time.Duration.ofHours(20));
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).body().get("code")).isEqualTo("SMS_PAUSED");
        assertThat(output.getAll()).contains("Daily SMS limit (500) reached");
    }

    @Test
    void theHourlyCapHoldsOffNewNumbersOnlyAndASignedOutAccountOlderThan30DaysCountsAsNew() {
        signIn(PHONE);
        redis.opsForValue().set("rl:sms-hour", "10000", java.time.Duration.ofMinutes(40));   // the default cap
        assertThat(post("/auth/otp/send", Map.of("phone", "9000000501"), null).status()).isEqualTo(503);
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).status()).isEqualTo(202);
        // Its sign-ins are all older than 30 days: like a new number
        jdbc.update("UPDATE refresh_tokens SET created_at = now() - interval '31 days'");
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).status()).isEqualTo(503);
    }

    @Test
    void aCopiedTokenRefreshedAlongAChainIsStillCaughtAfterTheNightlyCleanup() {
        Map<?, ?> first = signIn(PHONE).body();
        java.util.UUID userId = java.util.UUID.fromString((String) ((Map<?, ?>) first.get("user")).get("id"));
        String r1 = (String) first.get("refreshToken");
        // A thief copied r1 and refreshes first, then keeps refreshing: r1 → r2 → r3
        String r2 = (String) post("/auth/refresh", Map.of("refreshToken", r1), null).body().get("refreshToken");
        String r3 = (String) post("/auth/refresh", Map.of("refreshToken", r2), null).body().get("refreshToken");
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - interval '3 days' "
                + "WHERE revoke_reason = 'ROTATED'");
        // Rows ended over 30 days ago (deleted two at a time): a swapped one, five sign-outs, an expiry
        token(userId, "now() - interval '1 day'", "now() - interval '31 days'", "ROTATED");
        for (int i = 0; i < 5; i++) {
            token(userId, "now() - interval '1 day'", "now() - interval '31 days'", "SIGNED_OUT");
        }
        token(userId, "now() - interval '31 days'", null, null);

        // Day 3: the cleanup runs; the chain's swapped tokens stay (30 days)
        assertThat(signInCleanup.runOnce()).isEqualTo(1 + 5 + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens", Integer.class)).isEqualTo(3);

        // The owner's phone comes back with r1: the copy is caught and the thief's r3 stops too
        Reply owner = post("/auth/refresh", Map.of("refreshToken", r1), null);
        assertThat(owner.body().get("code")).isEqualTo("REFRESH_TOKEN_REUSED");
        assertThat(post("/auth/refresh", Map.of("refreshToken", r3), null).status()).isEqualTo(401);
    }

    @Test
    void aDeletedAccountCantSignInAgainButItsPhoneStartsANewOne() {
        Reply first = signIn(PHONE);
        String access = (String) first.body().get("accessToken");
        String refresh = (String) first.body().get("refreshToken");
        jdbc.update("UPDATE refresh_tokens SET device = 'Pixel 8'");
        assertThat(post("/auth/me/delete-code", Map.of(), access).status()).isEqualTo(202);
        String code = codeSentTo(LAST_SMS, PHONE);
        assertThat(post("/auth/me/delete", Map.of("code", code), access).status()).isEqualTo(204);
        assertThat(get("/auth/me", access).status()).isEqualTo(401);
        assertThat(post("/auth/refresh", Map.of("refreshToken", refresh), null).status()).isEqualTo(401);
        Integer labelled = jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE device IS NOT NULL",
                Integer.class);
        assertThat(labelled).isZero();   // device names can say whose phone it was

        Reply again = signIn(PHONE);
        assertThat(again.body().get("newUser")).isEqualTo(true);
        assertThat(((Map<?, ?>) again.body().get("user")).get("id"))
                .isNotEqualTo(((Map<?, ?>) first.body().get("user")).get("id"));
    }

    @Test
    void signingOutEverywhereEndsEverySessionAtOnce() {
        Reply phone = signIn(PHONE);
        Reply laptop = signIn(PHONE);
        assertThat(post("/auth/logout-all", Map.of(), (String) phone.body().get("accessToken")).status())
                .isEqualTo(204);
        assertThat(get("/auth/me", (String) laptop.body().get("accessToken")).status()).isEqualTo(401);
        assertThat(post("/auth/refresh", Map.of("refreshToken", laptop.body().get("refreshToken")), null).status())
                .isEqualTo(401);
    }

    @Test
    void endedSignInsAreDeletedAfter30DaysAndTheHealthCheckIsOpen() {
        signIn(PHONE);
        signIn(PHONE);
        // Signed in 32 days ago, a week that has no part here: the row is in the default part (deleted one by one;
        // whole weeks are dropped instead, AppDatabaseRoleIntegrationTest)
        jdbc.update("UPDATE refresh_tokens SET created_at = now() - interval '32 days', "
                + "revoked_at = now() - interval '31 days', revoke_reason = 'SIGNED_OUT' "
                + "WHERE id = (SELECT id FROM refresh_tokens ORDER BY created_at LIMIT 1)");
        assertThat(signInCleanup.runOnce()).isEqualTo(1);
        Integer left = jdbc.queryForObject("SELECT count(*) FROM refresh_tokens", Integer.class);
        assertThat(left).isEqualTo(1);

        Reply health = get(base + "/actuator/health", null);
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.body().get("status")).isEqualTo("UP");
        assertThat(health.body().containsKey("components")).isFalse();   // no details of what is checked
        assertThat(health.body().containsKey("details")).isFalse();
    }

    @Test
    void dailySmsCapPausesSendingToProtectTheBill() {
        redis.opsForValue().set("rl:sms-day", "500");
        Reply r = post("/auth/otp/send", Map.of("phone", PHONE), null);
        assertThat(r.status()).isEqualTo(503);
        assertThat(r.body().get("code")).isEqualTo("SMS_PAUSED");
        assertThat(LAST_SMS).isEmpty();
    }

    @Test
    void askingForANewCodeWhileSmsIsPausedKeepsTheCodeAlreadySent() {
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).status()).isEqualTo(202);
        String code = codeSentTo(LAST_SMS, PHONE);
        redis.opsForValue().set("rl:sms-day", "500");
        assertThat(post("/auth/otp/send", Map.of("phone", PHONE), null).body().get("code")).isEqualTo("SMS_PAUSED");
        Reply in = post("/auth/otp/verify", Map.of("phone", PHONE, "code", code), null);
        assertThat(in.status()).as(String.valueOf(in.body())).isEqualTo(200);
    }

    @Test
    void aTypoInOneRecoveryCodeKeepsTheOtherForTheNextTry() {
        Reply first = signIn(PHONE);
        verifyEmail(first, "shop@gmail.com");
        settle(PHONE);
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        String newPhone = "9700000009";
        assertThat(post("/auth/recover/start", Map.of("email", "shop@gmail.com", "newPhone", newPhone), null)
                .status()).isEqualTo(202);
        String emailCode = codeSentTo(LAST_EMAIL, "shop@gmail.com");
        String phoneCode = codeSentTo(LAST_SMS, newPhone);
        String typo = phoneCode.equals("000000") ? "111111" : "000000";
        Reply wrong = post("/auth/recover/complete", Map.of("email", "shop@gmail.com", "emailCode", emailCode,
                "newPhone", newPhone, "phoneCode", typo), null);
        assertThat(wrong.body().get("code")).isEqualTo("WRONG_CODE");
        Reply done = post("/auth/recover/complete", Map.of("email", "shop@gmail.com", "emailCode", emailCode,
                "newPhone", newPhone, "phoneCode", phoneCode), null);
        assertThat(done.status()).as(String.valueOf(done.body())).isEqualTo(200);
    }

    @Test
    void hugeRequestBodiesAreRefusedBeforeBeingRead() {
        Reply r = post("/auth/otp/send", Map.of("phone", "9".repeat(70_000)), null);
        assertThat(r.status()).isEqualTo(413);
        assertThat(r.body().get("code")).isEqualTo("REQUEST_TOO_LARGE");
    }

    @Test
    void hugeBodiesWithoutALengthAreStoppedWhileReading() throws Exception {
        byte[] big = ("{\"phone\":\"" + "9".repeat(70_000) + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        HttpRequest chunked = HttpRequest.newBuilder(URI.create(base + "/api/v1/auth/otp/send"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(big)))
                .build();
        HttpResponse<String> r = HttpClient.newHttpClient().send(chunked, HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(413);
        assertThat(r.body()).contains("REQUEST_TOO_LARGE");
    }

    @Test
    void onlyTheFileUploadMayBeALargeMultipartRequest() throws Exception {
        String boundary = "ApniDukan";
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"x\"\r\n\r\n"
                + "9".repeat(70_000) + "\r\n--" + boundary + "--\r\n";
        HttpRequest multipart = HttpRequest.newBuilder(URI.create(base + "/api/v1/auth/otp/send"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> r = HttpClient.newHttpClient().send(multipart, HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(413);
    }

    @Test
    void anExpiredRefreshTokenTriedTwiceDoesNotSignOutEverywhere() {
        Map<?, ?> other = signIn(PHONE).body();
        Map<?, ?> idle = signIn(PHONE).body();
        jdbc.update("UPDATE refresh_tokens SET expires_at = now() - interval '1 day' WHERE token_hash = ?",
                in.apnidukan.auth.service.Hashing.sha256Hex((String) idle.get("refreshToken")));

        for (int i = 0; i < 2; i++) {
            Reply r = post("/auth/refresh", Map.of("refreshToken", idle.get("refreshToken")), null);
            assertThat(r.status()).isEqualTo(401);
            assertThat(r.body().get("code")).isIn("REFRESH_TOKEN_EXPIRED", "INVALID_REFRESH_TOKEN");
        }
        // The other device is untouched
        assertThat(get("/auth/me", (String) other.get("accessToken")).status()).isEqualTo(200);
        assertThat(post("/auth/refresh", Map.of("refreshToken", other.get("refreshToken")), null).status())
                .isEqualTo(200);
    }

    @Test
    void changingAVerifiedEmailNeedsACodeFromTheOwnPhoneAndTellsTheOldAddress() {
        Reply signedIn = signIn(PHONE);
        String access = (String) signedIn.body().get("accessToken");
        verifyEmail(signedIn, "owner@gmail.com");

        // Someone holding only the token can't swap in their own email
        Reply blocked = post("/auth/email/send-code", Map.of("email", "attacker@gmail.com"), access);
        assertThat(blocked.status()).isEqualTo(403);
        assertThat(blocked.body().get("code")).isEqualTo("PHONE_CODE_REQUIRED");
        assertThat(LAST_EMAIL).doesNotContainKey("attacker@gmail.com");

        // The owner, with their phone, can
        assertThat(post("/auth/email/change-phone-code", Map.of(), access).status()).isEqualTo(202);
        String phoneCode = codeSentTo(LAST_SMS, PHONE);
        assertThat(post("/auth/email/send-code", Map.of("email", "new.owner@gmail.com", "phoneCode", phoneCode), access)
                .status()).isEqualTo(202);
        Reply changed = post("/auth/email/verify",
                Map.of("email", "new.owner@gmail.com", "code", codeSentTo(LAST_EMAIL, "new.owner@gmail.com")), access);
        assertThat(changed.status()).isEqualTo(200);
        assertThat(changed.body().get("email")).isEqualTo("new.owner@gmail.com");

        // ...and the old address hears about it
        long until = System.currentTimeMillis() + 3000;
        while (!LAST_EMAIL.getOrDefault("owner@gmail.com", "").contains("was changed")
                && System.currentTimeMillis() < until) {
            Thread.yield();
        }
        assertThat(LAST_EMAIL.get("owner@gmail.com")).contains("was changed to n***@gmail.com");
    }

    @Test
    void tokenSignedWithAnotherSecretIsRefused() {
        var other = new in.apnidukan.common.security.JwtService(
                new in.apnidukan.common.security.JwtProperties("some-other-secret-0123456789-abcdefghijkl", 15, 30),
                java.time.Clock.systemUTC());
        String forged = other.issue(new in.apnidukan.common.security.AuthPrincipal(
                java.util.UUID.randomUUID(), null, null, true), 0).token();
        Reply r = get("/admin/shops", forged);
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.body().get("code")).isEqualTo("INVALID_TOKEN");
    }

    @Test
    void corsAllowsTheShopAppAndRefusesOtherSites() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> allowed = client.send(preflight("http://localhost:5173"), HttpResponse.BodyHandlers.ofString());
        assertThat(allowed.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:5173");

        HttpResponse<String> refused = client.send(preflight("https://evil.example"), HttpResponse.BodyHandlers.ofString());
        assertThat(refused.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertThat(refused.statusCode()).isEqualTo(403);
    }

    // ---------- helpers ----------

    /** A refresh token row with these SQL expressions for its expiry and end. */
    private void token(java.util.UUID userId, String expiresAt, String revokedAt, String reason) {
        jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, created_at, expires_at, revoked_at, "
                        + "revoke_reason) VALUES (?, ?, ?, now() - interval '40 days', " + expiresAt + ", "
                        + (revokedAt == null ? "NULL" : revokedAt) + ", ?)",
                java.util.UUID.randomUUID(), userId, java.util.UUID.randomUUID().toString(), reason);
    }

    private Reply signIn(String phone) {
        post("/auth/otp/send", Map.of("phone", phone), null);
        Reply r = post("/auth/otp/verify", Map.of("phone", phone, "code", codeSentTo(LAST_SMS, phone)), null);
        assertThat(r.status()).isEqualTo(200);
        return r;
    }

    private void verifyEmail(Reply signedIn, String email) {
        String access = (String) signedIn.body().get("accessToken");
        post("/auth/email/send-code", Map.of("email", email), access);
        Reply r = post("/auth/email/verify", Map.of("email", email, "code", codeSentTo(LAST_EMAIL, email)), access);
        assertThat(r.status()).isEqualTo(200);
    }

    private HttpRequest preflight(String origin) {
        return HttpRequest.newBuilder(URI.create(base + "/api/v1/auth/otp/send"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type")
                .build();
    }

    private Reply post(String path, Object body, String token) {
        return http.post().uri(path)
                .headers(h -> bearer(h, token))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((rq, res) -> reply(res));
    }

    private Reply get(String path, String token) {
        return http.get().uri(path)
                .headers(h -> bearer(h, token))
                .exchange((rq, res) -> reply(res));
    }

    private static void bearer(org.springframework.http.HttpHeaders headers, String token) {
        if (token != null) {
            headers.setBearerAuth(token);
        }
    }

    private static Map<?, ?> readBody(org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse res)
            throws java.io.IOException {
        int status = res.getStatusCode().value();
        if (status == 202 || status == 204) {
            return Map.of();
        }
        return res.bodyTo(Map.class);
    }

    private Reply postFrom(String ip, String path, Object body) {
        return http.post().uri(path)
                .header("X-Forwarded-For", ip)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((rq, res) -> reply(res));
    }

    private static Reply reply(org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse res)
            throws java.io.IOException {
        Map<?, ?> body = readBody(res);
        return new Reply(res.getStatusCode().value(), body == null ? Map.of() : body,
                res.getHeaders().getFirst("Retry-After"));
    }

    private record Reply(int status, Map<?, ?> body, String retryAfter) {
    }
}
