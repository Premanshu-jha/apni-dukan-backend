package in.apnidukan.helpdesk;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.helpdesk.service.TicketEmailJob;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static in.apnidukan.support.CapturingSenders.AUTOMATIC_TO;
import static in.apnidukan.support.CapturingSenders.EMAILS_SENT;
import static in.apnidukan.support.CapturingSenders.LAST_EMAIL;
import static org.assertj.core.api.Assertions.assertThat;

/** A new email to support@clozest.in makes a ticket, and its sender gets one automatic reply with the number: never a robot, a list or us. */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, EmailToSupportIntegrationTest.Fakes.class})
class EmailToSupportIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-28T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    private static final String SECRET = "test-helpdesk-secret-0123456789-abcdef";
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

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
        registry.add("app.helpdesk.inbound-secret", () -> SECRET);
        registry.add("app.helpdesk.email-tickets-per-day", () -> 8);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired TicketEmailJob emailJob;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;

    private RestClient http;
    private UUID boss;
    private int ids;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1").build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
        LAST_EMAIL.clear();
        EMAILS_SENT.clear();
        AUTOMATIC_TO.clear();
        CLOCK.set(NOW);
        jdbc.execute("ALTER TABLE tickets ALTER COLUMN number RESTART WITH 1001");
        boss = UUID.randomUUID();
        TestData.user(jdbc, boss, "9000000001");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
    }

    @Test
    void aProvenSenderGetsOneAutomaticReplyWithTheNumberAndACopyWithoutLinks() throws Exception {
        String mail = proven("vikram@gmail.com", "\"Buy Now www.evil.example\" <vikram@gmail.com>", "Win www.evil.example", "", "Click "
                + "http://evil.example/a.html or write to me@evil.example.\r\nIt cost 3.5 lakh");
        Callable<String> post = () -> send(mail);
        assertThat(atOnce(List.of(post, post))).as("the worker tried twice, at once").containsExactlyInAnyOrder("CREATED", "DUPLICATE");
        assertThat(count("tickets")).isEqualTo(1);
        emailJob.runOnce();
        emailJob.runOnce();
        assertThat(EMAILS_SENT).isEqualTo(Map.of("vikram@gmail.com", 1));
        assertThat(AUTOMATIC_TO).containsExactly("vikram@gmail.com");
        assertThat(LAST_EMAIL.get("vikram@gmail.com")).isEqualTo("""
                Hi,

                We've got your email to Clozest and opened ticket CLZ-1001. A person on our team reads it and answers you by email. \
                We'll resolve it by 4 January 2027. This is an automatic reply.

                To add anything (a photo or screenshot too), just reply to this email (keep CLZ-1001 in the subject).

                Clozest Support

                Your message:
                > Click http[:]//evil[.]example/a[.]html or write to me[at]evil[.]example.
                > It cost 3.5 lakh""");
        assertThat(jdbc.queryForObject("SELECT subject FROM ticket_emails", String.class)).isEqualTo("[CLZ-1001] We've got your request");

        // Our team has their words, and a reply goes into the ticket without another automatic one
        assertThat(admin("GET", "/admin/tickets?view=ACTIVE")).contains("Win www.evil.example");
        assertThat(send(proven("vikram@gmail.com", "vikram@gmail.com", "Re: [CLZ-1001] We've got your request", "", "One more thing")))
                .isEqualTo("ADDED");
        emailJob.runOnce();
        assertThat(EMAILS_SENT).isEqualTo(Map.of("vikram@gmail.com", 1));
    }

    @Test
    void aLongComplaintComesBackWholeOnlyToAProvenSender() {
        String words = "My booking went wrong. ".repeat(420) + "The end of it";   // 9,673 letters
        assertThat(send(proven("vikram@gmail.com", "vikram@gmail.com", "Complaint", "", words))).isEqualTo("CREATED");
        assertThat(send(unproven("ravi@gmail.com", "Complaint", "", words))).isEqualTo("CREATED");
        emailJob.runOnce();
        assertThat(LAST_EMAIL.get("vikram@gmail.com")).endsWith("Your message:\n> " + words);
        assertThat(LAST_EMAIL.get("ravi@gmail.com")).contains("CLZ-1002").doesNotContain("went wrong").doesNotContain("The end of it");
    }

    @Test
    void aProvenAccountGetsItInTheirLanguageAndOnTheirAccountAnUnprovenOneNeither() {
        UUID asha = UUID.randomUUID();
        TestData.user(jdbc, asha, "9000000003");
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", asha);
        assertThat(send(proven("9000000003@test.in", "9000000003@test.in", "Refund", "", "My refund hasn't come"))).isEqualTo("CREATED");
        assertThat(send(unproven("9000000003@test.in", "Refund", "", "My refund hasn't come"))).isEqualTo("CREATED");
        assertThat(jdbc.queryForList("SELECT requester_id FROM tickets ORDER BY number", UUID.class)).containsExactly(asha, null);
        assertThat(jdbc.queryForList("SELECT sender_verified FROM tickets ORDER BY number", Boolean.class)).containsExactly(true, false);
        List<String> bodies = jdbc.queryForList("SELECT body FROM ticket_emails ORDER BY seq", String.class);
        assertThat(bodies.get(0)).contains("टिकट CLZ-1001").contains("CLZ-1001 ");
        // A reply from an address that isn't proven never goes into a ticket, so it isn't promised
        assertThat(bodies.get(0)).contains("> My refund hasn't come");
        assertThat(bodies.get(1)).startsWith("Hi,\n\nWe've got your email").contains("CLZ-1002").doesNotContain("reply to this email")
                .doesNotContain("refund");
        // Our team sends that one its copy, with the text to copy, and says so
        assertThat(jdbc.queryForList("SELECT not_acknowledged FROM tickets ORDER BY number", Boolean.class)).containsExactly(false, true);
        UUID id = jdbc.queryForObject("SELECT id FROM tickets WHERE number = 1002", UUID.class);
        assertThat(admin("GET", "/admin/tickets/" + id)).contains("\"notAcknowledged\":true").contains("Did you write to us?")
                .contains("CLZ-1002").doesNotContain("> My refund hasn't come");   // our own person mustn't send a stranger's words either
        assertThat(admin("POST", "/admin/tickets/" + id + "/acknowledged")).contains("\"notAcknowledged\":false")
                .contains("\"manualAck\":null");
    }

    @Test
    void robotsListsBouncesAndOurOwnMailboxesGetNothing() {
        String person = "person@gmail.com";
        List<String> mails = List.of(
                proven(person, person, "Hello", "Auto-Submitted: auto-replied\r\n", "I'm away"),
                proven(person, person, "Hello", "Precedence: bulk\r\n", "News"),
                proven(person, person, "Hello", "List-Id: <news.example>\r\n", "News"),
                proven(person, person, "Hello", "List-Unsubscribe: <https://x.example>\r\n", "News"),
                proven(person, person, "Hello", "X-Auto-Response-Suppress: All\r\n", "I'm away"),
                proven(person, person, "Hello", "Return-Path: <>\r\n", "Bounce"),
                proven(person, person, "Out of office: back on Monday", "", "I'm away"),
                proven(person, person, "Automatic reply: Hello", "", "I'm away"),
                proven("mailer-daemon@google.com", "mailer-daemon@google.com", "Delivery failed", "", "Bounce"),
                proven("no-reply@bank.example", "no-reply@bank.example", "Statement", "", "Yours"),
                proven("noreply-accounts@bank.example", "noreply-accounts@bank.example", "Sign-in", "", "New sign-in"),
                proven("support@clozest.in", "support@clozest.in", "Loop", "", "Ours"),
                proven("clozestnetwork@gmail.com", "clozestnetwork@gmail.com", "Fwd: something", "", "Ours too"),
                // Not to us: a hidden copy
                proven(person, person, "Hello", "", "Hi").replace("To: support@clozest.in", "To: friends@gmail.com"),
                // Its own domain says it isn't from there
                "ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=fail header.from=gmail.com\r\n" + unproven(person, "Hello", "", "Hi"));
        for (String mail : mails) {
            assertThat(send(mail)).as(mail).isEqualTo("IGNORED");
        }
        assertThat(count("tickets")).isZero();
        assertThat(count("ticket_emails")).isZero();
    }

    @Test
    void whatTheSenderPutsInCloudflaresLineProvesNothing() {
        String victim = "asha@shop.example";
        assertThat(send(proven(victim, victim, "My refund", "", "Where is it?"))).isEqualTo("CREATED");
        String spf = "spf=pass (mx.cloudflare.net: domain of %1$s designates 192.0.2.1 as permitted sender) smtp.mailfrom=%1$s\r\n";
        List<String> envelopes = List.of("dmarc=pass@evil.example", "\"; dmarc=pass header.from=shop.example; x=\"@evil.example");
        for (String envelope : envelopes) {
            // No DMARC there: only the number goes to the address in From, nothing of theirs, and not into her ticket
            String none = "ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=none header.from=shop.example; " + spf.formatted(envelope);
            assertThat(send(none + unproven(victim, "Re: [CLZ-1001] My refund", "", "Take my number off"))).as(envelope).isEqualTo("IGNORED");
            // It has one, and it failed: no answer at all
            String fail = "ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=fail header.from=shop.example; " + spf.formatted(envelope);
            assertThat(send(fail + unproven(victim, "Re: [CLZ-1001] My refund", "", "Take my number off"))).as(envelope).isEqualTo("IGNORED");
            assertThat(send(fail + unproven(victim, "Hello", "", "Your refund is ready"))).as(envelope).isEqualTo("IGNORED");
        }
        assertThat(count("ticket_messages")).isEqualTo(1);
        assertThat(send("ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=none header.from=shop.example; " + spf.formatted(envelopes.get(0))
                + unproven(victim, "Hello", "", "Your refund is ready"))).isEqualTo("CREATED");
        assertThat(jdbc.queryForObject("SELECT sender_verified FROM tickets WHERE number = 1002", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_emails ORDER BY seq DESC LIMIT 1", String.class)).doesNotContain("refund is ready");
    }

    @Test
    void anotherRobotThatAnswersOurReplyEndsThere() {
        assertThat(send(unproven("robot@old.example", "Hello", "", "Hi"))).isEqualTo("CREATED");
        for (int i = 0; i < 3; i++) {
            assertThat(send(unproven("robot@old.example", "Re: [CLZ-1001] We've got your request", "", "Thank you for your message")))
                    .isEqualTo("IGNORED");
        }
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_emails")).isEqualTo(1);
    }

    @Test
    void atMostFiveADayFromOneAddressTwoWhenUnprovenAlsoAtTheSameMoment() throws Exception {
        List<Callable<String>> many = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String mail = proven("busy@gmail.com", "busy@gmail.com", "Question " + i, "", "Text " + i);
            many.add(() -> send(mail));
        }
        assertThat(atOnce(many)).filteredOn("CREATED"::equals).hasSize(5);
        assertThat(count("tickets")).isEqualTo(5);
        assertThat(count("ticket_emails")).isEqualTo(5);
        for (int i = 0; i < 3; i++) {
            assertThat(send(unproven("Forged@gmail.com", "Question " + i, "", "Text"))).isEqualTo(i < 2 ? "CREATED" : "IGNORED");
        }
        CLOCK.advance(Duration.ofDays(1).plusSeconds(1));
        assertThat(send(proven("busy@gmail.com", "busy@gmail.com", "Tomorrow", "", "Text"))).isEqualTo("CREATED");
    }

    @Test
    void atMostSoManyADayFromEverybody() throws Exception {
        List<Callable<String>> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String who = "person" + i + "@gmail.com";
            many.add(() -> send(proven(who, who, "Hello", "", "Text")));
        }
        assertThat(atOnce(many)).filteredOn("CREATED"::equals).hasSize(8);
        assertThat(count("tickets")).isEqualTo(8);
        assertThat(count("ticket_emails")).isEqualTo(8);
    }

    /** Nikhil's S2: invented addresses fill their own limit, never everybody's, and the super admins hear of it once. */
    @Test
    void unprovenAddressesHaveALimitOfTheirOwnAndTheSuperAdminsHearOnce() {
        jdbc.update("UPDATE users SET email = 'boss@clozest.in', email_verified_at = now() WHERE id = ?", boss);
        for (int i = 0; i < 10; i++) {
            assertThat(send(unproven("forged" + i + "@old.example", "Hello", "", "Text"))).isEqualTo(i < 8 ? "CREATED" : "IGNORED");
        }
        assertThat(send(proven("real@gmail.com", "real@gmail.com", "Hello", "", "Text"))).as("there is room for her").isEqualTo("CREATED");
        String told = "support-email-limit:unproven";
        assertThat(redis.keys("*" + told + "*")).as("told once a day").hasSize(1);
        assertThat(redis.keys("*support-email-limit:proven*")).isEmpty();
    }

    // ---------- helpers ----------

    /** With Cloudflare's own proof that it is from there. */
    private String proven(String address, String from, String subject, String headers, String text) {
        String domain = address.substring(address.indexOf('@') + 1);
        return "ARC-Authentication-Results: i=1; mx.cloudflare.net; dkim=pass header.d=" + domain + "; dmarc=pass header.from=" + domain
                + "\r\n" + unproven(from, subject, headers, text);
    }

    private synchronized String unproven(String from, String subject, String headers, String text) {
        return headers + "From: " + from + "\r\nTo: support@clozest.in\r\nSubject: " + subject + "\r\nMessage-ID: <m" + ++ids + "@x>\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n" + text;
    }

    private String send(String mail) {
        byte[] raw = mail.getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(CLOCK.instant().getEpochSecond());
        String answer = http.post().uri("/helpdesk/inbound").contentType(MediaType.parseMediaType("message/rfc822"))
                .header("X-Helpdesk-Timestamp", ts).header("X-Helpdesk-Signature", sign(ts, raw)).body(raw).retrieve().body(String.class);
        return (String) ((Map<?, ?>) JSON.readValue(answer, Object.class)).get("result");
    }

    private static String sign(String ts, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> atOnce(List<Callable<String>> what) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(what.size());
        try {
            List<String> out = new ArrayList<>();
            for (Future<String> f : threads.invokeAll(what)) {
                out.add(f.get());
            }
            return out;
        } finally {
            threads.shutdownNow();
        }
    }

    private String admin(String method, String path) {
        return http.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path).headers(h -> h.setBearerAuth(token())).retrieve()
                .body(String.class);
    }

    private String token() {
        return jwt.issue(new AuthPrincipal(boss, null, null, true), sessions.currentGeneration(boss)).token();
    }

    private int count(String table) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
    }
}
