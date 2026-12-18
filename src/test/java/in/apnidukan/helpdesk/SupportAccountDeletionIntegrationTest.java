package in.apnidukan.helpdesk;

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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static in.apnidukan.support.CapturingSenders.ALERTS;
import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static in.apnidukan.support.CapturingSenders.codeSentTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * M13 end to end (real Postgres and Redis): support deletes an account on a verified request from its ticket, in two
 * steps; a shop the person owns is closed first, its AutoPay and Google Play renewal stopped, by the app's own close
 * and deletion. "Now" is Thursday 17 Dec 2026, 12:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SupportAccountDeletionIntegrationTest.Clocked.class})
class SupportAccountDeletionIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);

    @TestConfiguration
    static class Clocked {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.helpdesk.new-per-hour", () -> 20);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;

    RestClient http;
    UUID boss;
    UUID owner;
    UUID customer;
    UUID salon;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory()).baseUrl(base())
                .build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        boss = person("9000000001", "Prem");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', email = 'prem@example.com', "
                + "email_verified_at = now() WHERE id = ?", boss);
        ALERTS.clear();
        LAST_SMS.clear();
        CapturingSenders.supportCodeOff = false;
        owner = person("9848012345", "Sharma");
        customer = person("9000000006", "Asha");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
    }

    @Test
    void aCustomersAccountIsDeletedFromTheirTicketInTwoStepsAndASecondTapIsSafe() {
        String ticket = ask(customer, "Please delete my Clozest account", "CUSTOMER");
        Reply checked = post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss);
        assertThat(checked.status()).as(checked.text()).isEqualTo(200);
        assertThat(map(checked.body())).containsOnlyKeys("userId", "kind", "name", "shop", "deleted")
                .containsEntry("userId", customer.toString()).containsEntry("kind", "CUSTOMER")
                .containsEntry("name", "Asha").containsEntry("shop", null).containsEntry("deleted", false);

        Reply deleted = post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", customer), boss);
        assertThat(deleted.status()).as(deleted.text()).isEqualTo(200);
        assertThat(map(deleted.body())).containsOnlyKeys("userId", "shopClosed", "autoPayStopped",
                "autoPayStopPending", "googlePlayStopped", "googlePlayStopPending", "alreadyDeleted").containsEntry("userId", customer.toString())
                .containsEntry("shopClosed", null).containsEntry("alreadyDeleted", false);
        assertThat(count("users WHERE id = '" + customer + "' AND deleted_at IS NOT NULL")).isEqualTo(1);
        // The same tap again, and the check again: nothing more, the same answer
        Reply again = post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", customer), boss);
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(map(again.body())).containsEntry("alreadyDeleted", true);
        assertThat(map(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss).body()))
                .containsEntry("deleted", true);

        // The change log: who, which ticket, which account; never the number or email
        List<String> logged = jdbc.queryForList("SELECT event || ' ' || detail FROM admin_events WHERE by_user = ? "
                + "ORDER BY at, event", String.class, boss);
        String label = jdbc.queryForObject("SELECT 'CLZ-' || number FROM tickets WHERE id = ?::uuid", String.class,
                ticket);
        assertThat(logged).containsExactly("ACCOUNT_DELETED_BY_SUPPORT ticket " + label + ", user " + customer,
                "ACCOUNT_DELETION_CHECKED ticket " + label + ", user " + customer);
        assertThat(String.join(" ", logged)).doesNotContain("9000000006");
        assertThat(count("ticket_events WHERE event = 'ACCOUNT_DELETED' AND ticket_id = '" + ticket + "'"))
                .isEqualTo(1);
    }

    @Test
    void anOwnersSalonOnAPaidPlanIsClosedWithItsAutoPayAndGooglePlayStoppedBeforeTheAccountGoes() {
        // A paid month with AutoPay on at Razorpay, and a Google Play subscription renewing
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, paid_until, bookable_until, "
                        + "razorpay_subscription_id, razorpay_status, subscription_made_at, play_purchase_token, "
                        + "play_auto_renewing, play_expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, "
                        + "'sub_PAID1', 'ACTIVE', ?, 'play-token-1', true, ?, ?, ?)", salon,
                ts(NOW.minus(Duration.ofDays(20))), ts(NOW.plus(Duration.ofDays(10))),
                ts(NOW.plus(Duration.ofDays(13))), ts(NOW.minus(Duration.ofDays(20))),
                ts(NOW.plus(Duration.ofDays(10))), ts(NOW), ts(NOW));
        String ticket = ask(owner, "Please delete my account and my salon", "PARTNER");
        Map<String, Object> checked = map(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(),
                boss).body());
        assertThat(checked).containsEntry("kind", "SHOP_OWNER").containsEntry("userId", owner.toString());
        assertThat(map(checked.get("shop"))).containsOnlyKeys("shopId", "shopCode", "name", "type", "status",
                "autoPay", "googlePlay").containsEntry("shopId", salon.toString()).containsEntry("name", "Sharma Hair")
                .containsEntry("type", "SALON").containsEntry("status", "APPROVED").containsEntry("autoPay", true)
                .containsEntry("googlePlay", true);

        Reply deleted = post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", owner), boss);
        assertThat(deleted.status()).as(deleted.text()).isEqualTo(200);
        // Neha's L1: Razorpay hasn't confirmed the cancel (it can't be reached here): "AutoPay stop pending"
        assertThat(map(deleted.body())).containsEntry("shopClosed", salon.toString())
                .containsEntry("autoPayStopped", true).containsEntry("autoPayStopPending", true)
                .containsEntry("googlePlayStopped", true)
                // Neha's A2: Google hasn't confirmed the stop either (not set up here): "Google Play stop pending"
                .containsEntry("googlePlayStopPending", true);
        assertThat(count("play_dropped_purchases WHERE purchase_token = 'play-token-1' AND NOT cancelled"))
                .isEqualTo(1);
        assertThat(count("subscription_refunds_due")).as("no refund queued").isZero();
        assertThat(count("subscription_refunds_waiting")).as("no refund waiting").isZero();
        // The owner's own closing: closed, AutoPay to be cancelled at Razorpay, Google Play to stop renewing
        assertThat(jdbc.queryForObject("SELECT status FROM shops WHERE id = ?", String.class, salon))
                .isEqualTo("CLOSED");
        assertThat(count("razorpay_cancellations WHERE subscription_id = 'sub_PAID1'")).isEqualTo(1);
        assertThat(count("play_dropped_purchases WHERE purchase_token = 'play-token-1'")).isEqualTo(1);
        assertThat(count("salon_subscriptions WHERE razorpay_subscription_id IS NOT NULL")).isZero();
        assertThat(count("shop_members WHERE user_id = '" + owner + "'")).isZero();
        assertThat(count("users WHERE id = '" + owner + "' AND deleted_at IS NOT NULL")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT detail FROM admin_events WHERE event = 'ACCOUNT_DELETED_BY_SUPPORT'",
                String.class)).endsWith(", user " + owner + ", shop " + salon);
    }

    @Test
    void onlySupportOnTheirOwnTicketsAndNeverAnUnverifiedRequestAnUnknownAccountOrTheTeam() {
        String ticket = ask(customer, "Please delete my Clozest account", "CUSTOMER");
        UUID fieldAgent = person("9000000007", "Ravi");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?",
                fieldAgent);
        UUID support = person("9000000008", "Neha");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", support);
        jdbc.update("UPDATE tickets SET assignee_id = NULL");
        // A field agent (on the team, not support): 403 SUPPORT_ONLY (anyone off the team never reaches /admin)
        for (UUID who : List.of(fieldAgent)) {
            Reply r = post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), who);
            assertThat(r.code()).as(r.text()).isEqualTo("SUPPORT_ONLY");
            assertThat(post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", customer), who).code())
                    .isEqualTo("SUPPORT_ONLY");
        }
        // A support person on a ticket not given to them: as if it weren't there; given to them: allowed
        assertThat(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), support).status())
                .isEqualTo(404);
        jdbc.update("UPDATE tickets SET assignee_id = ?", support);
        assertThat(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), support).status())
                .isEqualTo(200);
        assertThat(post("/admin/tickets/" + UUID.randomUUID() + "/account-deletion/check", Map.of(), boss)
                .status()).isEqualTo(404);
        // Confirmed for one account, another sent: refused
        Reply other = post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", owner), boss);
        assertThat(other.status()).isEqualTo(409);
        assertThat(other.code()).isEqualTo("ACCOUNT_CHANGED");
        // An email whose sender wasn't proven: refused (it may be forged)
        jdbc.update("UPDATE tickets SET source = 'EMAIL', sender_verified = false");
        assertThat(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss).code())
                .isEqualTo("REQUEST_NOT_VERIFIED");
        assertThat(post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", customer), boss).code())
                .isEqualTo("REQUEST_NOT_VERIFIED");
        // A proven email from an address no account has
        jdbc.update("UPDATE tickets SET sender_verified = true, requester_id = NULL, requester_email = "
                + "'someone@example.com'");
        Reply unknown = post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss);
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(unknown.code()).isEqualTo("ACCOUNT_NOT_FOUND");
        // Someone on the team
        jdbc.update("UPDATE tickets SET source = 'CUSTOMER', requester_id = ?", fieldAgent);
        assertThat(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss).code())
                .isEqualTo("TEAM_MEMBER");
        assertThat(count("users WHERE deleted_at IS NOT NULL")).as("nothing deleted").isZero();
        assertThat(count("admin_events WHERE event = 'ACCOUNT_DELETED_BY_SUPPORT'")).isZero();
    }

    @Test
    void aBookingAboutToStartGetsTheAppsOwnRefusalAndNothingIsClosedOrDeleted() {
        // M13.10: the customer has a booking in 30 minutes; the owner too (as a customer) and owns a salon
        UUID barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Raju', true, 0, ?, ?)", barber, salon, ts(NOW), ts(NOW));
        booking(customer, barber, "TB000001", NOW.plus(Duration.ofMinutes(20)));
        booking(owner, barber, "TB000002", NOW.plus(Duration.ofMinutes(50)));
        for (UUID who : List.of(customer, owner)) {
            String ticket = ask(who, "Please delete my Clozest account", "CUSTOMER");
            Reply checked = post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss);
            assertThat(checked.status()).as(checked.text()).isEqualTo(409);
            assertThat(checked.code()).isEqualTo("BOOKING_SOON");
            Reply deleted = post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", who), boss);
            assertThat(deleted.status()).as(deleted.text()).isEqualTo(409);
            assertThat(deleted.code()).as("the app's own refusal, unchanged").isEqualTo("BOOKING_SOON");
        }
        assertThat(count("users WHERE deleted_at IS NOT NULL")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM shops WHERE id = ?", String.class, salon))
                .as("not closed either: one transaction").isEqualTo("APPROVED");
        assertThat(count("shop_members WHERE user_id = '" + owner + "' AND role = 'OWNER'")).isEqualTo(1);
        assertThat(count("appointments WHERE status = 'CONFIRMED'")).isEqualTo(2);
        assertThat(count("admin_events WHERE event = 'ACCOUNT_DELETED_BY_SUPPORT'")).isZero();
    }

    private void booking(UUID who, UUID barber, String number, Instant at) {
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'CONFIRMED', ?, ?, ?)",
                UUID.randomUUID(), salon, barber, who, number, ts(at), ts(at.plus(Duration.ofMinutes(25))), who,
                ts(NOW), ts(NOW));
    }

    @Test
    void twoTapsAtOnceDeleteTheAccountOnce() throws Exception {
        String ticket = ask(customer, "Please delete my Clozest account", "CUSTOMER");
        post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss);
        ExecutorService two = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Reply>> taps = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                taps.add(two.submit(() -> {
                    go.await();
                    return post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", customer), boss);
                }));
            }
            go.countDown();
            List<Object> already = new ArrayList<>();
            for (Future<Reply> f : taps) {
                Reply r = f.get(30, TimeUnit.SECONDS);
                assertThat(r.status()).as(r.text()).isEqualTo(200);
                already.add(map(r.body()).get("alreadyDeleted"));
            }
            assertThat(already).containsExactlyInAnyOrder(true, false);
        } finally {
            two.shutdownNow();
        }
        assertThat(count("admin_events WHERE event = 'ACCOUNT_DELETED_BY_SUPPORT'")).isEqualTo(1);
    }

    @Test
    void withoutTheSupportCodesOwnTemplateNoCodeIsSentAndSupportIsToldWhy() {
        // Pooja's M1: never the sign-in code's words for support's code
        CapturingSenders.supportCodeOff = true;
        try {
            String ticket = ask(customer, "Please delete my Clozest account", "CUSTOMER");
            jdbc.update("UPDATE tickets SET source = 'EMAIL_MANUAL', phone_confirmed = true WHERE id = ?::uuid", ticket);
            Reply sent = post("/admin/tickets/" + ticket + "/account-deletion/send-code", Map.of(), boss);
            assertThat(sent.status()).as(sent.text()).isEqualTo(503);
            assertThat(sent.code()).isEqualTo("SUPPORT_CODE_SMS_OFF");
            assertThat(LAST_SMS).doesNotContainKey("9000000006");
            assertThat(count("ticket_events WHERE event = 'ACCOUNT_CODE_SENT'")).isZero();
        } finally {
            CapturingSenders.supportCodeOff = false;
        }
    }

    @Test
    void aRequestMadeByHandIsVerifiedOnlyByTheCodeReadBackNeverBySupportsTick() {
        // N1: a ticket made by hand from an email, support ticked "I've confirmed this is their own number"
        String ticket = ask(customer, "Please delete my Clozest account", "CUSTOMER");
        jdbc.update("UPDATE tickets SET source = 'EMAIL_MANUAL', phone_confirmed = true WHERE id = ?::uuid", ticket);
        String path = "/admin/tickets/" + ticket + "/account-deletion";
        for (Reply r : List.of(post(path + "/check", Map.of(), boss),
                post(path, Map.of("userId", customer), boss))) {
            assertThat(r.status()).as(r.text()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("CODE_NEEDED");
        }
        // The code goes by SMS to the account's own phone; support sees only its last two digits
        Reply sent = post(path + "/send-code", Map.of(), boss);
        assertThat(sent.status()).as(sent.text()).isEqualTo(202);
        assertThat(map(sent.body())).containsOnlyKeys("userId", "sentTo").containsEntry("userId", customer.toString())
                .containsEntry("sentTo", "ending 06");
        String code = codeSentTo(LAST_SMS, "9000000006");
        assertThat(LAST_SMS.get("9000000006")).as("Pooja's M1: on the support code's own template")
                .startsWith("support code ");
        String wrong = code.equals("111111") ? "222222" : "111111";
        Reply bad = post(path + "/verify-code", Map.of("userId", customer, "code", wrong), boss);
        assertThat(bad.status()).as(bad.text()).isEqualTo(400);
        assertThat(bad.code()).isEqualTo("WRONG_CODE");
        assertThat(post(path + "/verify-code", Map.of("userId", owner, "code", code), boss).code())
                .as("the code went to another account").isEqualTo("ACCOUNT_CHANGED");
        assertThat(post(path + "/check", Map.of(), boss).code()).as("a wrong code verifies nothing")
                .isEqualTo("CODE_NEEDED");
        Instant verifiedAt = CLOCK.instant();
        Reply right = post(path + "/verify-code", Map.of("userId", customer, "code", code), boss);
        assertThat(right.status()).as(right.text()).isEqualTo(200);
        assertThat(map(right.body())).containsOnlyKeys("userId", "verifiedUntil")
                .containsEntry("userId", customer.toString());
        // F1: verified until 30 minutes after the code was read back
        assertThat(Instant.parse((String) map(right.body()).get("verifiedUntil")))
                .isEqualTo(verifiedAt.plus(Duration.ofMinutes(30)));
        assertThat(post(path + "/verify-code", Map.of("userId", customer, "code", code), boss).status())
                .as("a code works once").isEqualTo(400);
        // Verified for 30 minutes only: 29:59 after, still; 30:01 after, a code is needed again
        CLOCK.set(verifiedAt.plus(Duration.ofMinutes(30)).minusSeconds(1));
        assertThat(post(path + "/check", Map.of(), boss).status()).as("29:59").isEqualTo(200);
        CLOCK.set(verifiedAt.plus(Duration.ofMinutes(30)).plusSeconds(1));
        assertThat(post(path + "/check", Map.of(), boss).code()).as("30:01").isEqualTo("CODE_NEEDED");
        CLOCK.set(NOW.plus(Duration.ofMinutes(10)));
        assertThat(post(path + "/check", Map.of(), boss).status()).isEqualTo(200);
        assertThat(count("users WHERE deleted_at IS NOT NULL")).as("nothing deleted yet").isZero();
        Reply deleted = post(path, Map.of("userId", customer), boss);
        assertThat(deleted.status()).as(deleted.text()).isEqualTo(200);
        assertThat(count("users WHERE id = '" + customer + "' AND deleted_at IS NOT NULL")).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT event FROM ticket_events WHERE ticket_id = ?::uuid AND event LIKE "
                + "'ACCOUNT_%' ORDER BY at, event", String.class, ticket))
                .containsExactly("ACCOUNT_CODE_SENT", "ACCOUNT_CODE_VERIFIED", "ACCOUNT_DELETED");
        assertThat(String.join(" ", jdbc.queryForList("SELECT coalesce(detail, '') FROM ticket_events WHERE "
                + "ticket_id = ?::uuid", String.class, ticket))).doesNotContain("9000000006").doesNotContain(code);

        // N1(b): the super admins are emailed: ids and the ticket's number only
        String label = jdbc.queryForObject("SELECT 'CLZ-' || number FROM tickets WHERE id = ?::uuid", String.class,
                ticket);
        CapturingSenders.Email alert = waitForAlert();
        assertThat(alert.to()).isEqualTo("prem@example.com");
        assertThat(alert.subject()).isEqualTo("Clozest security: an account was deleted by support");
        assertThat(alert.body()).contains("Ticket: " + label).contains(customer.toString()).contains(boss.toString())
                .contains("By: Prem (super admin)")
                .contains("EMAIL_MANUAL").doesNotContain("9000000006").doesNotContain("Asha")
                .doesNotContain("@");
        // No phone number in it: the ids (random UUIDs, whose last group can hold 10 digits in a row) left out first
        assertThat(alert.body().replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<id>"))
                .doesNotContainPattern("\\d{10}");

        // A request from the app needs no code
        String fromApp = ask(owner, "Please delete my account", "PARTNER");
        assertThat(post("/admin/tickets/" + fromApp + "/account-deletion/send-code", Map.of(), boss).code())
                .isEqualTo("CODE_NOT_NEEDED");
    }

    @Test
    void theSamePersonOnTwoTicketsIsDeletedOnceAndTheOtherTicketSaysAlreadyDeleted() {
        // Sneha's L6: deleted from one ticket, the person's other ticket answers alreadyDeleted (not "not found")
        String first = ask(customer, "Please delete my Clozest account", "CUSTOMER");
        String second = ask(customer, "Delete my account please, I wrote before too", "CUSTOMER");
        assertThat(second).isNotEqualTo(first);
        assertThat(post("/admin/tickets/" + first + "/account-deletion", Map.of("userId", customer), boss).status())
                .isEqualTo(200);
        Reply again = post("/admin/tickets/" + second + "/account-deletion", Map.of("userId", customer), boss);
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(map(again.body())).containsEntry("alreadyDeleted", true).containsEntry("userId",
                customer.toString());
        Reply checked = post("/admin/tickets/" + second + "/account-deletion/check", Map.of(), boss);
        assertThat(checked.status()).as(checked.text()).isEqualTo(200);
        assertThat(map(checked.body())).containsEntry("deleted", true);
        assertThat(count("admin_events WHERE event = 'ACCOUNT_DELETED_BY_SUPPORT'")).isEqualTo(1);
    }

    private static CapturingSenders.Email waitForAlert() {
        long until = System.nanoTime() + 3_000_000_000L;
        while (ALERTS.isEmpty() && System.nanoTime() < until) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(ALERTS).as("alert sent").isNotEmpty();
        return List.copyOf(ALERTS).get(0);
    }

    @Test
    void checksAndDeletionsAreLimitedPerSupportPerson() {
        String ticket = ask(customer, "Please delete my Clozest account", "CUSTOMER");
        for (int i = 0; i < 30; i++) {
            assertThat(post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss).status())
                    .isEqualTo(200);
        }
        Reply over = post("/admin/tickets/" + ticket + "/account-deletion/check", Map.of(), boss);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.code()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(post("/admin/tickets/" + ticket + "/account-deletion", Map.of("userId", customer), boss).status())
                .isEqualTo(429);
        assertThat(count("users WHERE deleted_at IS NOT NULL")).isZero();
    }

    // ---------- helpers ----------

    private String ask(UUID who, String message, String app) {
        Reply r = post("/helpdesk/tickets", Map.of("app", app, "message", message), who);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return (String) map(r.body()).get("id");
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    private UUID person(String phone, String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        Boolean isAdmin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class,
                who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(isAdmin)),
                sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path))
                .headers(h -> h.setBearerAuth(token(who)));
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private String base() {
        return "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1";
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() || text.equals("null") ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text, String.valueOf(res.getHeaders().getContentType()));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static List<?> list(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (List<?>) r.body();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    private record Reply(int status, Object body, String text, String contentType) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
