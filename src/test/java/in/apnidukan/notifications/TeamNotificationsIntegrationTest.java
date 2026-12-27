package in.apnidukan.notifications;

import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.notifications.service.NotificationSendJob;
import in.apnidukan.notifications.service.TeamWorkJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.RecordingPushes;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static in.apnidukan.support.RecordingPushes.PUSHED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Notifications on the admin website, against real Postgres: who is told, once until they read it, never on their
 * customer or partner app, and nothing after they signed out or left the team. Scenario rows: docs/scenarios.md section
 * 34f.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, RecordingPushes.class, TeamNotificationsIntegrationTest.Fakes.class})
class TeamNotificationsIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-19T06:30:00Z");   // noon in India
    static final TestClock CLOCK = new TestClock(NOW);

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired TeamWorkJob job;
    @Autowired NotificationSendJob sendJob;
    @Autowired SecurityAlerts alerts;
    @Autowired in.apnidukan.helpdesk.service.StrandedTicketJob stranded;
    @Autowired org.springframework.transaction.support.TransactionOperations transactions;
    @Autowired in.apnidukan.notifications.repo.TeamDeviceStore store;

    RestClient http;
    UUID boss;
    UUID neha;
    UUID anil;
    final Map<UUID, UUID> signIns = new HashMap<>();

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
        signIns.clear();
        jdbc.execute("ALTER TABLE tickets ALTER COLUMN number RESTART WITH 1001");
        boss = member("9000000001", "Prem Jha", "SUPER_ADMIN", null);
        neha = member("9800000001", "Neha Singh", "ADMIN", "SUPPORT");
        anil = UUID.randomUUID();
        TestData.user(jdbc, anil, "9000000002");
        jdbc.update("UPDATE users SET name = 'Anil Kumar' WHERE id = ?", anil);
        PUSHED.clear();
        RecordingPushes.failing = false;
    }

    // ---------- tickets ----------

    @Test
    void theHolderIsToldOnceUntilTheyOpenItAndOnlyOnTheAdminWebsite() {
        subscribe(neha, "neha");
        RecordingPushes.devices(jdbc, neha, "nehas-own");   // her own customer app and browser
        write(anil, "My 9876543210 refund did not come");
        write(anil, "Please help");
        assertThat(round()).containsExactly("neha TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket());
        assertThat(PUSHED.toString()).doesNotContain("refund").doesNotContain("98765").doesNotContain("Kumar")
                .doesNotContain("nehas-own");
        // Several more before she opens it: nothing
        write(anil, "Hello?");
        assertThat(round()).isEmpty();
        // She opened it, and he writes again
        assertThat(get("/admin/tickets/" + ticket(), neha).status()).isEqualTo(200);
        assertThat(round()).isEmpty();
        write(anil, "One more thing");
        assertThat(round()).hasSize(1);
        // She answers: it waits on him; his next message tells her again
        get("/admin/tickets/" + ticket(), neha);
        assertThat(post("/admin/tickets/" + ticket() + "/reply", Map.of("seenSeq", 999_999, "body", "Checking."), neha)
                .status()).isEqualTo(200);
        assertThat(round()).isEmpty();
        write(anil, "Thank you");
        assertThat(round()).hasSize(1);
    }

    @Test
    void aTicketNobodyHasGoesToTheSuperAdminsAndOneGivenOnToItsNewHolder() {
        jdbc.update("INSERT INTO support_away (user_id, since) VALUES (?, now())", neha);
        subscribe(boss, "boss");
        subscribe(neha, "neha");
        write(anil, "Is anyone there?");
        assertThat(round()).containsExactly("boss TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket());
        assertThat(PUSHED.toString()).contains("Nobody has it yet");
        // He reads it and gives it to Neha: she is told it is hers, he isn't told again
        Reply detail = get("/admin/tickets/" + ticket(), boss);
        jdbc.update("DELETE FROM support_away");
        long version = ((Number) field(detail.body(), "version")).longValue();
        assertThat(post("/admin/tickets/" + ticket() + "/assign", Map.of("version", version, "assigneeId", neha), boss)
                .status()).isEqualTo(200);
        List<String> told = round();
        assertThat(told).containsExactly("neha TEAM_TICKET A ticket for you|/tickets/" + ticket());
        assertThat(round()).isEmpty();
        // Given by hand, and he writes: a message again, once
        write(anil, "Any news?");
        assertThat(round()).containsExactly("neha TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket());
        get("/admin/tickets/" + ticket(), neha);
        assertThat(round()).isEmpty();
    }

    @Test
    void aTicketReadBeforeNotificationsWereTurnedOnIsNotToldAndOneGivenButNeverOpenedIs() {
        jdbc.update("INSERT INTO support_away (user_id, since) VALUES (?, now())", neha);
        for (String who : List.of("9000000101", "9000000102", "9000000103")) {
            UUID id = UUID.randomUUID();
            TestData.user(jdbc, id, who);
            write(id, "Question from " + who);
        }
        List<String> tickets = jdbc.queryForList("SELECT id::text FROM tickets ORDER BY number", String.class);
        jdbc.update("DELETE FROM support_away");
        tickets.forEach(t -> giveTo(neha, t));
        get("/admin/tickets/" + tickets.get(0), neha);   // opened it: she knows
        // Read by whoever held it, before who read it was kept: nobody can say it was news to her
        jdbc.update("UPDATE tickets SET support_seen_by = NULL WHERE id = ?::uuid", tickets.get(1));
        subscribe(neha, "neha");
        assertThat(round()).containsExactly("neha TEAM_TICKET A ticket for you|/tickets/" + tickets.get(2));
        assertThat(round()).isEmpty();
    }

    @Test
    void aTicketTheHelpdeskGivesOnWhenSomeoneIsAwayIsToldToItsNewHolder() {
        write(anil, "My refund did not come");
        get("/admin/tickets/" + ticket(), neha);   // Neha holds it and has read it
        UUID kiran = member("9800000003", "Kiran", "ADMIN", "SUPPORT");
        subscribe(kiran, "kiran");
        assertThat(round()).isEmpty();
        jdbc.update("INSERT INTO support_away (user_id, since) VALUES (?, now())", neha);
        assertThat(stranded.runOnce()).isEqualTo(1);
        assertThat(round()).containsExactly("kiran TEAM_TICKET A ticket for you|/tickets/" + ticket());
        get("/admin/tickets/" + ticket(), kiran);
        assertThat(round()).isEmpty();
    }

    @Test
    void aTicketWaitingUnassignedIsToldToWhoeverJoinsSupportAndGetsItButNotOneTheyTookThemselves() {
        jdbc.update("INSERT INTO support_away (user_id, since) VALUES (?, now())", neha);
        write(anil, "Is anyone there?");
        get("/admin/tickets/" + ticket(), boss);   // read by the super admin while nobody had it
        Reply joined = post("/admin/team", Map.of("phone", "9800000004", "email", "priya@test.in", "name", "Priya",
                "role", "ADMIN", "designation", "SUPPORT", "pincodes", List.of()), boss);
        assertThat(joined.status()).as(joined.text()).isEqualTo(201);
        UUID priya = jdbc.queryForObject("SELECT id FROM users WHERE phone = '9800000004'", UUID.class);
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets", UUID.class)).isEqualTo(priya);
        signIn(priya);
        subscribe(priya, "priya");
        // Had she taken it herself, there is nothing to tell
        assertThat(jdbc.update("UPDATE ticket_events SET actor_id = ? WHERE event = 'ASSIGNED'", priya)).isEqualTo(1);
        assertThat(round()).isEmpty();
        jdbc.update("UPDATE ticket_events SET actor_id = ? WHERE event = 'ASSIGNED'", boss);
        jdbc.update("DELETE FROM team_told");
        assertThat(round()).containsExactly("priya TEAM_TICKET A ticket for you|/tickets/" + ticket());
        assertThat(round()).isEmpty();
    }

    /** A super admin opens it and gives it to this person. */
    private void giveTo(UUID who, String ticket) {
        Object version = field(get("/admin/tickets/" + ticket, boss).body(), "version");
        assertThat(post("/admin/tickets/" + ticket + "/assign", Map.of("version", version, "assigneeId", who), boss)
                .status()).isEqualTo(200);
    }

    @Test
    void twoServersLookingAtOnceTakeTurnsAndTellItOnce() throws Exception {
        subscribe(neha, "neha");
        write(anil, "Question");
        java.util.concurrent.CompletableFuture<Integer> other = new java.util.concurrent.CompletableFuture<>();
        transactions.executeWithoutResult(s -> {
            store.lockRound();
            new Thread(() -> other.complete(job.runOnce())).start();
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            assertThat(other).isNotDone();
            assertThat(count("notification_jobs WHERE type = 'TEAM_TICKET'")).isZero();
        });
        assertThat(other.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(job.runOnce()).isZero();
    }

    @Test
    void manyAtOnceAreOneNotification() {
        subscribe(neha, "neha");
        for (int i = 0; i < 5; i++) {
            UUID who = UUID.randomUUID();
            TestData.user(jdbc, who, "900000010" + i);
            write(who, "Question " + i);
        }
        assertThat(round()).containsExactly("neha TEAM_TICKET Support tickets|/tickets");
        assertThat(PUSHED.toString()).contains("5 tickets need you.");
        assertThat(round()).isEmpty();
    }

    @Test
    void aPromiseComingUpIsToldWhenItIsNearAndOnceMoreAtTheEnd() {
        subscribe(neha, "neha");
        write(anil, "My refund did not come");
        get("/admin/tickets/" + ticket(), neha);   // read, and not answered
        assertThat(round()).isEmpty();
        jdbc.update("UPDATE tickets SET not_acknowledged = true");
        CLOCK.advance(Duration.ofHours(19));
        assertThat(round()).isEmpty();
        CLOCK.advance(Duration.ofHours(2));
        assertThat(round()).containsExactly("neha TEAM_ACKNOWLEDGE Tell them we have it|/tickets/" + ticket());
        assertThat(PUSHED.toString()).contains("must be acknowledged by 20 Dec, 12:00 PM");
        CLOCK.advance(Duration.ofMinutes(119));
        assertThat(round()).isEmpty();
        CLOCK.advance(Duration.ofMinutes(1));   // the last hour
        assertThat(round()).containsExactly("neha TEAM_ACKNOWLEDGE Last call: tell them we have it|/tickets/" + ticket());
        assertThat(round()).isEmpty();
        CLOCK.advance(Duration.ofDays(4).minusHours(2));
        assertThat(round()).isEmpty();   // 4 days and 21 hours
        CLOCK.advance(Duration.ofDays(1));
        signedInAgain();
        assertThat(round()).containsExactly("neha TEAM_TICKET_DUE A ticket is due|/tickets/" + ticket());
        assertThat(PUSHED.toString()).contains("was promised by 26 December");
        assertThat(round()).isEmpty();
        CLOCK.advance(Duration.ofHours(22));
        signedInAgain();
        assertThat(round()).isEmpty();
        CLOCK.advance(Duration.ofHours(1));   // 4 hours before the 7 days are over
        assertThat(round()).containsExactly("neha TEAM_TICKET_DUE Last call: a ticket is due|/tickets/" + ticket());
        assertThat(round()).isEmpty();
    }

    @Test
    void aCallMeBackIsToldAsACallNotAsAMessage() {
        subscribe(neha, "neha");
        write(anil, "Please call me");
        jdbc.update("UPDATE tickets SET callback_at = ?, callback_due_at = ?", Timestamp.from(NOW),
                Timestamp.from(NOW.plus(Duration.ofHours(22))));
        assertThat(round()).containsExactly("neha TEAM_CALL_BACK Call back asked|/tickets/" + ticket());
        assertThat(PUSHED.toString()).contains("Anil wants a call by 20 Dec, 10:00 AM, ticket CLZ-1001.");
        assertThat(round()).isEmpty();
        // He writes more on that request (My requests in an older app): the call still waits, and the message is told too
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(post("/helpdesk/tickets/" + ticket() + "/messages", Map.of("message", "After 5 pm please"), anil)
                .status()).isEqualTo(200);
        assertThat(round()).containsExactly("neha TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket());
        assertThat(round()).isEmpty();
        get("/admin/tickets/" + ticket(), neha);
        assertThat(round()).isEmpty();
        assertThat(count("team_told WHERE kind = 'TEAM_CALL_BACK'")).isEqualTo(1);
    }

    @Test
    void aNameWithALinkOrANumberIsNeverOnALockScreen() {
        subscribe(neha, "neha");
        subscribe(boss, "boss");
        jdbc.update("UPDATE users SET name = 'Anil at win.example.com' WHERE id = ?", anil);
        write(anil, "Question");
        assertThat(round()).containsExactly("neha TEAM_TICKET Someone wrote in ticket CLZ-1001|/tickets/" + ticket());
        UUID shop = salon("Call 98765 43210 now");
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT', status_since = ? WHERE id = ?", Timestamp.from(NOW), shop);
        assertThat(round()).hasSize(1);
        assertThat(PUSHED.toString()).contains("A new business waits for approval.").doesNotContain("98765");
    }

    // ---------- salons, payments, security ----------

    @Test
    void aSalonSentForApprovalAndSentAgainGoesToWhoeverChecksIt() {
        UUID agent = member("9800000002", "Ravi", "ADMIN", "FIELD_AGENT");
        subscribe(agent, "agent");
        subscribe(boss, "boss");
        subscribe(neha, "neha");
        UUID shop = salon("Royal Cuts");
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT', status_since = ?, assigned_admin_id = ? WHERE id = ?",
                Timestamp.from(NOW), agent, shop);
        assertThat(round()).containsExactly("agent TEAM_SHOP_CHECK To check|/shops/" + shop);
        assertThat(PUSHED.toString()).contains("Royal Cuts waits for approval.");
        assertThat(round()).isEmpty();
        // Approved; later its photos are sent again, and nobody has it
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, assigned_admin_id = NULL WHERE id = ?", shop);
        assertThat(round()).isEmpty();
        jdbc.update("UPDATE shops SET recheck_since = ? WHERE id = ?", Timestamp.from(NOW.plusSeconds(60)), shop);
        assertThat(round()).containsExactly("boss TEAM_SHOP_CHECK To check|/shops/" + shop);
        assertThat(PUSHED.toString()).contains("Royal Cuts sent something again to check.");
    }

    @Test
    void paymentsAreToldAgainOnlyWhenThereAreMoreThanLastTime() {
        subscribe(boss, "boss");
        subscribe(neha, "neha");
        UUID shop = salon("Royal Cuts");
        stuck(shop, "sub_1");
        stuck(shop, "sub_2");
        assertThat(round()).containsExactly("boss TEAM_REFUNDS Refunds need a look|/payments/refunds");
        assertThat(PUSHED.toString()).contains("2 refunds or cancels aren't going through.");
        assertThat(round()).isEmpty();
        jdbc.update("UPDATE razorpay_cancellations SET confirmed_at = now() WHERE subscription_id = 'sub_1'");
        assertThat(round()).isEmpty();   // one left: better, not news
        stuck(shop, "sub_3");
        assertThat(round()).containsExactly("boss TEAM_REFUNDS Refunds need a look|/payments/refunds");
        jdbc.update("UPDATE razorpay_cancellations SET confirmed_at = now()");
        assertThat(round()).isEmpty();
        assertThat(count("team_told")).isZero();
    }

    /** An AutoPay cancel Razorpay never confirmed, wanted long ago. */
    private void stuck(UUID shop, String id) {
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at, tries) VALUES (?, ?, ?, 99)",
                id, shop, Timestamp.from(NOW.minus(Duration.ofDays(5))));
    }

    @Test
    void aSecurityAlertReachesTheSuperAdminsWithoutANameAndAnEverydaySignInDoesNot() {
        subscribe(boss, "boss");
        subscribe(neha, "neha");
        alerts.send(SecurityAlerts.Kind.ADMIN_SIGN_IN, "Prem signed in", "Prem signed in on a laptop");
        alerts.send(SecurityAlerts.Kind.TOKEN_REUSED, "copied token", "Anil Kumar's sign-in");
        long until = System.currentTimeMillis() + 5_000;
        while (count("notification_jobs WHERE type = 'TEAM_SECURITY'") == 0 && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
        assertThat(send()).containsExactly("boss TEAM_SECURITY Clozest security|null");
        assertThat(PUSHED.toString()).doesNotContain("Anil").doesNotContain("Prem");
    }

    // ---------- whose browsers ----------

    @Test
    void signingOutOrLeavingTheTeamStopsItAtOnce() {
        subscribe(neha, "neha");
        subscribe(boss, "boss");
        write(anil, "Question one");
        // Queued, then she signs out before it goes
        assertThat(job.runOnce()).isEqualTo(1);
        jdbc.update("UPDATE refresh_tokens SET revoked_at = now(), revoke_reason = 'SIGNED_OUT' WHERE user_id = ?", neha);
        assertThat(send()).isEmpty();
        write(anil, "Question two");
        assertThat(round()).isEmpty();
        // Off the team: the same, with the sign-in still good
        jdbc.update("DELETE FROM refresh_tokens WHERE user_id = ?", neha);
        signIn(neha);
        subscribe(neha, "neha");
        jdbc.update("UPDATE users SET admin_role = 'NONE', admin_designation = NULL WHERE id = ?", neha);
        assertThat(round()).isEmpty();
        assertThat(store.forgetDead(CLOCK.instant(), 100)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT user_id FROM admin_push_devices", UUID.class)).isEqualTo(boss);
    }

    @Test
    void signingOutOnOneBrowserStopsThatOneAndTheOtherGoesOn() {
        subscribe(neha, "laptop");
        UUID laptop = signIns.get(neha);
        signIn(neha);
        subscribe(neha, "phone");
        write(anil, "Question one");
        assertThat(round()).containsExactlyInAnyOrder("laptop TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket(),
                "phone TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket());
        get("/admin/tickets/" + ticket(), neha);
        assertThat(round()).isEmpty();
        // Signed out on the laptop as the website does it
        jdbc.update("UPDATE refresh_tokens SET token_hash = encode(sha256('laptops-own-refresh-token'::bytea), 'hex') "
                + "WHERE session_id = ?", laptop);
        Integer signedOut = http.post().uri("/auth/logout").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("refreshToken", "laptops-own-refresh-token"))
                .exchange((rq, res) -> res.getStatusCode().value());
        assertThat(signedOut).isEqualTo(204);
        write(anil, "Question two");
        assertThat(round()).containsExactly("phone TEAM_TICKET Anil wrote in ticket CLZ-1001|/tickets/" + ticket());
    }

    @Test
    void tenBrowsersAPersonAndWhatTheTeamIsToldIsNeverInTheirOwnAppsList() {
        for (int i = 1; i <= 11; i++) {
            redis.delete("rl:team-push:" + neha);
            CLOCK.advance(Duration.ofSeconds(1));
            subscribe(neha, "browser" + i);
        }
        assertThat(count("admin_push_devices")).isEqualTo(10);
        assertThat(count("admin_push_devices WHERE endpoint LIKE '%/browser1'")).isZero();   // the oldest went
        write(anil, "Question");
        assertThat(round()).hasSize(10);
        Reply bell = get("/me/notifications", neha);
        assertThat(bell.status()).as(bell.text()).isEqualTo(200);
        assertThat(bell.text()).doesNotContain("TEAM_").doesNotContain("CLZ-1001");
        assertThat(get("/me/notifications/unread-count", neha).text()).doesNotContain("1");
    }

    @Test
    void onlyTheTeamCanTurnItOnAndOnlyForARealPushService() {
        signIn(anil);
        assertThat(post("/admin/push-subscriptions", browser("anil"), anil).status()).isIn(403, 404);
        assertThat(get("/admin/push-key", anil).status()).isIn(403, 404);
        assertThat(get("/admin/push-key", neha).status()).isEqualTo(200);
        Map<String, Object> inside = new HashMap<>(browser("x"));
        inside.put("endpoint", "https://169.254.169.254/latest");
        assertThat(post("/admin/push-subscriptions", inside, neha).status()).isEqualTo(400);
        // Off again in this browser
        subscribe(neha, "neha");
        assertThat(call(HttpMethod.DELETE, "/admin/push-subscriptions", Map.of("endpoint", endpoint("neha")), neha)
                .status()).isEqualTo(204);
        write(anil, "Question");
        assertThat(round()).isEmpty();
        // Another of the team signs in on the same browser: it is theirs now
        subscribe(neha, "shared");
        subscribe(boss, "shared");
        assertThat(jdbc.queryForObject("SELECT user_id FROM admin_push_devices", UUID.class)).isEqualTo(boss);
    }

    // ---------- helpers ----------

    /** One round of looking and sending: "browser TYPE title|url" of each notification that went. */
    private List<String> round() {
        PUSHED.clear();
        job.runOnce();
        return send();
    }

    private List<String> send() {
        PUSHED.clear();
        sendJob.runOnce();
        return PUSHED.stream().map(p -> {
            String browser = p.substring(0, p.indexOf('|'));
            Object json = JSON.readValue(p.substring(p.indexOf('{')), Object.class);
            return browser.substring(browser.lastIndexOf('/') + 1) + " " + field(json, "type") + " "
                    + field(json, "title") + "|" + field(json, "url");
        }).toList();
    }

    private UUID member(String phone, String name, String role, String designation) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        jdbc.update("UPDATE users SET admin_role = ?, admin_designation = ?, admin_since = ?, name = ? WHERE id = ?",
                role, designation, Timestamp.from(NOW), name, id);
        signIn(id);
        return id;
    }

    private void signIn(UUID who) {
        UUID session = UUID.randomUUID();
        signIns.put(who, session);
        Instant now = CLOCK.instant();
        jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, created_at, expires_at, session_id) VALUES "
                        + "(?, ?, ?, ?, ?, ?)", UUID.randomUUID(), who, session.toString().replace("-", ""),
                Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(30))), session);
    }

    /** The same sign-ins, still good days later. */
    private void signedInAgain() {
        jdbc.update("UPDATE refresh_tokens SET expires_at = ?", Timestamp.from(CLOCK.instant().plus(Duration.ofDays(30))));
    }

    private static String endpoint(String name) {
        return "https://fcm.googleapis.com/fcm/send/" + name;
    }

    private static Map<String, Object> browser(String name) {
        byte[] key = new byte[65];
        key[0] = 4;
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return Map.of("endpoint", endpoint(name), "keys", Map.of("p256dh", b64.encodeToString(key), "auth",
                b64.encodeToString(new byte[16])));
    }

    private void subscribe(UUID who, String name) {
        Reply r = post("/admin/push-subscriptions", browser(name), who);
        assertThat(r.status()).as(r.text()).isEqualTo(204);
    }

    private UUID salon(String name) {
        UUID owner = UUID.randomUUID();
        TestData.user(jdbc, owner, "9000000300");
        UUID shop = UUID.randomUUID();
        TestData.salon(jdbc, shop, owner);
        jdbc.update("UPDATE shops SET name = ? WHERE id = ?", name, shop);
        return shop;
    }

    private void write(UUID who, String text) {
        CLOCK.advance(Duration.ofSeconds(1));
        Reply r = post("/helpdesk/chat/messages", Map.of("app", "CUSTOMER", "clientMessageId", UUID.randomUUID(),
                "message", text), who);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
    }

    private String ticket() {
        return jdbc.queryForObject("SELECT id::text FROM tickets", String.class);
    }

    private long count(String fromWhere) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        Boolean admin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class, who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(admin), signIns.get(who)),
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
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        return new Reply(res.getStatusCode().value(), text.isBlank() ? Map.of() : JSON.readValue(text, Object.class),
                text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Object field(Object json, String name) {
        return json instanceof Map<?, ?> m ? m.get(name) : null;
    }

    private record Reply(int status, Object body, String text) {
    }
}
