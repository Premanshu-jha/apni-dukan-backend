package in.apnidukan.helpdesk;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.service.EmailTickets;
import in.apnidukan.helpdesk.service.HelpdeskAccountDeletion;
import in.apnidukan.helpdesk.service.TicketAssigner;
import in.apnidukan.helpdesk.service.TicketEmailJob;
import in.apnidukan.helpdesk.service.TicketService;
import in.apnidukan.helpdesk.service.WhatsAppInbox;
import in.apnidukan.helpdesk.service.WhatsAppSendJob;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static in.apnidukan.support.CapturingSenders.EMAILS_SENT;
import static in.apnidukan.support.CapturingSenders.LAST_EMAIL;
import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Support tickets against real Postgres and Redis: support people on the Team page (and what they may not see),
 * tickets from the apps and from signed support emails, who gets each one, replies by email that come back into the
 * same ticket, the super admins' views, people leaving support, and an account's deletion. Scenario numbers refer to
 * the "Support tickets" section of the admin website's docs/scenarios.md.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, HelpdeskIntegrationTest.Fakes.class})
class HelpdeskIntegrationTest {

    static final Instant NOW = Instant.parse("2026-11-12T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String SECRET = "test-helpdesk-secret-0123456789-abcdef";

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
        registry.add("app.helpdesk.new-per-hour", () -> 3);
        // Off here: only replies come in by email. EmailToSupportIntegrationTest has the tickets that emails make
        registry.add("app.helpdesk.email-tickets-per-day", () -> 0);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired TicketEmailJob emailJob;
    @Autowired TicketStore ticketStore;
    @Autowired HelpdeskAccountDeletion deletion;
    @Autowired TicketService ticketService;
    @Autowired TicketAssigner assigner;
    @Autowired org.springframework.transaction.support.TransactionOperations transactions;

    RestClient http;
    UUID boss;
    UUID customer;

    @BeforeEach
    void setUp() {
        String base = "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1";
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory()).baseUrl(base)
                .build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        EMAILS_SENT.clear();
        CapturingSenders.emailDown = false;
        CLOCK.set(NOW);
        jdbc.execute("ALTER TABLE tickets ALTER COLUMN number RESTART WITH 1001");   // CLZ-1001 in every test
        boss = person("9000000001");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem' WHERE id = ?", boss);
        customer = person("9000000003");
        jdbc.update("UPDATE users SET name = 'Asha Rao' WHERE id = ?", customer);
    }

    // ---------------- support people ----------------

    @Test
    void aSupportPersonIsAddedWithoutPincodesAndSeesOnlyTickets() {
        Reply added = post("/admin/team", member("9800000001", "neha@example.com", "Neha", "SUPPORT",
                List.of("500084")), boss);
        assertThat(added.status()).as(added.text()).isEqualTo(201);
        assertThat(field(added.body(), "designation")).isEqualTo("SUPPORT");
        assertThat(field(added.body(), "pincodes")).isEqualTo(List.of());   // pincodes sent anyway are dropped
        assertThat(field(added.body(), "openTickets")).isEqualTo(0);
        UUID neha = userId(added);

        assertThat(field(get("/admin/me", neha).body(), "designation")).isEqualTo("SUPPORT");
        assertThat(get("/admin/tickets", neha).status()).isEqualTo(200);
        // Not the businesses, the dashboard, the team or test mode
        assertThat(get("/admin/shops?type=SALON&group=LIVE", neha).status()).isEqualTo(404);
        assertThat(get("/admin/dashboard", neha).status()).isEqualTo(404);
        assertThat(get("/admin/team", neha).status()).isEqualTo(403);
        assertThat(get("/admin/tickets/stats", neha).status()).isEqualTo(403);
        assertThat(get("/admin/tickets?view=UNASSIGNED", neha).status()).isEqualTo(403);
    }

    @Test
    void aFieldAgentAndACustomerCantSeeTickets() {
        Reply agent = post("/admin/team", member("9800000002", "ravi@example.com", "Ravi", "FIELD_AGENT",
                List.of("500084")), boss);
        assertThat(agent.status()).as(agent.text()).isEqualTo(201);
        assertThat(get("/admin/tickets", userId(agent)).status()).isEqualTo(404);
        assertThat(get("/admin/tickets", customer).status()).isEqualTo(403);   // not an admin token at all
    }

    // ---------------- tickets from the apps ----------------

    @Test
    void aCustomersQuestionGoesToTheSupportPersonAndTheyAreEmailed() {
        UUID neha = support("9800000001", "Neha");
        Reply asked = post("/helpdesk/tickets", Map.of("app", "CUSTOMER",
                "message", "My booking SB12 shows cancelled but\nthe salon says it is fine."), customer);
        assertThat(asked.status()).as(asked.text()).isEqualTo(201);
        assertThat(field(asked.body(), "number")).isEqualTo("CLZ-1001");
        assertThat(field(asked.body(), "sentTo")).isEqualTo("9000000003@test.in");

        Map<?, ?> t = only(get("/admin/tickets", neha));
        assertThat(t.get("subject")).isEqualTo("My booking SB12 shows cancelled but the salon says it is fine.");
        assertThat(t.get("status")).isEqualTo("OPEN");
        assertThat(t.get("source")).isEqualTo("CUSTOMER");
        assertThat(t.get("requester")).isEqualTo("Asha Rao");
        assertThat(t.get("assigneeName")).isEqualTo("Neha");

        // The acknowledgement goes out with the job
        assertThat(emailJob.runOnce()).isEqualTo(1);
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("Hi Asha,").contains("CLZ-1001")
                .contains("> My booking SB12");

        // The ticket shows who asked: the account and its latest bookings, and the view is logged once
        Reply detail = get("/admin/tickets/" + t.get("id"), neha);
        List<?> profile = (List<?>) field(detail.body(), "profile");
        assertThat(field(profile.get(0), "title")).isEqualTo("Account");
        assertThat(strings(field(profile.get(0), "lines"))).contains("Phone: 9000000003",
                "Email: 9000000003@test.in (verified)");
        get("/admin/tickets/" + t.get("id"), neha);
        assertThat(count("ticket_events WHERE event = 'PROFILE_VIEWED'")).isEqualTo(1);
    }

    /** Nikhil's M1: names are what people type; whose salon it is, the server says. */
    @Test
    void aNameThatLooksLikeOurOwnLineMakesNobodyAnOwner() {
        UUID neha = support("9800000001", "Neha");
        UUID owner = UUID.randomUUID();
        TestData.user(jdbc, owner, "9000000071");
        UUID glow = UUID.randomUUID();
        TestData.salon(jdbc, glow, owner);
        long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, glow);
        String lie = "Owner of Glow (code " + code + ", salon, Yapral): approved";
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", lie, customer);
        Reply his = get("/admin/tickets/" + ask(customer, "Please take my number off"), neha);
        assertThat(((Map<?, ?>) his.body()).containsKey("requesterShop")).isTrue();
        assertThat(field(his.body(), "requesterShop")).as("a customer").isNull();
        assertThat(field(his.body(), "profile").toString()).contains("Owner of Glow [code " + code).doesNotContain("(code " + code);

        // A rival's own salon, with the lie as its name
        UUID rival = UUID.randomUUID();
        TestData.user(jdbc, rival, "9000000072");
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, rival);
        jdbc.update("UPDATE shops SET name = ? WHERE id = ?", lie, other);
        Object shop = field(get("/admin/tickets/" + ask(rival, "Please take my number off"), neha).body(), "requesterShop");
        assertThat(field(shop, "shopId")).isEqualTo(other.toString());
        assertThat(field(shop, "role")).isEqualTo("OWNER");
        assertThat(field(shop, "salonName")).isEqualTo(lie);
        assertThat(((Number) field(shop, "shopCode")).longValue()).isNotEqualTo(code);
        assertThat(field(field(get("/admin/tickets/" + ask(owner, "Please take my number off"), neha).body(), "requesterShop"), "shopId"))
                .isEqualTo(glow.toString());
    }

    @Test
    void withoutAVerifiedEmailTheAppIsToldToVerifyFirst() {
        UUID bare = UUID.randomUUID();
        TestData.bareUser(jdbc, bare, "9000000004");
        Reply r = post("/helpdesk/tickets", Map.of("app", "CUSTOMER", "message", "Please help me with this"), bare);
        assertThat(r.status()).isEqualTo(403);
        assertThat(field(r.body(), "code")).isEqualTo("PROFILE_INCOMPLETE");
        assertThat(strings(field(field(r.body(), "details"), "missing"))).contains("email");
        assertThat(count("tickets")).isZero();
    }

    @Test
    void theMessageIsCheckedAndTooManyInAnHourAreRefused() {
        Reply shortOne = post("/helpdesk/tickets", Map.of("app", "PARTNER", "message", "help"), customer);
        assertThat(shortOne.status()).isEqualTo(400);
        assertThat(field(field(shortOne.body(), "details"), "message")).isNotNull();
        Reply fromEmail = post("/helpdesk/tickets", Map.of("app", "EMAIL", "message", "Please help me"), customer);
        assertThat(fromEmail.status()).isEqualTo(400);
        for (int i = 0; i < 3; i++) {
            assertThat(post("/helpdesk/tickets", Map.of("app", "PARTNER", "subject", "Payout " + i,
                    "message", "Where is my payout number " + i), customer).status()).isEqualTo(201);
        }
        Reply fourth = post("/helpdesk/tickets", Map.of("app", "PARTNER", "message", "And one more question"),
                customer);
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(field(fourth.body(), "code")).isEqualTo("TOO_MANY_TICKETS");
        CLOCK.set(NOW.plusSeconds(3601));
        assertThat(post("/helpdesk/tickets", Map.of("app", "PARTNER", "message", "And one more question"),
                customer).status()).isEqualTo(201);
    }

    @Test
    void withNobodyInSupportTicketsWaitInUnassignedUntilSomeoneJoins() {
        ask(customer, "First question about my booking");
        ask(customer, "Second question about my account");
        Reply unassigned = get("/admin/tickets?view=UNASSIGNED", boss);
        assertThat((List<?>) unassigned.body()).hasSize(2);
        assertThat(field(get("/admin/tickets/counts", boss).body(), "unassigned")).isEqualTo(2);

        UUID neha = support("9800000001", "Neha");
        assertThat((List<?>) get("/admin/tickets", neha).body()).hasSize(2);
        assertThat((List<?>) get("/admin/tickets?view=UNASSIGNED", boss).body()).isEmpty();
    }

    @Test
    void eachTicketGoesToWhoeverHasFewestOpen() {
        UUID neha = support("9800000001", "Neha");
        ask(customer, "Question one about bookings");
        UUID ravi = support("9800000002", "Ravi");   // joins with 0: the next ones go to him first
        ask(customer, "Question two about bookings");
        ask(customer, "Question three about bookings");
        // The 2nd went to Ravi (0 against Neha's 1); the 3rd to either (1 each)
        assertThat(open(ravi)).isBetween(1L, 2L);
        assertThat(open(neha) + open(ravi)).isEqualTo(3);
        // The 4th goes to the one with fewer (Neha: 1 or 2, Ravi: 2 or 1): they end even
        CLOCK.set(NOW.plusSeconds(7200));   // past the hourly limit's window
        ask(customer, "Question four about bookings");
        assertThat(open(neha)).isEqualTo(2);
        assertThat(open(ravi)).isEqualTo(2);
    }

    @Test
    void ticketsArrivingTogetherAreSpreadEvenly() throws Exception {
        UUID neha = support("9800000001", "Neha");
        UUID ravi = support("9800000002", "Ravi");
        UUID[] askers = new UUID[6];
        for (int i = 0; i < askers.length; i++) {
            askers[i] = person("90000001" + (10 + i));
        }
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Integer>> all = new java.util.ArrayList<>();
        for (UUID a : askers) {
            all.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return post("/helpdesk/tickets", Map.of("app", "CUSTOMER", "message", "A question at the same time"),
                        a).status();
            }));
        }
        start.countDown();
        for (CompletableFuture<Integer> f : all) {
            assertThat(f.get(20, TimeUnit.SECONDS)).isEqualTo(201);
        }
        assertThat(open(neha)).isEqualTo(3);
        assertThat(open(ravi)).isEqualTo(3);
    }

    // ---------------- replies ----------------

    @Test
    void theSupportPersonRepliesAndResolvesAndTheCustomerIsEmailedEachTime() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "My offer was not applied to my booking");
        emailJob.runOnce();
        Reply detail = get("/admin/tickets/" + id, neha);
        long seen = ((Number) field(detail.body(), "lastIncomingSeq")).longValue();

        Reply replied = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen,
                "body", "We have refunded the difference."), neha);
        assertThat(replied.status()).as(replied.text()).isEqualTo(200);
        assertThat(field(field(replied.body(), "ticket"), "status")).isEqualTo("WAITING");
        assertThat(field(replied.body(), "emailsWaiting")).isEqualTo(1);
        assertThat(emailJob.runOnce()).isEqualTo(1);
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("We have refunded the difference.")
                .contains("Reply to this email").contains("Neha, Clozest Support");

        Reply resolved = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen,
                "body", "Closing this one.", "resolve", true), neha);
        assertThat(field(field(resolved.body(), "ticket"), "status")).isEqualTo("RESOLVED");
        emailJob.runOnce();
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("marked ticket CLZ-1001 as resolved");
        assertThat((List<?>) get("/admin/tickets?view=RESOLVED", neha).body()).hasSize(1);
    }

    @Test
    void ourEmailsAreInTheLanguageOfTheirAccountWithTheTicketNumberAndTheReplyAsTyped() {
        UUID neha = support("9800000001", "Neha Singh");
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", customer);
        String id = ask(customer, "My offer was not applied\nto my booking");
        assertThat(emailJob.runOnce()).isEqualTo(1);
        Map<String, Object> ack = ticketEmail(id, false);
        // The number exactly as in English (an answer finds the ticket by it); the words in Hindi
        assertThat(ack.get("subject")).isEqualTo("[CLZ-1001] हमें आपकी रिक्वेस्ट मिल गई है");
        assertThat(ack.get("body")).isEqualTo("नमस्ते Asha,\n\n"
                + "Clozest सपोर्ट को आपकी रिक्वेस्ट मिल गई है और हमने टिकट CLZ-1001 बना दिया है। हमारी सपोर्ट टीम "
                + "जितनी जल्दी हो सके आपको जवाब देगी, आमतौर पर एक कामकाजी दिन के अंदर।\n\n"
                + "आपका मैसेज:\n> My offer was not applied\n> to my booking\n\n"
                + "कुछ और जोड़ना हो (फ़ोटो या स्क्रीनशॉट भी), तो बस इस ईमेल का जवाब दें (सब्जेक्ट में CLZ-1001 "
                + "रहने दें)।\n\nClozest सपोर्ट");

        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        Reply replied = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen,
                "body", "We have refunded the difference.", "resolve", true), neha);
        assertThat(replied.status()).as(replied.text()).isEqualTo(200);
        emailJob.runOnce();
        Map<String, Object> reply = ticketEmail(id, true);
        assertThat(reply.get("subject")).asString().startsWith("Re: [CLZ-1001] ");
        // The support person's words and the quoted message exactly as written
        assertThat(reply.get("body")).isEqualTo("नमस्ते Asha,\n\nWe have refunded the difference.\n\n"
                + "हमने टिकट CLZ-1001 को हल हुआ मार्क कर दिया है। अगर अब भी मदद चाहिए, तो बस इस ईमेल का जवाब दें, "
                + "यह फिर से खुल जाएगा।\n\nNeha, Clozest सपोर्ट\n\nआपने लिखा था:\n"
                + "> My offer was not applied\n> to my booking");
        // A reply to it comes back to the same ticket
        assertThat(inbound(email("9000000003@test.in", "Asha", "Re: [CLZ-1001]", "Thanks!",
                "<hi1@mail.test>")).body()).isEqualTo(Map.of("result", "ADDED"));

        // Someone with no account (they only emailed): English, as before
        String emailed = emailTicket("vikram@gmail.com", "Vikram S", "(no subject)", "Can you list my salon?");
        emailJob.runOnce();
        assertThat(ticketEmail(emailed, false).get("subject")).isEqualTo("[CLZ-1002] We've got your request");
        assertThat(ticketEmail(emailed, false).get("body")).asString()
                .startsWith("Hi Vikram,\n\nWe've got your request to Clozest support and created ticket CLZ-1002.")
                .endsWith("in the subject).\n\nClozest Support");
        long seenTheirs = ((Number) field(get("/admin/tickets/" + emailed, neha).body(), "lastIncomingSeq"))
                .longValue();
        assertThat(post("/admin/tickets/" + emailed + "/reply", Map.of("seenSeq", seenTheirs, "body", "Yes."), neha)
                .status()).isEqualTo(200);
        emailJob.runOnce();
        assertThat(ticketEmail(emailed, true).get("subject")).isEqualTo("Re: [CLZ-1002] Your request");
        assertThat(ticketEmail(emailed, true).get("body")).asString()
                .contains("Reply to this email if you have anything to add.\n\nNeha, Clozest Support");

        // Back to no language: English for her too
        jdbc.update("UPDATE users SET language = NULL WHERE id = ?", customer);
        String again = ask(customer, "Another question");
        emailJob.runOnce();
        assertThat(ticketEmail(again, false).get("subject")).isEqualTo("[CLZ-1003] We've got your request");
        assertThat(ticketEmail(again, false).get("body")).asString().startsWith("Hi Asha,\n\n");
    }

    /** A ticket's acknowledgement (its only email not starting "Re:") or its one reply: subject and body. */
    private Map<String, Object> ticketEmail(String ticketId, boolean reply) {
        return jdbc.queryForMap("SELECT subject, body FROM ticket_emails WHERE ticket_id = ?::uuid AND (subject LIKE "
                + "'Re:%') = ?", ticketId, reply);
    }

    @Test
    void aReplyWrittenBeforeTheirNewMessageIsRefused() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Where is my refund for the booking?");
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        assertThat(inbound(email("9000000003@test.in", "Asha", "Re: [CLZ-1001] We've got your request",
                "It's booking SB99.\n\nOn Thu, 12 Nov 2026 at 12:00, Clozest Support <support@clozest.in> wrote:\n"
                        + "> We've got your request", "<r1@mail.test>")).body()).isEqualTo(Map.of("result", "ADDED"));
        Reply stale = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Done"), neha);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(field(stale.body(), "code")).isEqualTo("NEW_MESSAGE");
        List<?> messages = (List<?>) field(get("/admin/tickets/" + id, neha).body(), "messages");
        assertThat(field(messages.get(1), "body")).isEqualTo("It's booking SB99.");   // the quoted part is cut
    }

    @Test
    void aSupportPersonCantOpenOrAnswerAnotherOnesTicket() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question for whoever has it");
        UUID ravi = support("9800000002", "Ravi");
        assertThat(get("/admin/tickets/" + id, ravi).status()).isEqualTo(404);
        Reply detail = get("/admin/tickets/" + id, boss);
        long version = ((Number) field(detail.body(), "version")).longValue();
        Reply moved = post("/admin/tickets/" + id + "/assign", Map.of("version", version, "assigneeId", ravi), boss);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(field(field(moved.body(), "ticket"), "assigneeName")).isEqualTo("Ravi");
        Reply late = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999, "body", "Hello"), neha);
        assertThat(late.status()).isEqualTo(409);
        assertThat(field(late.body(), "code")).isEqualTo("NOT_YOURS");
        Reply stale = post("/admin/tickets/" + id + "/assign", Map.of("version", version, "assigneeId", neha), boss);
        assertThat(field(stale.body(), "code")).isEqualTo("TICKET_CHANGED");
        UUID agent = userId(post("/admin/team", member("9800000003", "ravi2@example.com", "Agent", "FIELD_AGENT",
                List.of("500084")), boss));
        long now = ((Number) field(get("/admin/tickets/" + id, boss).body(), "version")).longValue();
        assertThat(field(post("/admin/tickets/" + id + "/assign", Map.of("version", now, "assigneeId", agent), boss)
                .body(), "code")).isEqualTo("NOT_SUPPORT");
    }

    @Test
    void aFailingEmailIsTriedAgainThenShownAsFailed() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question while email is down");
        CapturingSenders.emailDown = true;
        assertThat(emailJob.runOnce()).isZero();
        for (int minutes : new int[] {1, 6, 21}) {
            CLOCK.set(NOW.plusSeconds(minutes * 60L + 1));
            emailJob.runOnce();
        }
        Reply detail = get("/admin/tickets/" + id, boss);
        assertThat(field(detail.body(), "emailsFailed")).isEqualTo(1);
        assertThat(field(detail.body(), "emailsWaiting")).isEqualTo(0);
        assertThat(count("ticket_events WHERE event = 'EMAIL_FAILED'")).isEqualTo(1);
    }

    @Test
    void oneRoundSendsEveryEmailDueAndLeavesNoneClaimed() {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with many emails behind it"));
        for (int i = 0; i < 7; i++) {   // queued at the same moment: equal next tries, as an acknowledgement and a reply
            ticketStore.queueEmail(ticket, "many" + i + "@test.in", "Subject " + i, "Body " + i, CLOCK.instant());
        }
        assertThat(emailJob.runOnce()).as(this::queuedEmails).isEqualTo(8);
        for (int i = 0; i < 7; i++) {
            assertThat(LAST_EMAIL.get("many" + i + "@test.in")).as(this::queuedEmails).isEqualTo("Body " + i);
        }
        assertThat(count("ticket_emails WHERE status <> 'SENT' OR claimed_until IS NOT NULL")).as(this::queuedEmails)
                .isZero();
    }

    @Test
    void aClaimTakesNoMoreThanItsLimit() {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with many emails behind it"));
        for (int i = 0; i < 5; i++) {
            ticketStore.queueEmail(ticket, "limit" + i + "@test.in", "Subject", "Body", CLOCK.instant());
        }
        assertThat(ticketStore.claimDue(CLOCK.instant(), Duration.ofMinutes(2), 2, TicketEmailJob.MAX_ATTEMPTS))
                .hasSize(2);
        assertThat(count("ticket_emails WHERE claimed_until IS NOT NULL")).as(this::queuedEmails).isEqualTo(2);
        assertThat(count("ticket_emails WHERE attempts > 0")).isEqualTo(2);
    }

    @Test
    void aClaimRunsOutByRealTimeWhateverTheAppsClockSays() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question whose email was claimed");
        // This test's clock is in November; the database's is today. A copy that died mid-send left its claim:
        jdbc.update("UPDATE ticket_emails SET claimed_until = now() + interval '1 minute', attempts = 1");
        assertThat(emailJob.runOnce()).as(this::queuedEmails).isZero();   // still running by real time: left alone
        jdbc.update("UPDATE ticket_emails SET claimed_until = now() - interval '1 second'");
        assertThat(emailJob.runOnce()).as(this::queuedEmails).isEqualTo(1);   // ran out by real time: sent
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("CLZ-1001");
        assertThat(field(get("/admin/tickets/" + id, boss).body(), "emailsWaiting")).isEqualTo(0);
    }

    @Test
    void aDatabaseErrorOnOneEmailStillSendsTheOthers() {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with three emails behind it"));
        jdbc.update("DELETE FROM ticket_emails");
        for (String to : List.of("one@test.in", "two@test.in", "three@test.in")) {
            ticketStore.queueEmail(ticket, to, "Subject", "Body to " + to, CLOCK.instant());
        }
        // Recording the second one as sent fails in the database (it was sent; its claim stays, so it isn't resent now)
        jdbc.execute("CREATE FUNCTION test_fail_second_email() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.status = 'SENT' AND NEW.to_address = 'two@test.in' THEN RAISE EXCEPTION 'injected'; END IF; "
                + "RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER test_fail_second_email BEFORE UPDATE ON ticket_emails FOR EACH ROW "
                + "EXECUTE FUNCTION test_fail_second_email()");
        try {
            assertThat(emailJob.runOnce()).as(this::queuedEmails).isEqualTo(2);
        } finally {
            jdbc.execute("DROP TRIGGER test_fail_second_email ON ticket_emails");
            jdbc.execute("DROP FUNCTION test_fail_second_email()");
        }
        assertThat(LAST_EMAIL).as(this::queuedEmails).containsKeys("one@test.in", "two@test.in", "three@test.in");
        assertThat(jdbc.queryForList("SELECT to_address, status, claimed_until IS NOT NULL AS claimed FROM ticket_emails "
                + "ORDER BY seq")).as(this::queuedEmails).containsExactly(
                        Map.of("to_address", "one@test.in", "status", "SENT", "claimed", false),
                        Map.of("to_address", "two@test.in", "status", "PENDING", "claimed", true),
                        Map.of("to_address", "three@test.in", "status", "SENT", "claimed", false));
    }

    @Test
    void emailsDueTogetherAreClaimedInTheOrderQueued() {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with many emails behind it"));
        for (int i = 0; i < 5; i++) {   // the same moment as the acknowledgement: only the order queued tells them apart
            ticketStore.queueEmail(ticket, "order" + i + "@test.in", "Subject", "Body", CLOCK.instant());
        }
        List<String> order = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            List<TicketStore.Outgoing> one = ticketStore.claimDue(CLOCK.instant(), Duration.ofMinutes(2), 1,
                    TicketEmailJob.MAX_ATTEMPTS);
            assertThat(one).as(this::queuedEmails).hasSize(1);
            order.add(one.get(0).to());
        }
        assertThat(order).containsExactly("9000000003@test.in", "order0@test.in", "order1@test.in", "order2@test.in",
                "order3@test.in", "order4@test.in");
    }

    @Test
    void twoClaimersAtOnceGetDifferentEmails() throws Exception {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with ten emails behind it"));
        jdbc.update("DELETE FROM ticket_emails");
        for (int i = 0; i < 10; i++) {
            ticketStore.queueEmail(ticket, "both" + i + "@test.in", "Subject", "Body", CLOCK.instant());
        }
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<List<UUID>> claimer = () -> {
                together.await();
                return ticketStore.claimDue(CLOCK.instant(), Duration.ofMinutes(2), 3, TicketEmailJob.MAX_ATTEMPTS)
                        .stream().map(TicketStore.Outgoing::id).toList();
            };
            java.util.concurrent.Future<List<UUID>> a = two.submit(claimer);
            java.util.concurrent.Future<List<UUID>> b = two.submit(claimer);
            List<UUID> first = a.get(20, java.util.concurrent.TimeUnit.SECONDS);
            List<UUID> second = b.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(first).as(this::queuedEmails).hasSizeLessThanOrEqualTo(3).doesNotContainAnyElementsOf(second);
            assertThat(second).as(this::queuedEmails).hasSizeLessThanOrEqualTo(3);
            long claimed = first.size() + second.size();
            assertThat(claimed).as(this::queuedEmails).isEqualTo(6);   // SKIP LOCKED: neither waits, each gets 3 of 10
            assertThat(count("ticket_emails WHERE claimed_until IS NOT NULL")).as(this::queuedEmails).isEqualTo(claimed);
            assertThat(count("ticket_emails WHERE attempts = 1")).as(this::queuedEmails).isEqualTo(claimed);
            assertThat(count("ticket_emails WHERE attempts > 1")).isZero();
        } finally {
            two.shutdownNow();
        }
    }

    @Test
    void anEmailThatKeptStoppingTheSenderIsGivenUpAndShownAsFailed() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question whose email kept stopping the sender");
        // Claimed as often as allowed, each claim cut off without an outcome, the last one run out by real time
        jdbc.update("UPDATE ticket_emails SET attempts = ?, claimed_until = clock_timestamp() - interval '1 second'",
                TicketEmailJob.MAX_ATTEMPTS);
        assertThat(emailJob.runOnce()).as(this::queuedEmails).isZero();
        assertThat(LAST_EMAIL).doesNotContainKey("9000000003@test.in");
        assertThat(count("ticket_emails WHERE status = 'FAILED' AND claimed_until IS NULL")).isEqualTo(1);
        assertThat(count("ticket_events WHERE event = 'EMAIL_FAILED'")).isEqualTo(1);
        Reply detail = get("/admin/tickets/" + id, boss);
        assertThat(field(detail.body(), "emailsFailed")).isEqualTo(1);
        assertThat(field(detail.body(), "emailsWaiting")).isEqualTo(0);
        assertThat(emailJob.runOnce()).isZero();
        assertThat(count("ticket_events WHERE event = 'EMAIL_FAILED'")).isEqualTo(1);   // noted once
    }

    @Test
    void anEmailOneClaimShortOfTheCapIsStillSent() {
        support("9800000001", "Neha");
        ask(customer, "Question whose email was cut off before");
        jdbc.update("UPDATE ticket_emails SET attempts = ?, claimed_until = clock_timestamp() - interval '1 second'",
                TicketEmailJob.MAX_ATTEMPTS - 1);
        assertThat(emailJob.runOnce()).as(this::queuedEmails).isEqualTo(1);
        assertThat(count("ticket_emails WHERE status = 'SENT'")).isEqualTo(1);
    }

    // ---------------- WhatsApp claims (the store itself; WhatsApp being on doesn't matter here) ----------------

    @Autowired in.apnidukan.helpdesk.repo.WhatsAppStore whatsAppStore;
    @Autowired javax.sql.DataSource dataSource;

    @Test
    void aWhatsAppSendClaimTakesNoMoreThanItsLimitAndRunsOutByDatabaseTime() {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with WhatsApp replies behind it"));
        for (int i = 0; i < 5; i++) {   // different numbers: each is first in line for its number
            whatsAppStore.queue(ticket, null, "9198480123" + (10 + i), "REPLY", "Hello " + i, null, "en", "CLZ-1001",
                    "PENDING", CLOCK.instant());
        }
        assertThat(whatsAppStore.claimDue(CLOCK.instant(), Duration.ofMinutes(2), 2, WhatsAppSendJob.MAX_ATTEMPTS)).hasSize(2);
        assertThat(count("ticket_whatsapp WHERE claimed_until IS NOT NULL")).isEqualTo(2);
        assertThat(count("ticket_whatsapp WHERE attempts = 1")).isEqualTo(2);
        // A claim still running by the database's clock is left alone, whatever this test's (November) clock says
        jdbc.update("UPDATE ticket_whatsapp SET claimed_until = clock_timestamp() + interval '1 minute'");
        assertThat(whatsAppStore.claimDue(CLOCK.instant(), Duration.ofMinutes(2), 5, WhatsAppSendJob.MAX_ATTEMPTS)).isEmpty();
        jdbc.update("UPDATE ticket_whatsapp SET claimed_until = clock_timestamp() - interval '1 second'");
        assertThat(whatsAppStore.claimDue(CLOCK.instant(), Duration.ofMinutes(2), 5, WhatsAppSendJob.MAX_ATTEMPTS)).hasSize(5);
    }

    @Test
    void twoWhatsAppSendClaimersAtOnceGetDifferentMessages() throws Exception {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with ten WhatsApp replies behind it"));
        for (int i = 0; i < 10; i++) {   // different numbers: each is first in line for its number
            whatsAppStore.queue(ticket, null, "9198480123" + (10 + i), "REPLY", "Hello " + i, null, "en", "CLZ-1001",
                    "PENDING", CLOCK.instant());
        }
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<List<UUID>> claimer = () -> {
                together.await();
                List<in.apnidukan.helpdesk.repo.WhatsAppStore.Outgoing> got = transactions.execute(s -> whatsAppStore
                        .claimDue(CLOCK.instant(), Duration.ofMinutes(2), 3, WhatsAppSendJob.MAX_ATTEMPTS));
                return got == null ? List.of() : got.stream()
                        .map(in.apnidukan.helpdesk.repo.WhatsAppStore.Outgoing::id).toList();
            };
            java.util.concurrent.Future<List<UUID>> a = two.submit(claimer);
            java.util.concurrent.Future<List<UUID>> b = two.submit(claimer);
            List<UUID> first = a.get(20, java.util.concurrent.TimeUnit.SECONDS);
            List<UUID> second = b.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(first).hasSizeLessThanOrEqualTo(3).doesNotContainAnyElementsOf(second);
            assertThat(second).hasSizeLessThanOrEqualTo(3);
            long claimed = first.size() + second.size();
            assertThat(claimed).isEqualTo(6);   // SKIP LOCKED: neither waits, each gets 3 of 10
            assertThat(count("ticket_whatsapp WHERE claimed_until IS NOT NULL")).isEqualTo(claimed);
            assertThat(count("ticket_whatsapp WHERE attempts = 1")).isEqualTo(claimed);
            assertThat(count("ticket_whatsapp WHERE attempts > 1")).isZero();
        } finally {
            two.shutdownNow();
        }
    }

    @Test
    void aWhatsAppSendAtTheCapIsNotClaimedAndHoldsBackItsNumbersNext() {
        support("9800000001", "Neha");
        UUID ticket = UUID.fromString(ask(customer, "Question with two WhatsApp replies behind it"));
        UUID first = whatsAppStore.queue(ticket, null, "919848012310", "REPLY", "First", null, "en", "CLZ-1001",
                "PENDING", CLOCK.instant());
        whatsAppStore.queue(ticket, null, "919848012310", "REPLY", "Second", null, "en", "CLZ-1001", "PENDING",
                CLOCK.instant());
        jdbc.update("UPDATE ticket_whatsapp SET attempts = ? WHERE id = ?", WhatsAppSendJob.MAX_ATTEMPTS, first);
        // Neither goes: the first is at the cap, and the second waits behind it (the number's order is kept)
        assertThat(claimSends(5)).isEmpty();
        List<UUID> gaveUp = whatsAppStore.giveUpSends(WhatsAppSendJob.MAX_ATTEMPTS).stream()
                .map(in.apnidukan.helpdesk.repo.WhatsAppStore.GivenUp::id).toList();
        assertThat(gaveUp).containsExactly(first);
        List<String> next = claimSends(5).stream().map(in.apnidukan.helpdesk.repo.WhatsAppStore.Outgoing::body)
                .toList();
        assertThat(next).containsExactly("Second");
    }

    /** WhatsApp sends claimed as the job does (in a transaction). */
    private List<in.apnidukan.helpdesk.repo.WhatsAppStore.Outgoing> claimSends(int limit) {
        List<in.apnidukan.helpdesk.repo.WhatsAppStore.Outgoing> got = transactions.execute(s -> whatsAppStore
                .claimDue(CLOCK.instant(), Duration.ofMinutes(2), limit, WhatsAppSendJob.MAX_ATTEMPTS));
        return got == null ? List.of() : got;
    }

    @Test
    void anInboxEventAtTheCapIsGivenUpAndKeptForASuperAdmin() {
        inboxEvent("wamid.s1", "sender-s", 0);
        jdbc.update("UPDATE whatsapp_inbox SET attempts = ?, claimed_until = clock_timestamp() - interval '1 second', "
                + "payload = '{\"x\":1}'", WhatsAppInbox.MAX_ATTEMPTS);
        assertThat(claimInbox(5)).isEmpty();   // at the cap: never claimed again
        Integer gaveUp = transactions.execute(s -> whatsAppStore.inboxGiveUp(WhatsAppInbox.MAX_ATTEMPTS,
                CLOCK.instant()));
        assertThat(gaveUp).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status || ' ' || payload FROM whatsapp_inbox", String.class))
                .isEqualTo("FAILED {\"x\":1}");   // kept with its payload
        assertThat(whatsAppStore.inboxFailedCount()).isEqualTo(1);
        assertThat(whatsAppStore.requeueFailed(CLOCK.instant())).isEqualTo(1);   // a super admin queues it again
        assertThat(claimInbox(5)).containsExactly("wamid.s1");   // its count started again
    }

    private void inboxEvent(String id, String sender, int second) {
        whatsAppStore.receive(List.of(new in.apnidukan.helpdesk.repo.WhatsAppStore.InboxEvent(id, "MESSAGE", sender,
                NOW.plusSeconds(second), "{}")), CLOCK.instant());
    }

    private List<String> claimInbox(int limit) {
        List<in.apnidukan.helpdesk.repo.WhatsAppStore.Claimed> claimed = transactions.execute(
                s -> whatsAppStore.claim(CLOCK.instant(), Duration.ofMinutes(3), limit, WhatsAppInbox.MAX_ATTEMPTS));
        return claimed == null ? List.of() : claimed.stream().map(in.apnidukan.helpdesk.repo.WhatsAppStore.Claimed::id)
                .toList();
    }

    @Test
    void anInboxClaimTakesOnePerSenderUpToItsLimit() {
        inboxEvent("wamid.a1", "sender-a", 0);
        inboxEvent("wamid.a2", "sender-a", 1);
        inboxEvent("wamid.b1", "sender-b", 0);
        inboxEvent("wamid.c1", "sender-c", 0);
        List<String> first = claimInbox(2);
        assertThat(first).hasSize(2).doesNotHaveDuplicates();
        assertThat(count("whatsapp_inbox WHERE claimed_until IS NOT NULL")).isEqualTo(2);
        List<String> second = claimInbox(10);   // the third sender only: the other two are being handled
        assertThat(second).hasSize(1).doesNotContainAnyElementsOf(first);
        assertThat(first).doesNotContain("wamid.a2");
        assertThat(second).doesNotContain("wamid.a2");
    }

    @Test
    void anInboxSendersBlockLiftsByDatabaseTime() {
        inboxEvent("wamid.a1", "sender-a", 0);
        inboxEvent("wamid.a2", "sender-a", 1);
        assertThat(claimInbox(5)).containsExactly("wamid.a1");
        assertThat(claimInbox(5)).isEmpty();   // a1 is being handled: the sender's next waits
        jdbc.update("UPDATE whatsapp_inbox SET claimed_until = clock_timestamp() - interval '1 second' "
                + "WHERE id = 'wamid.a1'");
        assertThat(claimInbox(5)).containsExactly("wamid.a1");   // its claim ran out by real time: taken again first
        whatsAppStore.inboxDone("wamid.a1", CLOCK.instant());
        assertThat(claimInbox(5)).containsExactly("wamid.a2");
    }

    @Test
    void anInboxEventMarkedDoneWhileTheClaimWaitedForItIsNotTakenAgain() throws Exception {
        inboxEvent("wamid.x1", "sender-x", 0);
        java.util.concurrent.ExecutorService one = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (java.sql.Connection worker = dataSource.getConnection()) {
            worker.setAutoCommit(false);
            try (java.sql.Statement st = worker.createStatement()) {   // a worker marking it handled, not committed yet
                st.executeUpdate("UPDATE whatsapp_inbox SET status = 'DONE', payload = NULL WHERE id = 'wamid.x1'");
            }
            java.util.concurrent.Future<List<String>> claim = one.submit(() -> claimInbox(5));
            long until = System.nanoTime() + 10_000_000_000L;   // wait until the claim waits for the worker's row
            while (count("pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%whatsapp_inbox%'") == 0) {
                assertThat(System.nanoTime()).as("the claim never waited for the row").isLessThan(until);
                Thread.sleep(20);
            }
            worker.commit();
            assertThat(claim.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
        } finally {
            one.shutdownNow();
        }
        assertThat(count("whatsapp_inbox WHERE id = 'wamid.x1' AND claimed_until IS NULL AND attempts = 0"))
                .isEqualTo(1);
    }

    /** What is queued, for a failing assertion's message. */
    private String queuedEmails() {
        return "queued emails: " + jdbc.queryForList("SELECT seq, to_address, status, next_try_at, claimed_until, "
                + "attempts, clock_timestamp() AS db_now FROM ticket_emails ORDER BY next_try_at, seq, id")
                + "; app clock " + CLOCK.instant();
    }

    // ---------------- emails to the support address ----------------

    @Test
    void aNewEmailToSupportMakesNoTicketAndGetsNoAnswer() throws Exception {
        support("9800000001", "Neha");
        byte[] mail = email("vikram@gmail.com", "Vikram S", "Salon listing", "Can you list my salon?", "<a1@x>");
        assertThat(inbound(mail).body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(inbound(mail).body()).isEqualTo(Map.of("result", "IGNORED"));   // the worker tried twice
        // From an account's verified address too: they ask in the app. Its files aren't stored either
        assertThat(inbound(withFiles("9000000003@test.in", "<a2@x>", "My booking is missing",
                new Part("bill.pdf", "application/pdf", pdf(), false))).body()).isEqualTo(Map.of("result", "IGNORED"));
        // A number that was never given out
        assertThat(inbound(email("9000000003@test.in", "Asha", "Re: [CLZ-4444] Booking", "Any news?", "<a3@x>"))
                .body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("tickets")).isZero();
        assertThat(count("ticket_messages")).isZero();
        assertThat(count("files")).isZero();
        emailJob.runOnce();
        assertThat(EMAILS_SENT).isEmpty();
    }

    @Test
    void autoRepliesBouncesAndOurOwnEmailsAreIgnored() {
        support("9800000001", "Neha");
        String auto = "From: Out <ooo@gmail.com>\r\nTo: support@clozest.in\r\nSubject: Out of office\r\n"
                + "Auto-Submitted: auto-replied\r\nMessage-ID: <o1@x>\r\n\r\nI'm away";
        assertThat(inbound(auto.getBytes(StandardCharsets.UTF_8)).body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(inbound(email("mailer-daemon@google.com", "", "Delivery failed", "Bounce", "<b1@x>")).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(inbound(email("no-reply@clozest.in", "", "[CLZ-1001] Loop", "Ours", "<c1@x>")).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("tickets")).isZero();
        assertThat(EMAILS_SENT).isEmpty();
    }

    @Test
    void aReplyToAResolvedTicketOpensItAgainButOnlyFromTheSameAddress() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "My offer was not applied to my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        inbound(email("9000000003@test.in", "Asha", "Re: [CLZ-1001] Your request", "Still not fixed", "<r2@x>"));
        Reply detail = get("/admin/tickets/" + id, neha);
        assertThat(field(field(detail.body(), "ticket"), "status")).isEqualTo("OPEN");
        assertThat(count("ticket_events WHERE event = 'REOPENED'")).isEqualTo(1);

        // Someone else quoting the number never gets into it, and makes none of their own
        assertThat(inbound(email("other@gmail.com", "", "Re: [CLZ-1001] Your request", "Me too", "<r3@x>")).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(get("/admin/tickets/" + id, neha).text()).doesNotContain("Me too");
    }

    @Test
    void anUnsignedOrOldOrTamperedEmailIsRefused() {
        byte[] mail = email("vikram@gmail.com", "", "Hi", "Hello there", "<s1@x>");
        assertThat(rawInbound(mail, null, null).status()).isEqualTo(403);
        long ts = NOW.getEpochSecond();
        assertThat(rawInbound(mail, String.valueOf(ts), "00ff").status()).isEqualTo(403);
        assertThat(rawInbound(mail, String.valueOf(ts - 600), sign(ts - 600, mail)).status()).isEqualTo(403);
        byte[] other = email("vikram@gmail.com", "", "Hi", "Changed text", "<s1@x>");
        assertThat(rawInbound(other, String.valueOf(ts), sign(ts, mail)).status()).isEqualTo(403);
        assertThat(count("tickets")).isZero();
    }

    @Test
    void aForgedSenderNeverShowsTheAccountNorGetsTheirWordsBack() {
        UUID neha = support("9800000001", "Neha");
        emailTicket("9000000003@test.in", null, "Refund", "Click http://evil.example", false);
        // A reply with no proof from Cloudflare (a fake "pass" written below it by the sender doesn't count)
        String raw = "ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=fail header.from=test.in\r\n"
                + "Authentication-Results: mx.cloudflare.net; dmarc=pass\r\n"
                + "From: 9000000003@test.in\r\nSubject: Re: [CLZ-1001] Refund\r\nMessage-ID: <f1@x>\r\n\r\n"
                + "Click http://evil.example again";
        assertThat(inbound(raw.getBytes(StandardCharsets.UTF_8)).body()).isEqualTo(Map.of("result", "IGNORED"));
        Map<?, ?> t = only(get("/admin/tickets", neha));
        assertThat(t.get("requester")).isEqualTo("9000000003@test.in");
        Reply detail = get("/admin/tickets/" + t.get("id"), neha);
        assertThat((List<?>) field(detail.body(), "profile")).isEmpty();
        assertThat(field(detail.body(), "senderVerified")).isEqualTo(false);
        emailJob.runOnce();
        assertThat(LAST_EMAIL.get("9000000003@test.in")).doesNotContain("evil.example").contains("CLZ-1001");
    }

    @Test
    void anUnprovenReplyIsNeverAdded() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question from the app first");
        long emails = count("ticket_emails");
        assertThat(inbound(email("9000000003@test.in", "", "Re: [CLZ-1001] x", "Forged words", "<u1@x>", false)).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("ticket_emails")).as("no acknowledgement, so no copy of the words").isEqualTo(emails);
        // With a file: not stored either. The same on a ticket with no account
        emailTicket("vikram@gmail.com", null, "Files", "My haircut went wrong");
        for (String from : List.of("9000000003@test.in", "vikram@gmail.com")) {
            String raw = new String(answering(from.startsWith("9") ? "CLZ-1001" : "CLZ-1002", withFiles(from,
                    "<u2" + from + ">", "My ID card", new Part("id.pdf", "application/pdf", pdf(), false))),
                    StandardCharsets.UTF_8);
            raw = raw.substring(raw.indexOf("\r\n") + 2);   // no ARC-Authentication-Results line
            assertThat(inbound(raw.getBytes(StandardCharsets.UTF_8)).body()).isEqualTo(Map.of("result", "IGNORED"));
        }
        assertThat(count("ticket_messages")).isEqualTo(2);
        assertThat(count("files")).isZero();
        assertThat(get("/admin/tickets/" + id, neha).text()).doesNotContain("Forged words");
    }

    @Test
    void aReplyFromTheirNewVerifiedEmailJoinsAndOurAnswersGoThere() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question before changing my email");
        jdbc.update("UPDATE users SET email = 'asha.new@test.in' WHERE id = ?", customer);
        assertThat(inbound(email("Asha.New@test.in", "", "Re: [CLZ-1001] Your request", "From my new address", "<n1@x>"))
                .body()).isEqualTo(Map.of("result", "ADDED"));
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        Reply replied = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Got it."), neha);
        assertThat(replied.status()).as(replied.text()).isEqualTo(200);
        assertThat(field(replied.body(), "replyVia")).isEqualTo("EMAIL");
        emailJob.runOnce();
        assertThat(LAST_EMAIL.get("asha.new@test.in")).as(this::queuedEmails).contains("Got it.")
                .contains("> From my new address");
        assertThat(count("ticket_emails WHERE status <> 'SENT'")).as(this::queuedEmails).isZero();
    }

    @Test
    void closingWithoutReadingTheirNewMessageIsRefused() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        inbound(email("9000000003@test.in", "", "Re: [CLZ-1001] x", "One more thing", "<c2@x>"));
        Reply r = post("/admin/tickets/" + id + "/close", Map.of("seenSeq", seen), neha);
        assertThat(field(r.body(), "code")).isEqualTo("NEW_MESSAGE");
        long now = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        assertThat(post("/admin/tickets/" + id + "/close", Map.of("seenSeq", now), neha).status()).isEqualTo(200);
        emailJob.runOnce();
        assertThat(EMAILS_SENT.get("9000000003@test.in")).isEqualTo(1);   // only the acknowledgement: closing emails nobody
    }

    @Test
    void aSupportPersonsOwnQuestionGoesToSomeoneElse() {
        UUID neha = support("9800000001", "Neha");
        TestData.completeProfile(jdbc, "9800000001");
        Reply mine = post("/helpdesk/tickets", Map.of("app", "PARTNER", "message", "My own question as a person"), neha);
        assertThat(mine.status()).as(mine.text()).isEqualTo(201);
        assertThat(count("tickets WHERE assignee_id IS NULL")).isEqualTo(1);   // nobody else: Unassigned
        UUID ravi = support("9800000002", "Ravi");
        assertThat(open(ravi)).isEqualTo(1);
        String id = (String) field(mine.body(), "id");
        long version = ((Number) field(get("/admin/tickets/" + id, boss).body(), "version")).longValue();
        assertThat(field(post("/admin/tickets/" + id + "/assign", Map.of("version", version, "assigneeId", neha), boss)
                .body(), "code")).isEqualTo("OWN_TICKET");
    }

    @Test
    void aSuperAdminHoldingTicketsHandsThemOnWhenMadeAFieldAgent() {
        Reply added = post("/admin/team", Map.of("phone", "9800000009", "email", "asha@example.com", "name", "Asha",
                "role", "SUPER_ADMIN", "pincodes", List.of()), boss);
        UUID asha = userId(added);
        String id = ask(customer, "Question nobody has yet");
        long seen = ((Number) field(get("/admin/tickets/" + id, asha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Looking into it"), asha);
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets", UUID.class)).isEqualTo(asha);
        UUID neha = support("9800000001", "Neha");
        long version = ((Number) field(((List<?>) get("/admin/team", boss).body()).stream()
                .filter(m -> asha.toString().equals(field(m, "userId"))).findFirst().orElseThrow(), "version"))
                .longValue();
        Map<String, Object> agent = member("9800000009", "asha@example.com", "Asha", "FIELD_AGENT", List.of("500084"));
        agent.put("version", version);
        assertThat(put("/admin/team/" + asha, agent, boss).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets", UUID.class)).isEqualTo(neha);
    }

    @Test
    void aTicketWithASourceThisVersionDoesntKnowStillOpensAfterARollback() {
        // A newer version saved a source this one doesn't know (as EMAIL_MANUAL is to #97), then the server was
        // rolled back to this one: its tickets still list and open, read as EMAIL, instead of failing with a 500
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Please help me with my booking");
        jdbc.execute("ALTER TABLE tickets DROP CONSTRAINT tickets_source_check");
        try {
            // (a short value: changing the column's type here would break other connections' cached statements)
            jdbc.update("UPDATE tickets SET source = 'FUTURE' WHERE id = ?::uuid", id);
            assertThat(only(get("/admin/tickets", neha)).get("source")).isEqualTo("EMAIL");
            Reply detail = get("/admin/tickets/" + id, neha);
            assertThat(detail.status()).as(detail.text()).isEqualTo(200);
            assertThat(field(field(detail.body(), "ticket"), "source")).isEqualTo("EMAIL");
        } finally {
            jdbc.update("UPDATE tickets SET source = 'CUSTOMER' WHERE id = ?::uuid", id);
            jdbc.execute("ALTER TABLE tickets ADD CONSTRAINT tickets_source_check "
                    + "CHECK (source IN ('EMAIL', 'CUSTOMER', 'PARTNER', 'WHATSAPP', 'EMAIL_MANUAL'))");
        }
    }

    @Test
    void aDeletedAccountShowsAsDeletedAccountNotBlank() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Please help me with my booking");
        jdbc.update("UPDATE users SET name = NULL, phone = NULL, deleted_at = now() WHERE id = ?", customer);
        assertThat(only(get("/admin/tickets", neha)).get("requester")).isEqualTo("Deleted account");
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "requester"))
                .isEqualTo("Deleted account");
    }

    @Test
    void aTooLargeEmailWithoutItsParkedCopyCantBeProvenAndIsNotAdded() {
        support("9800000001", "Neha");
        emailTicket("big@gmail.com", null, "Photos", "My haircut went wrong");
        byte[] headers = ("ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=pass header.from=gmail.com\r\nFrom: big@gmail.com\r\n"
                + "Subject: Re: [CLZ-1001] Photos\r\nMessage-ID: <big@x>\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        long ts = CLOCK.instant().getEpochSecond();
        Reply r = http.post().uri("/helpdesk/inbound").contentType(MediaType.parseMediaType("message/rfc822"))
                .headers(h -> {
                    h.set("X-Helpdesk-Timestamp", String.valueOf(ts));
                    h.set("X-Helpdesk-Signature", sign(ts, headers));
                    h.set("X-Helpdesk-Truncated", "1");
                }).body(headers).exchange((rq, res) -> read(res));
        assertThat(r.body()).isEqualTo(Map.of("result", "IGNORED"));   // it is in the support Gmail
        assertThat(count("ticket_messages")).isEqualTo(1);
    }

    // ---------------- round 2: search, move, reopen, "My requests" ----------------

    @Test
    void ticketsAreFoundByNumberPhoneEmailOrAccount() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        emailTicket("vikram@gmail.com", null, "Hi", "Another question");
        assertThat((List<?>) get("/admin/tickets/search?q=CLZ-1001", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?q=1001", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?q=90000 00003", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?q=VIKRAM@gmail.com", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?requester=" + customer, boss).body()).hasSize(1);
        assertThat(get("/admin/tickets/search?q=hello", neha).status()).isEqualTo(400);
        // A support person finds only their own
        UUID ravi = support("9800000002", "Ravi");
        assertThat((List<?>) get("/admin/tickets/search?q=CLZ-1001", ravi).body()).isEmpty();
        assertThat(id).isNotNull();
    }

    @Test
    void everyTicketOfOnePersonCanBeReachedPageByPage() {
        // 55 tickets of one customer, 3 of them at the same moment (the id breaks the tie): two pages, nothing twice
        java.time.Instant base = java.time.Instant.parse("2026-11-01T10:00:00Z");
        java.util.Set<String> all = new java.util.HashSet<>();
        for (int i = 0; i < 55; i++) {
            UUID t = UUID.randomUUID();
            java.sql.Timestamp at = java.sql.Timestamp.from(base.plusSeconds(i < 3 ? 0 : i * 60L));
            jdbc.update("INSERT INTO tickets (id, source, status, subject, requester_id, requester_email, created_at, "
                    + "updated_at, last_message_at) VALUES (?, 'CUSTOMER', 'OPEN', ?, ?, 'riya@x.in', ?, ?, ?)",
                    t, "Question " + i, customer, at, at, at);
            all.add(t.toString());
        }
        List<?> first = (List<?>) get("/admin/tickets/search?requester=" + customer, boss).body();
        assertThat(first).hasSize(50);
        Object last = first.get(49);
        List<?> second = (List<?>) get("/admin/tickets/search?requester=" + customer + "&before="
                + field(last, "lastMessageAt") + "&beforeId=" + field(last, "id"), boss).body();
        assertThat(second).hasSize(5);
        java.util.Set<Object> seen = new java.util.HashSet<>();
        first.forEach(x -> seen.add(field(x, "id")));
        second.forEach(x -> seen.add(field(x, "id")));
        assertThat(seen).isEqualTo(new java.util.HashSet<Object>(all));
        assertThat(get("/admin/tickets/search?requester=" + customer + "&before=" + field(last, "lastMessageAt"),
                boss).status()).isEqualTo(400);
    }

    @Test
    void aSuperAdminMovesEveryOpenTicketOfSomeoneAway() {
        UUID neha = support("9800000001", "Neha");
        ask(customer, "Question one about bookings");
        ask(customer, "Question two about bookings");
        UUID ravi = support("9800000002", "Ravi");
        Reply moved = post("/admin/tickets/move", Map.of("fromUserId", neha.toString(), "toUserId", ravi.toString()), boss);
        assertThat(field(moved.body(), "moved")).isEqualTo(2);
        assertThat(open(ravi)).isEqualTo(2);
        assertThat(field(post("/admin/tickets/move", Map.of("fromUserId", ravi.toString(), "toUserId", ravi.toString()),
                boss).body(), "code")).isEqualTo("NOT_SUPPORT");
        assertThat(post("/admin/tickets/move", Map.of("fromUserId", ravi.toString()), neha).status()).isEqualTo(403);
        Map<String, Object> share = new HashMap<>();
        share.put("fromUserId", ravi.toString());
        share.put("toUserId", null);
        assertThat(field(post("/admin/tickets/move", share, boss).body(), "moved")).isEqualTo(2);
        assertThat(open(neha)).isEqualTo(2);   // the only other support person
    }

    @Test
    void aClosedTicketIsOpenedAgainWithoutEmailingAnyone() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        emailJob.runOnce();
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        long version = ((Number) field(get("/admin/tickets/" + id, neha).body(), "version")).longValue();
        Reply r = post("/admin/tickets/" + id + "/reopen", Map.of("version", version), neha);
        assertThat(field(field(r.body(), "ticket"), "status")).isEqualTo("OPEN");
        assertThat(emailJob.runOnce()).isZero();
        assertThat(field(post("/admin/tickets/" + id + "/reopen", Map.of("version", version), neha).body(), "code"))
                .isEqualTo("TICKET_CHANGED");
    }

    @Test
    void myRequestsShowOnlyMineAndICanAddToThem() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        UUID other = person("9000000005");
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Fixed it.", "resolve", true), neha);

        List<?> mine = (List<?>) get("/helpdesk/tickets", customer).body();
        assertThat(mine).hasSize(1);
        assertThat(field(mine.get(0), "status")).isEqualTo("RESOLVED");
        assertThat((List<?>) get("/helpdesk/tickets", other).body()).isEmpty();
        assertThat(get("/helpdesk/tickets/" + id, other).status()).isEqualTo(404);

        Reply detail = get("/helpdesk/tickets/" + id, customer);
        List<?> messages = (List<?>) field(detail.body(), "messages");
        assertThat(messages).hasSize(2);
        assertThat(field(messages.get(1), "fromSupport")).isEqualTo(true);
        assertThat(field(messages.get(1), "supportName")).isEqualTo("Neha");
        assertThat(detail.text()).doesNotContain("PROFILE_VIEWED");   // no internal history

        Reply added = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Still not fixed"), customer);
        assertThat(added.status()).as(added.text()).isEqualTo(200);
        assertThat(field(field(added.body(), "ticket"), "status")).isEqualTo("OPEN");
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Me too"), other).status())
                .isEqualTo(404);
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "x"), customer).status())
                .isEqualTo(400);
    }

    @Test
    void aReplyThatAlsoResolvesSetsLastReplyAtAndTheirOwnMessagesNeverChangeIt() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        Map<?, ?> asked = (Map<?, ?>) ((List<?>) get("/helpdesk/tickets", customer).body()).get(0);
        assertThat(asked.containsKey("lastReplyAt")).isTrue();
        assertThat(asked.get("lastReplyAt")).isNull();   // nobody answered yet
        assertThat(field(field(get("/helpdesk/tickets/" + id, customer).body(), "ticket"), "lastReplyAt")).isNull();

        CLOCK.advance(Duration.ofMinutes(10));
        Instant repliedAt = CLOCK.instant();
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Fixed it.", "resolve", true), neha);

        // Resolved in the same step (so never WAITING), and still the reply shows
        Object item = ((List<?>) get("/helpdesk/tickets", customer).body()).get(0);
        assertThat(field(item, "status")).isEqualTo("RESOLVED");
        assertThat(Instant.parse((String) field(item, "lastReplyAt"))).isEqualTo(repliedAt);
        assertThat(Instant.parse((String) field(field(get("/helpdesk/tickets/" + id, customer).body(), "ticket"),
                "lastReplyAt"))).isEqualTo(repliedAt);

        // Their own message moves lastMessageAt on, never lastReplyAt
        CLOCK.advance(Duration.ofMinutes(5));
        Reply added = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Thank you, works now"),
                customer);
        assertThat(added.status()).as(added.text()).isEqualTo(200);
        assertThat(Instant.parse((String) field(field(added.body(), "ticket"), "lastReplyAt"))).isEqualTo(repliedAt);
        Object after = ((List<?>) get("/helpdesk/tickets", customer).body()).get(0);
        assertThat(Instant.parse((String) field(after, "lastReplyAt"))).isEqualTo(repliedAt);
        assertThat(Instant.parse((String) field(after, "lastMessageAt"))).isEqualTo(CLOCK.instant());

        // A second ticket of theirs without a reply keeps null: each ticket its own
        CLOCK.advance(Duration.ofMinutes(1));
        ask(customer, "Another question about a payout");
        List<?> both = (List<?>) get("/helpdesk/tickets", customer).body();
        assertThat(both).hasSize(2);
        assertThat(field(both.get(0), "lastReplyAt")).isNull();
        assertThat(Instant.parse((String) field(both.get(1), "lastReplyAt"))).isEqualTo(repliedAt);
    }

    @Test
    void aTicketIsFoundByAPastedSubjectAndBySomeonesNewEmail() {
        UUID neha = support("9800000001", "Neha");
        ask(customer, "Question about my booking");
        assertThat((List<?>) get("/admin/tickets/search?q=Re: [CLZ-1001] Question", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?q=clz 1001", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?q=CLZ - 1001", neha).body()).hasSize(1);
        // They changed their verified email after asking: the new one finds the ticket too
        jdbc.update("UPDATE users SET email = 'asha.new@test.in' WHERE id = ?", customer);
        assertThat((List<?>) get("/admin/tickets/search?q=asha.new@test.in", neha).body()).hasSize(1);
        assertThat((List<?>) get("/admin/tickets/search?q=9000000003@test.in", neha).body()).hasSize(1);
    }

    @Test
    void aSupportPersonsOtherTicketsCountIsOnlyTheirOwn() {
        UUID neha = support("9800000001", "Neha");
        String first = ask(customer, "Question one about bookings");
        support("9800000002", "Ravi");
        ask(customer, "Question two about bookings");   // fewest open: Ravi
        assertThat(field(get("/admin/tickets/" + first, neha).body(), "earlierTickets")).isEqualTo(0);
        assertThat(field(get("/admin/tickets/" + first, boss).body(), "earlierTickets")).isEqualTo(1);
    }

    @Test
    void movingWhenNobodyElseCanTakeThemSaysHowManyStayed() {
        UUID neha = support("9800000001", "Neha");
        ask(customer, "Question one about bookings");
        String waiting = ask(customer, "Question two about bookings");
        post("/admin/tickets/" + waiting + "/reply", Map.of("seenSeq", 999_999, "body", "Which day?", "resolve",
                false), neha);
        Map<String, Object> share = new HashMap<>();
        share.put("fromUserId", neha.toString());
        share.put("toUserId", null);
        Reply r = post("/admin/tickets/move", share, boss);
        assertThat(field(r.body(), "moved")).isEqualTo(0);
        assertThat(field(r.body(), "stayed")).isEqualTo(2);   // waiting on us and waiting on them
    }

    @Test
    void aTicketReopenedAfterItsHolderLeftSupportGoesToSomeoneInSupport() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        UUID ravi = support("9800000002", "Ravi");
        assertThat(delete("/admin/team/" + neha, boss).status()).isEqualTo(204);
        CLOCK.set(NOW.plusSeconds(86_400));
        long version = ((Number) field(get("/admin/tickets/" + id, boss).body(), "version")).longValue();
        Reply r = post("/admin/tickets/" + id + "/reopen", Map.of("version", version), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?::uuid", UUID.class, id))
                .isEqualTo(ravi);
        assertThat(jdbc.queryForObject("SELECT last_message_at FROM tickets WHERE id = ?::uuid",
                java.sql.Timestamp.class, id).toInstant()).isEqualTo(NOW.plusSeconds(86_400));
        assertThat(count("ticket_events WHERE event = 'REOPENED'")).isEqualTo(1);
    }

    @Test
    void addingFromTheAppIsLimitedAndASendRepeatedAfterALostAnswerIsKeptOnce() {
        String id = ask(customer, "Question about my booking");   // counts as one
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "One more thing"), customer)
                .status()).isEqualTo(200);
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "One more thing"), customer)
                .status()).isEqualTo(200);
        assertThat(count("ticket_messages WHERE body = 'One more thing'")).isEqualTo(1);
        // The same short answer again after support's question is new, not a repeat
        UUID neha = support("9800000001", "Neha");
        jdbc.update("UPDATE tickets SET assignee_id = ?", neha);
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999, "body", "Is it the 3 pm one?", "resolve",
                false), neha);
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "One more thing"), customer);
        assertThat(count("ticket_messages WHERE body = 'One more thing'")).isEqualTo(2);
        for (int i = 0; i < 17; i++) {
            assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Note " + i), customer)
                    .status()).isEqualTo(200);
        }
        Reply r = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Too many now"), customer);
        assertThat(r.status()).isEqualTo(429);
        assertThat(field(r.body(), "code")).isEqualTo("TOO_MANY_MESSAGES");
    }

    // ---------------- round 3: away, and "Support replied" ----------------

    @Test
    void someoneAwayGetsNoNewTicketsTheirOpenOnesGoToOthersAndBackTheyTakeTheirShare() {
        UUID neha = support("9800000001", "Neha");
        String first = ask(customer, "Question one about bookings");
        UUID ravi = support("9800000002", "Ravi");
        assertThat(assigneeOf(first)).isEqualTo(neha);

        Reply r = put("/admin/tickets/away/" + neha, Map.of("away", true), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(field(r.body(), "moved")).isEqualTo(1);
        assertThat(assigneeOf(first)).isEqualTo(ravi);
        assertThat(get("/admin/tickets/away", boss).text()).contains(neha.toString());

        // New ones and ones coming back skip her
        String second = ask(customer, "Question two about bookings");
        assertThat(assigneeOf(second)).isEqualTo(ravi);

        // A support person sets only their own switch; anyone else's is not found
        assertThat(put("/admin/tickets/away/" + neha, Map.of("away", false), ravi).status()).isEqualTo(404);
        assertThat(put("/admin/tickets/away/" + boss, Map.of("away", true), boss).status()).isEqualTo(400);

        // Back: nothing waits in Unassigned, so nothing changes hands; new ones share by the rule again
        assertThat(put("/admin/tickets/away/" + neha, Map.of("away", false), neha).status()).isEqualTo(200);
        assertThat(get("/admin/tickets/away", boss).text()).doesNotContain(neha.toString());
        String third = ask(customer, "Question three about bookings");
        assertThat(assigneeOf(third)).isEqualTo(neha);   // fewest open: 0 against 2
    }

    @Test
    void everyoneAwayLeavesNewTicketsUnassignedAndTheFirstBackTakesThem() {
        UUID neha = support("9800000001", "Neha");
        assertThat(put("/admin/tickets/away/" + neha, Map.of("away", true), neha).status()).isEqualTo(200);
        String id = ask(customer, "Question about my booking");
        assertThat(assigneeOf(id)).isNull();
        put("/admin/tickets/away/" + neha, Map.of("away", false), neha);
        assertThat(assigneeOf(id)).isEqualTo(neha);
    }

    @Test
    void aResolvedTicketOfSomeoneAwayGoesToSomeoneElseWhenTheyWriteAgain() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        UUID ravi = support("9800000002", "Ravi");
        put("/admin/tickets/away/" + neha, Map.of("away", true), boss);
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "It happened again"), customer);
        assertThat(assigneeOf(id)).isEqualTo(ravi);
    }

    @Test
    void aReplyIsInTheAppTheQuestionCameFromAndOnlyTheNewestWaits() {
        UUID neha = support("9800000001", "Neha");
        String fromApp = ask(customer, "Question about my booking");
        post("/admin/tickets/" + fromApp + "/reply", Map.of("seenSeq", 999_999, "body", "First answer",
                "resolve", false), neha);
        post("/admin/tickets/" + fromApp + "/reply", Map.of("seenSeq", 999_999, "body", "Second answer",
                "resolve", true), neha);
        // Two quick replies: one message waiting, about the newest (resolved), never the reply's words
        List<Map<String, Object>> jobs = jdbc.queryForList("SELECT type, title, body, url FROM notification_jobs "
                + "WHERE user_id = ? AND type = 'CUSTOMERHELP_REPLIED' AND status <> 'CANCELLED' AND channel = 'PUSH'",
                customer);
        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).get("title")).isEqualTo("Support resolved CLZ-1001");
        assertThat(jobs.get(0).get("url")).isEqualTo("/help/requests/" + fromApp);
        assertThat(jobs.get(0).get("body").toString()).doesNotContain("Second answer").doesNotContain("First answer");

        Reply r = post("/helpdesk/tickets", Map.of("app", "PARTNER", "message", "Payout question for my salon"),
                customer);
        String fromPartner = (String) field(r.body(), "id");
        post("/admin/tickets/" + fromPartner + "/reply", Map.of("seenSeq", 999_999, "body", "It goes on Monday",
                "resolve", false), neha);
        assertThat(count("notification_jobs WHERE type = 'PARTNERHELP_REPLIED'")).isPositive();
        // Each app's own list: the customer app's has its message, not the partner one, and the reverse
        assertThat(get("/me/notifications?app=customer", customer).text()).contains("CUSTOMERHELP_REPLIED")
                .doesNotContain("PARTNERHELP_REPLIED");
        assertThat(get("/me/notifications?app=partner", customer).text()).contains("PARTNERHELP_REPLIED")
                .doesNotContain("CUSTOMERHELP_REPLIED");
        // Never the subject: it can be the first words of their own message
        assertThat(get("/me/notifications?app=customer", customer).text()).doesNotContain("Question about");
    }

    @Test
    void someoneAwayWhoOpensTheirOwnTicketAgainKeepsIt() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        support("9800000002", "Ravi");
        put("/admin/tickets/away/" + neha, Map.of("away", true), neha);
        long version = ((Number) field(get("/admin/tickets/" + id, neha).body(), "version")).longValue();
        Reply r = post("/admin/tickets/" + id + "/reopen", Map.of("version", version), neha);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(assigneeOf(id)).isEqualTo(neha);
    }

    @Test
    void aTicketIsNeverGivenByHandToSomeoneAway() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        UUID ravi = support("9800000002", "Ravi");
        put("/admin/tickets/away/" + ravi, Map.of("away", true), boss);
        long version = ((Number) field(get("/admin/tickets/" + id, boss).body(), "version")).longValue();
        Map<String, Object> to = new HashMap<>();
        to.put("version", version);
        to.put("assigneeId", ravi.toString());
        Reply r = post("/admin/tickets/" + id + "/assign", to, boss);
        assertThat(r.status()).isEqualTo(400);
        assertThat(field(r.body(), "code")).isEqualTo("AWAY");
        assertThat(assigneeOf(id)).isEqualTo(neha);
    }

    @Test
    void someoneMarkedAwayWhoBecomesASuperAdminCanStillBeSetBack() {
        UUID neha = support("9800000001", "Neha");
        put("/admin/tickets/away/" + neha, Map.of("away", true), boss);
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', admin_designation = NULL WHERE id = ?", neha);
        assertThat(put("/admin/tickets/away/" + neha, Map.of("away", false), boss).status()).isEqualTo(200);
        assertThat(count("support_away")).isZero();
    }

    @Test
    void someoneMarkedAwayWhoRejoinsSupportIsNotAwayEvenWithNothingWaiting() {
        UUID neha = support("9800000001", "Neha");
        put("/admin/tickets/away/" + neha, Map.of("away", true), boss);
        Map<String, Object> boss2 = member("9800000001", "9800000001@example.com", "Neha", null, List.of());
        boss2.put("role", "SUPER_ADMIN");
        boss2.put("version", teamVersion(neha));
        assertThat(put("/admin/team/" + neha, boss2, boss).status()).isEqualTo(200);
        Map<String, Object> back = member("9800000001", "9800000001@example.com", "Neha", "SUPPORT", List.of());
        back.put("version", teamVersion(neha));
        assertThat(put("/admin/team/" + neha, back, boss).status()).isEqualTo(200);
        assertThat(count("support_away")).isZero();
    }

    private long teamVersion(UUID who) {
        return ((Number) field(((List<?>) get("/admin/team", boss).body()).stream()
                .filter(m -> who.toString().equals(field(m, "userId"))).findFirst().orElseThrow(), "version"))
                .longValue();
    }

    private UUID assigneeOf(String ticketId) {
        return jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?::uuid", UUID.class, ticketId);
    }

    // ---------------- round 4a: photos, videos and PDFs ----------------

    @Autowired in.apnidukan.files.service.FileDeletionJob fileDeletions;
    @Autowired in.apnidukan.helpdesk.service.TicketFileRetentionJob retention;

    @Test
    void aPhotoSentWithAMessageIsCleanedKeptAndShownToThemAndToSupport() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        Reply up = upload(jpeg(), "IMG_2041.jpg", customer);
        assertThat(up.status()).as(up.text()).isEqualTo(201);
        String fileId = (String) field(up.body(), "id");
        assertThat(field(up.body(), "contentType")).isEqualTo("image/jpeg");
        String key = jdbc.queryForObject("SELECT storage_key FROM files WHERE id = ?::uuid", String.class, fileId);
        assertThat(count("file_deletions WHERE storage_key = '" + key + "'")).isEqualTo(1);   // unsent: due in a day

        Map<String, Object> add = new HashMap<>();
        add.put("message", "");   // words may be left out with a file
        add.put("fileIds", List.of(fileId));
        Reply r = post("/helpdesk/tickets/" + id + "/messages", add, customer);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(count("file_deletions WHERE storage_key = '" + key + "'")).isZero();   // sent: kept
        assertThat(r.text()).contains(fileId).contains("IMG_2041.jpg").contains("\"url\":\"http");
        assertThat(get("/admin/tickets/" + id, neha).text()).contains(fileId);

        // Sent again a moment later (the answer was lost): kept once
        assertThat(post("/helpdesk/tickets/" + id + "/messages", add, customer).status()).isEqualTo(200);
        assertThat(count("ticket_message_files")).isEqualTo(1);
        // Sent once: with other words it is refused, naming the file; someone else can't send it
        add.put("message", "the photo again");
        Reply again = post("/helpdesk/tickets/" + id + "/messages", add, customer);
        assertThat(again.status()).isEqualTo(409);
        assertThat(field(again.body(), "code")).isEqualTo("FILE_ALREADY_SENT");
        assertThat(again.text()).contains("IMG_2041.jpg");
        UUID other = person("9000000004");
        String theirs = ask(other, "Another question about bookings");
        Map<String, Object> steal = new HashMap<>(add);
        steal.put("fileIds", List.of((String) field(upload(jpeg(), "a.jpg", customer).body(), "id")));
        Reply stolen = post("/helpdesk/tickets/" + theirs + "/messages", steal, other);
        assertThat(stolen.status()).isEqualTo(400);
        assertThat(field(stolen.body(), "code")).isEqualTo("FILE_NOT_FOUND");
    }

    @Test
    void aVideoGoesStraightToStorageIsCheckedAndSentWithANewQuestion() throws Exception {
        byte[] video = new byte[4096];
        System.arraycopy(new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'}, 0, video, 0, 12);
        Reply link = post("/files/ticket/videos", Map.of("sizeBytes", video.length, "contentType", "video/mp4"),
                customer);
        assertThat(link.status()).as(link.text()).isEqualTo(201);
        assertThat(putTo((String) field(link.body(), "uploadUrl"), video, "video/mp4")).isEqualTo(200);
        Reply done = post("/files/ticket/videos/" + field(link.body(), "uploadId") + "/complete", Map.of(), customer);
        assertThat(done.status()).as(done.text()).isEqualTo(200);
        Map<String, Object> ask = new HashMap<>();
        ask.put("app", "CUSTOMER");
        ask.put("message", "The barber cut it wrong, see the video");
        ask.put("fileIds", List.of(field(done.body(), "id")));
        Reply r = post("/helpdesk/tickets", ask, customer);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        assertThat(get("/helpdesk/tickets/" + field(r.body(), "id"), customer).text()).contains("video/mp4");

        assertThat(post("/files/ticket/videos", Map.of("sizeBytes", 101L * 1024 * 1024, "contentType", "video/mp4"),
                customer).status()).isEqualTo(413);
        // A text file goes up too, kept only to download
        assertThat(field(upload("hello".getBytes(StandardCharsets.UTF_8), "x.txt", customer).body(), "contentType"))
                .isEqualTo("application/octet-stream");
    }

    @Test
    void aFileNeverSentIsDeletedAfterADayAndFilesGoSixMonthsAfterResolved() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String unsent = (String) field(upload(jpeg(), "a.jpg", customer).body(), "id");
        String kept = (String) field(upload(pdf(), "bill.pdf", customer).body(), "id");
        Map<String, Object> ask = new HashMap<>();
        ask.put("app", "CUSTOMER");
        ask.put("message", "Here is the bill for my booking");
        ask.put("fileIds", List.of(kept));
        String id = (String) field(post("/helpdesk/tickets", ask, customer).body(), "id");

        CLOCK.set(CLOCK.instant().plus(java.time.Duration.ofHours(25)));
        fileDeletions.runOnce();
        assertThat(count("files WHERE id = '" + unsent + "'")).isZero();
        assertThat(count("files WHERE id = '" + kept + "'")).isEqualTo(1);

        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        jdbc.update("UPDATE tickets SET resolved_at = ? WHERE id = ?::uuid",
                java.sql.Timestamp.from(CLOCK.instant().minus(java.time.Duration.ofDays(183))), id);
        assertThat(retention.runOnce()).isEqualTo(1);
        assertThat(count("files WHERE id = '" + kept + "'")).isZero();
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).contains("\"removed\":true");
    }

    /** A picture nobody may see (Pooja's procedure): the end of the ticket and of the account leave it where it is. */
    @Test
    void aLockedFileOpensForNobodyAndOutlivesTheTicketAndTheAccount() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String file = (String) field(upload(jpeg(), "a.jpg", customer).body(), "id");
        Map<String, Object> ask = new HashMap<>();
        ask.put("app", "CUSTOMER");
        ask.put("message", "Somebody put this picture of me online");
        ask.put("fileIds", List.of(file));
        String id = (String) field(post("/helpdesk/tickets", ask, customer).body(), "id");
        String lock = "/admin/tickets/" + id + "/files/" + file + "/lock";
        assertThat(post(lock, null, customer).status()).isEqualTo(403);
        assertThat(post("/admin/tickets/" + id + "/files/" + UUID.randomUUID() + "/lock", null, neha).status()).isEqualTo(404);
        Reply locked = post(lock, null, neha);
        assertThat(locked.status()).as(locked.text()).isEqualTo(200);
        assertThat(locked.text()).contains("\"locked\":true").contains("\"removed\":true").doesNotContain(".jpg?");
        assertThat(post(lock, null, neha).status()).as("twice").isEqualTo(200);
        assertThat(count("salon_card_locks WHERE kind = 'CHAT' AND shop_id IS NULL AND ticket_number = 1001")).isEqualTo(1);
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).contains("\"removed\":true").contains("\"locked\":false");
        assertThat(get("/admin/salon-cards/checks", boss).text()).contains("\"kind\":\"CHAT\"").contains("\"ticketNumber\":1001");

        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        jdbc.update("UPDATE tickets SET resolved_at = ? WHERE id = ?::uuid",
                java.sql.Timestamp.from(CLOCK.instant().minus(java.time.Duration.ofDays(183))), id);
        retention.runOnce();
        deletion.accountDeleted(customer, CLOCK.instant());
        assertThat(count("files WHERE id = '" + file + "' AND locked")).isEqualTo(1);
        assertThat(count("file_deletions")).isZero();
    }

    @Test
    void closingATicketThatChangedMeanwhileAsksToLookAgain() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        long version = ((Number) field(get("/admin/tickets/" + id, neha).body(), "version")).longValue();
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999, "version", version), neha);
        long now = ((Number) field(get("/admin/tickets/" + id, boss).body(), "version")).longValue();
        post("/admin/tickets/" + id + "/reopen", Map.of("version", now), boss);
        Reply stale = post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999, "version", version), neha);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(field(stale.body(), "code")).isEqualTo("TICKET_CHANGED");
    }

    @Test
    void anEmailWeCouldNotProveFromBeforeThisRoundIsNeverShownInTheirApp() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        storedEmail(id, "Someone pretending", false);
        assertThat((List<?>) field(get("/helpdesk/tickets/" + id, customer).body(), "messages")).hasSize(1);
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).doesNotContain("Someone pretending");
        assertThat(get("/helpdesk/chat", customer).text()).doesNotContain("Someone pretending");
        assertThat(get("/admin/tickets/" + id, boss).text()).contains("Someone pretending");   // support still sees it
    }

    @Test
    void anEmailFromAnAddressTheyGaveUpFromBeforeThisRoundIsShownToSupportAsSomeoneElses() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        storedEmail(id, "Not Asha writing", true);
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).doesNotContain("Not Asha writing");
        List<?> messages = (List<?>) field(get("/admin/tickets/" + id, boss).body(), "messages");
        Object last = messages.get(messages.size() - 1);
        assertThat(field(last, "body")).isEqualTo("Not Asha writing");
        assertThat(field(last, "author")).isEqualTo("Someone else (from an email address they no longer use)");
        assertThat(field(last, "senderVerified")).isEqualTo(false);
        assertThat(field(last, "movable")).isEqualTo(false);
    }

    /** An email on a ticket as the backend kept it before December 2026: no author unless it was proven theirs. */
    private void storedEmail(String ticket, String words, boolean proven) {
        jdbc.update("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, sender_verified, "
                        + "email_message_id, created_at) VALUES (?, ?, 'IN', NULL, ?, ?, ?, ?)", UUID.randomUUID(),
                UUID.fromString(ticket), words, proven, UUID.randomUUID().toString(),
                java.sql.Timestamp.from(CLOCK.instant()));
    }

    @Test
    void anEmailFromAnAddressTheyGaveUpIsNeverAdded() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        // They moved to a new address; someone else verified the old one since and writes on the old ticket
        jdbc.update("UPDATE users SET email = 'asha.new@test.in' WHERE id = ?", customer);
        UUID other = person("9000000004");
        jdbc.update("UPDATE users SET email = '9000000003@test.in' WHERE id = ?", other);
        assertThat(inbound(email("9000000003@test.in", "Someone", "Re: [CLZ-1001] Question", "Not Asha writing",
                "<g1@x>")).body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("ticket_messages")).isEqualTo(1);
        assertThat(get("/admin/tickets/" + id, boss).text()).doesNotContain("Not Asha writing");
    }

    @Test
    void realSizedPhotosAndPdfsGoUpPastTheSizeLimitForOtherRequests() throws Exception {
        // Any request but an upload is refused over 64 KB; a phone photo or a bill is far bigger
        java.awt.image.BufferedImage noisy = new java.awt.image.BufferedImage(800, 600,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.util.Random random = new java.util.Random(7);
        for (int x = 0; x < 800; x++) {
            for (int y = 0; y < 600; y++) {
                noisy.setRGB(x, y, random.nextInt());
            }
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(noisy, "jpeg", out);
        assertThat(out.size()).isGreaterThan(200 * 1024);
        Reply photo = upload(out.toByteArray(), "IMG_2042.jpg", customer);
        assertThat(photo.status()).as(photo.text()).isEqualTo(201);

        byte[] bill = new byte[300 * 1024];
        byte[] head = pdf();
        System.arraycopy(head, 0, bill, 0, head.length);
        Reply pdf = upload(bill, "bill.pdf", customer);
        assertThat(pdf.status()).as(pdf.text()).isEqualTo(201);
        assertThat(field(pdf.body(), "sizeBytes")).isEqualTo(300 * 1024);
    }

    @Test
    void supportSendsAFileWithAReplyButNeverToSomeoneWhoOnlyWroteByEmail() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        String fileId = (String) field(upload(pdf(), "refund.pdf", neha).body(), "id");
        Map<String, Object> reply = new HashMap<>();
        reply.put("body", "");   // a file alone
        reply.put("seenSeq", 999_999);
        reply.put("fileIds", List.of(fileId));
        Reply r = post("/admin/tickets/" + id + "/reply", reply, neha);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).contains(fileId).contains("refund.pdf");
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_emails WHERE ticket_id = ?::uuid AND body LIKE '%We sent 1 file%'",
                String.class, id))
                .contains("We sent 1 file with this reply. See them in the Clozest app");

        String emailed = emailTicket("vikram@gmail.com", "Vikram", "Refund", "Where is my refund for the haircut");
        reply.put("fileIds", List.of((String) field(upload(pdf(), "refund.pdf", neha).body(), "id")));
        Reply refused = post("/admin/tickets/" + emailed + "/reply", reply, neha);
        assertThat(refused.status()).isEqualTo(400);
        assertThat(field(refused.body(), "code")).isEqualTo("FILES_NEED_APP");
    }

    @Test
    void aQuestionWithFilesSentAgainAfterALostAnswerIsOneQuestion() throws Exception {
        String fileId = (String) field(upload(jpeg(), "a.jpg", customer).body(), "id");
        Map<String, Object> ask = new HashMap<>();
        ask.put("app", "CUSTOMER");
        ask.put("message", "The barber cut it wrong, see the photo");
        ask.put("fileIds", List.of(fileId));
        Reply first = post("/helpdesk/tickets", ask, customer);
        Reply again = post("/helpdesk/tickets", ask, customer);
        assertThat(again.status()).as(again.text()).isEqualTo(201);
        assertThat(field(again.body(), "id")).isEqualTo(field(first.body(), "id"));
        assertThat(count("tickets")).isEqualTo(1);
    }

    @Test
    void thirtyFilesADayAndAVideoCountsOnce() throws Exception {
        byte[] video = new byte[4096];
        System.arraycopy(new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'}, 0, video, 0, 12);
        Reply link = post("/files/ticket/videos", Map.of("sizeBytes", video.length, "contentType", "video/mp4"),
                customer);
        assertThat(putTo((String) field(link.body(), "uploadUrl"), video, "video/mp4")).isEqualTo(200);
        assertThat(post("/files/ticket/videos/" + field(link.body(), "uploadId") + "/complete", Map.of(), customer)
                .status()).isEqualTo(200);
        byte[] photo = jpeg();
        for (int i = 0; i < 29; i++) {   // the video was the 1st
            assertThat(upload(photo, "p" + i + ".jpg", customer).status()).as("upload " + (i + 2)).isEqualTo(201);
        }
        Reply over = upload(photo, "p30.jpg", customer);
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_UPLOADS");
    }

    // ---------------- round 4b: files that come by email ----------------

    @Autowired in.apnidukan.files.storage.FileStorage storage;

    @Test
    void everyFileOfAnEmailGoesOnItsMessageLogosAreSkipped() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String id = emailTicket("vikram@gmail.com", null, "Files", "My haircut went wrong");
        byte[] raw = answering("CLZ-1001", withFiles("vikram@gmail.com", "<f1@x>", "The cut was uneven, photos attached",
                new Part("IMG_1.jpg", "image/jpeg", noisyJpeg(), false),
                new Part("bill.pdf", "application/pdf", pdf(), false),
                new Part("notes.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "PK not really".getBytes(StandardCharsets.UTF_8), false),
                new Part("logo.png", "image/png", jpeg(), true)));   // a small inline image: a signature logo
        assertThat(inbound(raw).body()).isEqualTo(Map.of("result", "ADDED"));
        Reply detail = get("/admin/tickets/" + id, neha);
        assertThat(detail.text()).contains("IMG_1.jpg").contains("bill.pdf").contains("notes.docx")
                .doesNotContain("logo.png").contains("\"url\":\"http")
                .contains("response-content-disposition");   // the Word file (and each download link) saves it
        assertThat(jdbc.queryForList("SELECT name FROM ticket_message_files", String.class))
                .containsExactlyInAnyOrder("IMG_1.jpg", "bill.pdf", "notes.docx");
        assertThat(jdbc.queryForObject("SELECT sum(attachments) FROM ticket_messages", Integer.class)).isZero();
        assertThat(lastBody()).isEqualTo("The cut was uneven, photos attached");
        // Kept like an app upload: off the deletion queue; a cleaned JPEG, the PDF, the Word file only to download
        assertThat(count("file_deletions WHERE storage_key LIKE 'tickets/email/%'")).isZero();
        assertThat(jdbc.queryForList("SELECT content_type FROM files ORDER BY content_type", String.class))
                .containsExactly("application/octet-stream", "application/pdf", "image/jpeg");

        // The same email again (the worker tried twice): nothing more is stored
        inbound(raw);
        assertThat(count("files")).isEqualTo(3);
    }

    @Test
    void anyFileGoesUpFromTheAppAndIsOnlyDownloaded() throws Exception {
        Reply word = upload("PK\u0003\u0004 a Word file".getBytes(StandardCharsets.UTF_8), "quote.docx", customer);
        assertThat(word.status()).as(word.text()).isEqualTo(201);
        assertThat(field(word.body(), "contentType")).isEqualTo("application/octet-stream");
        String id = ask(customer, "Question about my booking");
        Map<String, Object> add = new HashMap<>();
        add.put("message", "");
        add.put("fileIds", List.of(field(word.body(), "id")));
        assertThat(post("/helpdesk/tickets/" + id + "/messages", add, customer).status()).isEqualTo(200);
        String mine = get("/helpdesk/tickets/" + id, customer).text();
        assertThat(mine).contains("quote.docx").contains("response-content-disposition").contains("downloadUrl");
    }

    @Test
    void filesOfATicketNobodyResolvesGoSixMonthsAfterItsLastMessage() throws Exception {
        String id = ask(customer, "Question about my booking");
        String fileId = (String) field(upload(pdf(), "bill.pdf", customer).body(), "id");
        Map<String, Object> add = new HashMap<>();
        add.put("message", "");
        add.put("fileIds", List.of(fileId));
        post("/helpdesk/tickets/" + id + "/messages", add, customer);
        assertThat(retention.runOnce()).isZero();
        jdbc.update("UPDATE tickets SET last_message_at = ? WHERE id = ?::uuid",
                java.sql.Timestamp.from(CLOCK.instant().minus(java.time.Duration.ofDays(183))), id);
        assertThat(retention.runOnce()).isEqualTo(1);
        assertThat(count("ticket_message_files WHERE removed_at IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void writingOnYourOwnTicketNeverWaitsOnTheHelpdeskWideLock() throws Exception {
        support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        // Someone holds the helpdesk-wide lock (assigning a new ticket, a long team change): adding to one's own
        // ticket, whose person still receives tickets, goes ahead all the same
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(st -> {
            jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(7301)) l", Long.class);
            held.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
        try {
            long start = System.nanoTime();
            Reply r = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Any news on this?"), customer);
            assertThat(r.status()).as(r.text()).isEqualTo(200);
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(5));
        } finally {
            release.countDown();
            holder.get(30, TimeUnit.SECONDS);
        }
    }

    @Autowired in.apnidukan.helpdesk.service.StrandedTicketJob stranded;

    @Test
    void aTicketLeftWithSomeoneAwayGoesToSomeoneHereWithinMinutes() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?::uuid", UUID.class, id))
                .isEqualTo(neha);
        UUID ravi = support("9800000002", "Ravi");
        // Neha went away at the very moment the customer wrote (that write locks only the ticket): it stayed hers
        jdbc.update("INSERT INTO support_away (user_id, since) VALUES (?, now())", neha);
        assertThat(stranded.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?::uuid", UUID.class, id))
                .isEqualTo(ravi);
        assertThat(stranded.runOnce()).isZero();
    }

    @Test
    void aFloodOfEmailsFromOneSenderIsCutOffAfterThirtyAnHour() throws Exception {
        support("9800000001", "Neha");
        emailTicket("robot@gmail.com", null, "Files", "The first one");
        for (int i = 0; i < 30; i++) {
            assertThat(inbound(answering("CLZ-1001", withFiles("robot@gmail.com", "<fl" + i + "@x>",
                    "Spam number " + i))).body()).isEqualTo(Map.of("result", "ADDED"));
        }
        assertThat(inbound(answering("CLZ-1001", withFiles("robot@gmail.com", "<fl30@x>", "Spam number 30",
                new Part("bill.pdf", "application/pdf", pdf(), false)))).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("ticket_messages")).isEqualTo(31);
        assertThat(count("files")).isZero();
    }

    @Test
    void aBigEmailIsReadFromWhereTheWorkerParkedItAndThenDeleted() throws Exception {
        support("9800000001", "Neha");
        emailTicket("vikram@gmail.com", null, "Files", "My haircut went wrong");
        byte[] whole = answering("CLZ-1001", withFiles("vikram@gmail.com", "<big2@x>", "Video of the problem",
                new Part("cut.mp4", "video/mp4", video(), false)));
        String key = "inbound/" + UUID.randomUUID() + ".eml";
        storage.put(key, new java.io.ByteArrayInputStream(whole), whole.length, "message/rfc822");
        byte[] headers = ("ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=pass header.from=gmail.com\r\n"
                + "From: vikram@gmail.com\r\nSubject: Re: [CLZ-1001] Video\r\nMessage-ID: <big2@x>\r\nX-Clozest-Raw: " + key
                + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        assertThat(truncatedInbound(headers).body()).isEqualTo(Map.of("result", "ADDED"));
        assertThat(lastBody()).isEqualTo("Video of the problem");
        assertThat(jdbc.queryForObject("SELECT content_type FROM ticket_message_files", String.class))
                .isEqualTo("video/mp4");
        assertThat(count("file_deletions WHERE storage_key = '" + key + "'")).isEqualTo(1);   // read: deleted soon

        // A key outside inbound/ is never read: headers only
        byte[] forged = ("ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=pass header.from=gmail.com\r\n"
                + "From: vikram@gmail.com\r\nSubject: Re: [CLZ-1001] Again\r\nMessage-ID: <big3@x>\r\nX-Clozest-Raw: "
                + "tickets/someone/secret.pdf\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        assertThat(truncatedInbound(forged).body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("file_deletions WHERE storage_key LIKE '%secret.pdf'")).isZero();

        // Its headers say it answers the ticket, but the whole email proves nobody: read, not added, deleted
        String unproven = "inbound/" + UUID.randomUUID() + ".eml";
        byte[] noProof = new String(whole, StandardCharsets.UTF_8).replaceFirst("ARC-Authentication-Results: [^\r]*\r\n", "")
                .replace("<big2@x>", "<big5@x>").getBytes(StandardCharsets.UTF_8);
        storage.put(unproven, new java.io.ByteArrayInputStream(noProof), noProof.length, "message/rfc822");
        assertThat(truncatedInbound(new String(headers, StandardCharsets.UTF_8).replace(key, unproven)
                .replace("<big2@x>", "<big5@x>").getBytes(StandardCharsets.UTF_8)).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("file_deletions WHERE storage_key = '" + unproven + "'")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(2);

        // One that answers no ticket: nothing is made of it, and the parked copy is deleted unread
        String unread = "inbound/" + UUID.randomUUID() + ".eml";
        storage.put(unread, new java.io.ByteArrayInputStream(whole), whole.length, "message/rfc822");
        byte[] fresh = ("From: vikram@gmail.com\r\nSubject: Something new\r\nMessage-ID: <big4@x>\r\n"
                + "X-Clozest-Raw: " + unread + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        assertThat(truncatedInbound(fresh).body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("file_deletions WHERE storage_key = '" + unread + "'")).isEqualTo(1);
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("files")).isEqualTo(1);
    }

    @Test
    void aProvenAccountsEmailedFileShowsInTheirApp() throws Exception {
        String id = ask(customer, "Question about my booking");
        String label = jdbc.queryForObject("SELECT 'CLZ-' || number FROM tickets WHERE id = ?::uuid", String.class, id);
        byte[] raw = withFiles("9000000003@test.in", "<f4@x>", "Here is the bill",
                new Part("bill.pdf", "application/pdf", pdf(), false));
        raw = new String(raw, StandardCharsets.ISO_8859_1).replace("Subject: Files",
                "Subject: Re: [" + label + "] Question").getBytes(StandardCharsets.ISO_8859_1);
        assertThat(inbound(raw).body()).isEqualTo(Map.of("result", "ADDED"));
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).contains("bill.pdf");
    }

    @Test
    void thirtyFilesAreKeptTheRestNamedAndABrokenFileNeverLosesTheEmail() throws Exception {
        support("9800000001", "Neha");
        List<Part> parts = new ArrayList<>();
        for (int i = 1; i <= 32; i++) {
            parts.add(new Part("bill" + i + ".pdf", "application/pdf",
                    ("%PDF-1.4\n% bill " + i + "\n").getBytes(StandardCharsets.UTF_8), false));
        }
        emailTicket("vikram@gmail.com", null, "Files", "My bills");
        byte[] raw = answering("CLZ-1001", withFiles("vikram@gmail.com", "<many@x>", "All my bills",
                parts.toArray(new Part[0])));
        // and a part in an encoding nobody can decode
        raw = new String(raw, StandardCharsets.UTF_8).replace("--b1--", "--b1\r\nContent-Type: image/jpeg; "
                + "name=\"x.jpg\"\r\nContent-Disposition: attachment; filename=\"x.jpg\"\r\n"
                + "Content-Transfer-Encoding: x-made-up\r\n\r\nabc\r\n--b1--").getBytes(StandardCharsets.UTF_8);
        assertThat(inbound(raw).body()).isEqualTo(Map.of("result", "ADDED"));
        assertThat(count("ticket_message_files")).isEqualTo(30);
        assertThat(jdbc.queryForObject("SELECT sum(attachments) FROM ticket_messages", Integer.class)).isEqualTo(3);
        assertThat(lastBody()).endsWith("(Only in the email: bill31.pdf, bill32.pdf, x.jpg)");
    }

    @Test
    void aReplyQuotingOurEmailDoesNotKeepItsPhotoTwice() throws Exception {
        support("9800000001", "Neha");
        byte[] photo = noisyJpeg();
        emailTicket("vikram@gmail.com", null, "Files", "My haircut went wrong");
        inbound(answering("CLZ-1001", withFiles("vikram@gmail.com", "<q1@x>", "Photo of the cut",
                new Part("IMG_1.jpg", "image/jpeg", photo, false))));
        assertThat(count("ticket_message_files")).isEqualTo(1);
        byte[] reply = answering("CLZ-1001", withFiles("vikram@gmail.com", "<q2@x>", "Any news?",
                new Part("IMG_1.jpg", "image/jpeg", photo, true)));
        assertThat(inbound(reply).body()).isEqualTo(Map.of("result", "ADDED"));
        assertThat(count("ticket_message_files")).isEqualTo(1);
    }

    @Test
    void deletingTheAccountDeletesTheFilesItEmailed() throws Exception {
        String id = ask(customer, "Question about my booking");
        String label = jdbc.queryForObject("SELECT 'CLZ-' || number FROM tickets WHERE id = ?::uuid", String.class, id);
        String raw = new String(withFiles("9000000003@test.in", "<u1@x>", "My ID card",
                new Part("id.pdf", "application/pdf", pdf(), false)), StandardCharsets.UTF_8)
                .replace("Subject: Files", "Subject: Re: [" + label + "] Question");
        inbound(raw.getBytes(StandardCharsets.UTF_8));
        assertThat(count("ticket_message_files WHERE removed_at IS NULL")).isEqualTo(1);
        deletion.accountDeleted(customer, CLOCK.instant());
        assertThat(count("ticket_message_files WHERE removed_at IS NULL")).isZero();
    }

    @Test
    void tenBigEmailsAnHourAreReadForOneTicketAndTheRestAreLeftInTheInbox() throws Exception {
        support("9800000001", "Neha");
        emailTicket("vikram@gmail.com", null, "Files", "My haircut went wrong");
        emailTicket("meena@gmail.com", null, "Files", "The price was wrong");
        // Anyone can write his address and number; only the whole email proves who sent it
        for (int i = 1; i <= 9; i++) {
            String key = parked("forged" + i, "vikram@gmail.com", "CLZ-1001", false);
            assertThat(truncatedInbound(bigHeaders("vikram@gmail.com", "CLZ-1001", "<forged" + i + "@x>", key)).body())
                    .isEqualTo(Map.of("result", "IGNORED"));
            assertThat(count("file_deletions WHERE storage_key = '" + key + "'")).isEqualTo(1);   // never left behind
        }
        // The tenth is his own, and is read; the eleventh isn't, though it is his too: it is in the support inbox
        String tenth = parked("tenth", "vikram@gmail.com", "CLZ-1001", true);
        assertThat(truncatedInbound(bigHeaders("vikram@gmail.com", "CLZ-1001", "<tenth@x>", tenth)).body())
                .isEqualTo(Map.of("result", "ADDED"));
        String his = parked("his", "vikram@gmail.com", "CLZ-1001", true);
        assertThat(truncatedInbound(bigHeaders("vikram@gmail.com", "CLZ-1001", "<his@x>", his)).body())
                .isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("file_deletions WHERE storage_key = '" + his + "'")).isEqualTo(1);
        // Another ticket's are read, and his an hour later
        String hers = parked("hers", "meena@gmail.com", "CLZ-1002", true);
        assertThat(truncatedInbound(bigHeaders("meena@gmail.com", "CLZ-1002", "<hers@x>", hers)).body())
                .isEqualTo(Map.of("result", "ADDED"));
        redis.delete("rl:inbound-big:1001");
        String later = parked("later", "vikram@gmail.com", "CLZ-1001", true);
        assertThat(truncatedInbound(bigHeaders("vikram@gmail.com", "CLZ-1001", "<later@x>", later)).body())
                .isEqualTo(Map.of("result", "ADDED"));
        assertThat(count("ticket_messages")).isEqualTo(5);
    }

    /** A whole email parked as the worker parks it; its key. */
    private String parked(String id, String from, String number, boolean proven) {
        byte[] whole = answering(number, withFiles(from, "<" + id + "@x>", "The whole of it"));
        if (!proven) {
            whole = new String(whole, StandardCharsets.UTF_8).replaceFirst("ARC-Authentication-Results: [^\r]*\r\n", "")
                    .getBytes(StandardCharsets.UTF_8);
        }
        String key = "inbound/" + UUID.randomUUID() + ".eml";
        storage.put(key, new java.io.ByteArrayInputStream(whole), whole.length, "message/rfc822");
        return key;
    }

    private static byte[] bigHeaders(String from, String number, String messageId, String key) {
        return ("From: " + from + "\r\nSubject: Re: [" + number + "] Files\r\nMessage-ID: " + messageId
                + "\r\nX-Clozest-Raw: " + key + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aSupportEmailWhoseCopyFailedIsStillTakenAndTheSuperAdminsAreToldOnceAnHour() {
        support("9800000001", "Neha");
        jdbc.update("UPDATE users SET email = 'prem@test.in', email_verified_at = now() WHERE id = ?", boss);
        emailTicket("vikram@gmail.com", null, "Hi", "My haircut went wrong");
        CapturingSenders.ALERTS.clear();
        byte[] raw = email("vikram@gmail.com", "", "Re: [CLZ-1001] Hi", "One more thing", "<copy1@x>");
        assertThat(copyFailed(raw, true).status()).isEqualTo(403);   // not from our worker: nobody is alarmed
        assertThat(copyFailed(raw, false).body()).isEqualTo(Map.of("result", "ADDED"));
        // The sender's server tries again, as the worker asked: the reply is there once
        assertThat(copyFailed(raw, false).body()).isEqualTo(Map.of("result", "DUPLICATE"));
        awaitInboxAlerts(1);
        assertThat(inboxAlerts()).singleElement().satisfies(e -> {
            assertThat(e.subject()).endsWith("one support email's copy failed");
            assertThat(e.body()).contains("One support email couldn't be copied").doesNotContain("reach nobody")
                    .doesNotContain("vikram").doesNotContain("One more thing");
        });
        assertThat(redis.opsForValue().get("rl:security-alert:SUPPORT_INBOX")).isEqualTo("2");   // one email, one only counted
        assertThat(count("ticket_messages")).isEqualTo(2);

        // A second different email, also one that answers nothing: still no stronger words; the third: the inbox is down
        assertThat(copyFailed(email("a@gmail.com", "", "Hello", "Hi", "<copy2@x>"), false).status()).isEqualTo(200);
        assertThat(redis.hasKey("rl:security-alert:SUPPORT_INBOX_DOWN")).isFalse();
        assertThat(copyFailed(email("b@gmail.com", "", "Hello", "Hi", "<copy3@x>"), false).status()).isEqualTo(200);
        assertThat(copyFailed(email("c@gmail.com", "", "Hello", "Hi", "<copy4@x>"), false).status()).isEqualTo(200);
        awaitInboxAlerts(2);
        assertThat(inboxAlerts()).hasSize(2);
        assertThat(inboxAlerts().get(1).subject()).endsWith("support emails aren't reaching the support inbox");
        assertThat(inboxAlerts().get(1).body()).contains("At least 3 different support emails", "reach nobody");
    }

    private static void awaitInboxAlerts(int many) {
        long until = System.currentTimeMillis() + 5_000;
        while (inboxAlerts().size() < many && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
    }

    private static List<CapturingSenders.Email> inboxAlerts() {
        return CapturingSenders.ALERTS.stream().filter(e -> e.to().equals("prem@test.in")
                && e.subject().contains("support email")).toList();
    }

    private Reply copyFailed(byte[] raw, boolean forged) {
        long ts = CLOCK.instant().getEpochSecond();
        return http.post().uri("/helpdesk/inbound").contentType(MediaType.parseMediaType("message/rfc822"))
                .headers(h -> {
                    h.set("X-Helpdesk-Timestamp", String.valueOf(ts));
                    h.set("X-Helpdesk-Signature", forged ? "00" : sign(ts, raw));
                    h.set("X-Helpdesk-Copy-Failed", "1");
                }).body(raw).exchange((rq, res) -> read(res));
    }

    @Test
    void aSmallEmailNamingAParkedKeyIsReadAsItIs() throws Exception {
        support("9800000001", "Neha");
        String key = "inbound/" + UUID.randomUUID() + ".eml";
        byte[] other = withFiles("someone@gmail.com", "<p0@x>", "Not yours", new Part("a.pdf", "application/pdf",
                pdf(), false));
        storage.put(key, new java.io.ByteArrayInputStream(other), other.length, "message/rfc822");
        emailTicket("vikram@gmail.com", null, "Hi", "My haircut went wrong");
        // A sender's own X-Clozest-Raw in an email posted whole is never followed, even if marked truncated
        byte[] forged = ("ARC-Authentication-Results: i=1; mx.cloudflare.net; dmarc=pass header.from=gmail.com\r\n"
                + "From: vikram@gmail.com\r\nSubject: Re: [CLZ-1001] Hi\r\nMessage-ID: <p1@x>\r\nX-Clozest-Raw: " + key
                + "\r\n\r\nHello").getBytes(StandardCharsets.UTF_8);
        assertThat(truncatedInbound(forged).body()).isEqualTo(Map.of("result", "IGNORED"));
        assertThat(count("ticket_messages")).isEqualTo(1);
        assertThat(count("ticket_message_files")).isZero();
        assertThat(count("file_deletions WHERE storage_key = '" + key + "'")).isZero();   // never read
    }

    private record Part(String name, String type, byte[] bytes, boolean inline) {
    }

    /** A proven multipart email from {@code from} with these files. */
    private static byte[] withFiles(String from, String messageId, String text, Part... parts) {
        String domain = from.substring(from.indexOf('@') + 1);
        StringBuilder raw = new StringBuilder("ARC-Authentication-Results: i=1; mx.cloudflare.net; dkim=pass header.d="
                + domain + "; dmarc=pass header.from=" + domain + "\r\nFrom: " + from
                + "\r\nTo: support@clozest.in\r\nSubject: Files\r\nMessage-ID: " + messageId
                + "\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=\"b1\"\r\n\r\n--b1\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n" + text + "\r\n");
        int n = 0;
        for (Part p : parts) {
            raw.append("--b1\r\nContent-Type: ").append(p.type()).append("; name=\"").append(p.name())
                    .append("\"\r\nContent-Disposition: ").append(p.inline() ? "inline" : "attachment")
                    .append("; filename=\"").append(p.name()).append("\"\r\n")
                    .append(p.inline() ? "Content-ID: <c" + (n++) + "@x>\r\n" : "")
                    .append("Content-Transfer-Encoding: base64\r\n\r\n")
                    .append(java.util.Base64.getMimeEncoder().encodeToString(p.bytes())).append("\r\n");
        }
        raw.append("--b1--\r\n");
        return raw.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** The same email as a reply about this ticket (its number in the subject). */
    private static byte[] answering(String number, byte[] email) {
        return new String(email, StandardCharsets.UTF_8).replace("Subject: Files", "Subject: Re: [" + number
                + "] Files").getBytes(StandardCharsets.UTF_8);
    }

    private Reply truncatedInbound(byte[] headers) {
        long ts = CLOCK.instant().getEpochSecond();
        Reply r = http.post().uri("/helpdesk/inbound").contentType(MediaType.parseMediaType("message/rfc822"))
                .headers(h -> {
                    h.set("X-Helpdesk-Timestamp", String.valueOf(ts));
                    h.set("X-Helpdesk-Signature", sign(ts, headers));
                    h.set("X-Helpdesk-Truncated", "1");
                }).body(headers).exchange((rq, res) -> read(res));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r;
    }

    private static byte[] noisyJpeg() throws java.io.IOException {
        java.awt.image.BufferedImage noisy = new java.awt.image.BufferedImage(300, 200,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.util.Random random = new java.util.Random(3);
        for (int x = 0; x < 300; x++) {
            for (int y = 0; y < 200; y++) {
                noisy.setRGB(x, y, random.nextInt());
            }
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(noisy, "jpeg", out);
        return out.toByteArray();
    }

    private static byte[] video() {
        byte[] video = new byte[4096];
        System.arraycopy(new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'}, 0, video, 0, 12);
        return video;
    }

    private Reply upload(byte[] bytes, String name, UUID who) {
        org.springframework.util.LinkedMultiValueMap<String, Object> parts =
                new org.springframework.util.LinkedMultiValueMap<>();
        parts.add("file", new org.springframework.core.io.ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return name;
            }
        });
        return http.post().uri("/files/ticket").headers(h -> h.setBearerAuth(token(who)))
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).exchange((rq, res) -> read(res));
    }

    private static int putTo(String url, byte[] bytes, String contentType) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(url)).header("Content-Type", contentType)
                        .PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
                java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static byte[] jpeg() throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(40, 30,
                java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return out.toByteArray();
    }

    private static byte[] pdf() {
        return "%PDF-1.4\n1 0 obj << >> endobj\ntrailer << >>\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
    }

    // ---------------- "New ticket from an email" (scenarios section 17) ----------------

    @Test
    void aTicketFromAnEmailIsCheckedFieldByField() {
        UUID neha = support("9800000001", "Neha");
        Map<String, Object> good = emailForm("vikram@gmail.com", "", "Vikram S", "Refund", "Where is my refund?");
        for (Object[] bad : new Object[][] {
                {"email", ""}, {"email", "vikram"}, {"email", "a@b"}, {"email", "two@@gmail.com"},
                {"email", "Vikram <vikram@gmail.com>"}, {"phone", "12345"}, {"phone", "+1 415 555 0100"},
                {"name", " "}, {"message", "x"}, {"arrivedAt", NOW.plus(Duration.ofMinutes(10)).toString()},
                {"arrivedAt", NOW.minus(Duration.ofDays(7)).minus(Duration.ofMinutes(1)).toString()}}) {
            Map<String, Object> form = new HashMap<>(good);
            form.put("requestId", UUID.randomUUID().toString());
            form.put((String) bad[0], bad[1]);
            Reply r = post("/admin/tickets/from-email", form, neha);
            assertThat(r.status()).as(bad[0] + "=" + bad[1]).isEqualTo(400);
            assertThat(field(r.body(), "code")).isEqualTo("VALIDATION_FAILED");
            assertThat(((Map<?, ?>) field(r.body(), "details")).keySet().stream().map(String::valueOf).toList())
                    .as(r.text()).contains((String) bad[0]);
        }
        Map<String, Object> noId = new HashMap<>(good);
        noId.remove("requestId");
        assertThat(post("/admin/tickets/from-email", noId, neha).status()).isEqualTo(400);
        // "Email arrived at" is required
        Map<String, Object> noTime = new HashMap<>(good);
        noTime.put("requestId", UUID.randomUUID().toString());
        noTime.remove("arrivedAt");
        Reply untimed = post("/admin/tickets/from-email", noTime, neha);
        assertThat(untimed.status()).isEqualTo(400);
        assertThat(untimed.text()).contains("arrivedAt");
        // Their own account's phone, confirmed: someone else makes it (it would go to someone else, out of reach)
        Map<String, Object> own = new HashMap<>(good);
        own.put("requestId", UUID.randomUUID().toString());
        own.put("phone", "9800000001");
        own.put("phoneConfirmed", true);
        assertThat(field(post("/admin/tickets/from-email", own, neha).body(), "code")).isEqualTo("OWN_TICKET");
        assertThat(count("tickets")).isZero();
        // Only people who handle tickets: a field agent or a customer gets 404 (as every ticket page)
        assertThat(post("/admin/tickets/from-email", good, customer).status()).isIn(403, 404);
        // The address in any case, spaces around it: kept as typed, lower case; a +91 mobile with spaces is fine
        good.put("email", "  Vikram@Gmail.com ");
        good.put("phone", "+91 98765 43210");
        Reply ok = post("/admin/tickets/from-email", good, neha);
        assertThat(ok.status()).as(ok.text()).isEqualTo(201);
        assertThat(field(ok.body(), "requesterEmail")).isEqualTo("vikram@gmail.com");
        assertThat(field(field(ok.body(), "ticket"), "requesterPhone")).isEqualTo("+91 98765 43210");
    }

    @Test
    void anEmailWithNoPhoneIsAnsweredByHandAndTracksTheAcknowledgementAndDueBy() {
        UUID neha = support("9800000001", "Neha");
        support("9800000002", "Ravi");
        Reply made = post("/admin/tickets/from-email", emailForm("vikram@gmail.com", null, "Vikram S", "",
                "The barber cut my hair too short.\nI want a refund."), neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        Object ticket = field(made.body(), "ticket");
        String id = (String) field(ticket, "id");
        assertThat(field(ticket, "number")).isEqualTo("CLZ-1001");
        assertThat(field(ticket, "source")).isEqualTo("EMAIL_MANUAL");
        assertThat(field(ticket, "subject")).isEqualTo("The barber cut my hair too short. I want a refund.");
        assertThat(field(ticket, "requester")).isEqualTo("Vikram S");
        assertThat(field(ticket, "assigneeName")).isEqualTo("Neha");   // whoever made it, not the usual rule
        // Its 24 hours and 7 days count from when the email arrived (an hour before it was typed in)
        assertThat(Instant.parse((String) field(ticket, "createdAt"))).isEqualTo(ARRIVED);
        assertThat(Instant.parse((String) field(((List<?>) field(made.body(), "messages")).get(0), "at")))
                .isEqualTo(ARRIVED);
        assertThat(Instant.parse((String) field(ticket, "dueBy"))).isEqualTo(ARRIVED.plus(Duration.ofDays(7)));
        assertThat(field(ticket, "notAcknowledged")).isEqualTo(true);   // nothing is sent to them from here
        // The acknowledgement to copy: the number and the Due by day (19 Nov in India), in English (no language known)
        List<?> ack = (List<?>) field(made.body(), "manualAck");
        assertThat(ack).hasSize(1);
        assertThat(field(ack.get(0), "language")).isEqualTo("en");
        assertThat((String) field(ack.get(0), "text")).contains("CLZ-1001")
                .contains("We'll resolve it by 19 November 2026");
        // For a call or a letter: the same without "reply to this email"
        assertThat((String) field(ack.get(0), "callText")).endsWith("We'll resolve it by 19 November 2026.\n\n"
                + "What we wrote down:\n> The barber cut my hair too short.\n> I want a refund.").doesNotContain("reply");
        assertThat(field(made.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat(field(made.body(), "requesterId")).isNull();
        assertThat(field(made.body(), "matchedByWhatsApp")).isEqualTo(false);
        assertThat(field(made.body(), "senderVerified")).isEqualTo(true);   // no "not proven" banner
        assertThat(strings(((List<?>) field(made.body(), "events")).stream().map(e -> field(e, "event")).toList()))
                .contains("CREATED", "ASSIGNED", "ACK_BY_HAND");
        assertThat(count("ticket_emails")).isZero();
        assertThat(count("ticket_whatsapp")).isZero();
        // In the due-soon view after 5 days, overdue after 7
        CLOCK.set(NOW.plus(Duration.ofDays(4)));
        assertThat((List<?>) get("/admin/tickets?view=DUE_SOON", neha).body()).isEmpty();
        CLOCK.set(NOW.plus(Duration.ofDays(6)));
        assertThat((List<?>) get("/admin/tickets?view=DUE_SOON", neha).body()).hasSize(1);
        CLOCK.set(NOW.plus(Duration.ofDays(8)));
        assertThat((List<?>) get("/admin/tickets?view=OVERDUE", neha).body()).hasSize(1);
        // Support's reply is kept on the ticket (they send it themselves); it doesn't clear "Not acknowledged"
        Reply replied = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999,
                "body", "We have refunded it."), neha);
        assertThat(replied.status()).as(replied.text()).isEqualTo(200);
        assertThat(field(field(replied.body(), "ticket"), "status")).isEqualTo("WAITING");
        assertThat(field(field(replied.body(), "ticket"), "notAcknowledged")).isEqualTo(true);
        // "I've sent the acknowledgement" does (once; again changes nothing); someone it isn't given to: 404
        UUID ravi = userIdOf("9800000002");
        assertThat(post("/admin/tickets/" + id + "/acknowledged", Map.of(), ravi).status()).isEqualTo(404);
        Reply acked = post("/admin/tickets/" + id + "/acknowledged", Map.of(), neha);
        assertThat(acked.status()).as(acked.text()).isEqualTo(200);
        assertThat(field(field(acked.body(), "ticket"), "notAcknowledged")).isEqualTo(false);
        assertThat(post("/admin/tickets/" + id + "/acknowledged", Map.of(), neha).status()).isEqualTo(200);
        assertThat(count("ticket_events WHERE event = 'ACK_SENT_BY_HAND'")).isEqualTo(1);
        assertThat(replied.text()).contains("Kept here, to send by hand (email or call)");
        assertThat(count("ticket_emails")).isZero();
        assertThat(emailJob.runOnce()).isZero();
        // Files can't reach them from here
        String file = (String) field(upload(pdf(), "refund.pdf", neha).body(), "id");
        Map<String, Object> withFile = new HashMap<>();
        withFile.put("seenSeq", 999_999);
        withFile.put("body", "The receipt.");
        withFile.put("fileIds", List.of(file));
        Reply refused = post("/admin/tickets/" + id + "/reply", withFile, neha);
        assertThat(refused.status()).isEqualTo(400);
        assertThat(field(refused.body(), "code")).isEqualTo("FILES_NEED_APP");
        // Found by their address
        assertThat((List<?>) get("/admin/tickets/search?q=VIKRAM@gmail.com", neha).body()).hasSize(1);
    }

    @Test
    void aPhoneThatIsAnAccountsLinksTheTicketAndTheReplyIsInTheirAppNotEmailed() {
        UUID neha = support("9800000001", "Neha");
        Map<String, Object> confirmed = emailForm("someone@yahoo.com", "090000 00003", "Asha", "Booking",
                "My booking at Glow was cancelled.");
        confirmed.put("phoneConfirmed", true);
        Reply made = post("/admin/tickets/from-email", confirmed, neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        assertThat(field(made.body(), "requesterId")).isEqualTo(customer.toString());
        assertThat(field(made.body(), "matchedByWhatsApp")).isEqualTo(true);   // by the number only
        assertThat(field(field(made.body(), "ticket"), "requester")).isEqualTo("Asha Rao");   // the account's name
        assertThat(field(made.body(), "replyVia")).isEqualTo("APP");   // WhatsApp is off here
        // Her own ticket in My requests, with her words; it doesn't use up her own new-ticket limit
        Reply mine = get("/helpdesk/tickets/" + id, customer);
        assertThat(mine.status()).isEqualTo(200);
        assertThat(mine.text()).contains("My booking at Glow was cancelled.");
        for (int i = 0; i < 3; i++) {
            ask(customer, "My own question number " + i);
        }
        // The reply: in her app and a push, never emailed (not even to her verified email)
        Reply replied = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999,
                "body", "We have rebooked you."), neha);
        assertThat(replied.status()).as(replied.text()).isEqualTo(200);
        assertThat(field(field(replied.body(), "ticket"), "notAcknowledged")).isEqualTo(true);   // until "I've sent…"
        assertThat(count("ticket_emails WHERE ticket_id = '" + id + "'")).isZero();
        assertThat(count("notification_jobs WHERE type = 'CUSTOMERHELP_REPLIED' AND channel = 'PUSH' "
                + "AND status <> 'CANCELLED' AND user_id = '" + customer + "'")).isEqualTo(1);
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).contains("We have rebooked you.");
        // A phone that is nobody's: a ticket with no account, answered by hand while WhatsApp is off
        Reply guest = post("/admin/tickets/from-email", emailForm("ravi@gmail.com", "9123456789", "Ravi", "",
                "Please call me back"), neha);
        assertThat(field(guest.body(), "requesterId")).isNull();
        assertThat(field(guest.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat(field(field(guest.body(), "ticket"), "requesterPhone")).isEqualTo("+91 91234 56789");
        assertThat((List<?>) get("/admin/tickets/search?q=91234 56789", neha).body()).hasSize(1);
    }

    @Test
    void theEmailsAttachmentsGoWithItsMessageAndAreSeenInTheirApp() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String photo = (String) field(upload(jpeg(), "IMG_2041.jpg", neha).body(), "id");
        String bill = (String) field(upload(pdf(), "bill.pdf", neha).body(), "id");
        Map<String, Object> form = emailForm("asha@gmail.com", "9000000003", "Asha", "Photos", "Photos attached.");
        form.put("phoneConfirmed", true);
        form.put("fileIds", List.of(photo, bill));
        Reply made = post("/admin/tickets/from-email", form, neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        List<?> files = (List<?>) field(((List<?>) field(made.body(), "messages")).get(0), "files");
        assertThat(files).hasSize(2);
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).contains("IMG_2041.jpg").contains("bill.pdf");
        // A file sent already can't go on a second ticket; someone else's upload isn't found
        Map<String, Object> again = emailForm("asha@gmail.com", null, "Asha", "", "Again with the photo");
        again.put("fileIds", List.of(photo));
        Reply twice = post("/admin/tickets/from-email", again, neha);
        assertThat(twice.status()).isEqualTo(409);
        assertThat(field(twice.body(), "code")).isEqualTo("FILE_ALREADY_SENT");
        String hers = (String) field(upload(pdf(), "hers.pdf", customer).body(), "id");
        again.put("requestId", UUID.randomUUID().toString());
        again.put("fileIds", List.of(hers));
        assertThat(field(post("/admin/tickets/from-email", again, neha).body(), "code")).isEqualTo("FILE_NOT_FOUND");
        assertThat(count("tickets")).isEqualTo(1);   // nothing half-made
    }

    @Test
    void theSameFormSentTwiceIsOneTicketAndManyAtOnceEachGetTheirOwnNumber() throws Exception {
        UUID neha = support("9800000001", "Neha");
        UUID ravi = support("9800000002", "Ravi");
        Map<String, Object> form = emailForm("vikram@gmail.com", null, "Vikram", "Hi", "A question by email");
        Reply first = post("/admin/tickets/from-email", form, neha);
        Reply second = post("/admin/tickets/from-email", form, neha);
        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(200);
        assertThat(field(field(second.body(), "ticket"), "id")).isEqualTo(field(field(first.body(), "ticket"), "id"));
        // The same form id with an edited field: refused, naming the ticket it made, never a silent old ticket
        for (String[] edit : new String[][] {{"message", "A different question"}, {"subject", "Other"},
                {"phone", "9123456789"}, {"arrivedAt", NOW.minus(Duration.ofHours(3)).toString()}}) {
            Map<String, Object> edited = new HashMap<>(form);
            edited.put(edit[0], edit[1]);
            Reply reused = post("/admin/tickets/from-email", edited, neha);
            assertThat(reused.status()).as(edit[0]).isEqualTo(409);
            assertThat(field(reused.body(), "code")).isEqualTo("REQUEST_REUSED");
            assertThat(reused.text()).contains("CLZ-1001");
        }
        assertThat(count("tickets")).isEqualTo(1);
        // Someone else's form id: not shown to a support person it isn't given to
        assertThat(post("/admin/tickets/from-email", form, ravi).status()).isEqualTo(404);
        // A double tap at once, and two support people making 20 tickets together: one each, numbers never shared
        Map<String, Object> tapped = emailForm("tap@gmail.com", null, "Tap", "", "Double tapped send");
        List<CompletableFuture<Reply>> all = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            all.add(CompletableFuture.supplyAsync(() -> post("/admin/tickets/from-email", tapped, neha)));
        }
        for (int i = 0; i < 20; i++) {
            UUID who = i % 2 == 0 ? neha : ravi;
            Map<String, Object> f = emailForm("p" + i + "@gmail.com", null, "Person " + i, "", "Email number " + i);
            all.add(CompletableFuture.supplyAsync(() -> post("/admin/tickets/from-email", f, who)));
        }
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<Reply> f : all) {
            statuses.add(f.get(60, TimeUnit.SECONDS).status());
        }
        assertThat(statuses.subList(0, 4)).containsOnly(200, 201).contains(201);
        assertThat(statuses.subList(0, 4).stream().filter(x -> x == 201).count()).isEqualTo(1);
        assertThat(statuses.subList(4, 24)).containsOnly(201);
        assertThat(count("tickets")).isEqualTo(22);
        assertThat(count("(SELECT DISTINCT number FROM tickets) n")).isEqualTo(22);
        assertThat(count("tickets WHERE assignee_id = '" + ravi + "'")).isEqualTo(10);
    }

    @Test
    void theAppsCantMakeATicketOfAnotherSource() {
        support("9800000001", "Neha");
        for (String app : List.of("EMAIL", "EMAIL_MANUAL", "WHATSAPP")) {
            Reply r = post("/helpdesk/tickets", Map.of("app", app, "message", "Pretending to be another source"),
                    customer);
            assertThat(r.status()).as(app).isEqualTo(400);
        }
        assertThat(count("tickets")).isZero();
    }

    @Test
    void anEmailNamingATicketMadeByHandJoinsItAndNothingIsEmailedBack() {
        UUID neha = support("9800000001", "Neha");
        Reply made = post("/admin/tickets/from-email", emailForm("vikram@gmail.com", null, "Vikram S", "",
                "He called about a wrong charge on his booking."), neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        // Support sent the acknowledgement by hand with the number in the subject; his answer comes in by the worker
        assertThat(inbound(email("Vikram@Gmail.com", "Vikram", "Re: [CLZ-1001] Your complaint",
                "Here is the receipt number: 4471", "<v1@mail.test>")).body()).isEqualTo(Map.of("result", "ADDED"));
        Reply detail = get("/admin/tickets/" + id, neha);
        List<?> messages = (List<?>) field(detail.body(), "messages");
        assertThat(messages).hasSize(2);
        assertThat(field(messages.get(1), "body")).isEqualTo("Here is the receipt number: 4471");
        assertThat(field(field(detail.body(), "ticket"), "source")).isEqualTo("EMAIL_MANUAL");
        // Still answered by hand: an address typed in is never emailed by itself
        assertThat(field(detail.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat(count("ticket_emails")).isZero();
        assertThat(count("tickets")).isEqualTo(1);
    }

    @Test
    void aPhoneAloneIsEnoughForACallOrALetterButOneOfTheTwoIsNeeded() {
        UUID neha = support("9800000001", "Neha");
        // Neither an address nor a phone: refused on the email field
        Reply neither = post("/admin/tickets/from-email", emailForm("", "", "Ravi", "", "He called about a refund"),
                neha);
        assertThat(neither.status()).isEqualTo(400);
        assertThat(((Map<?, ?>) field(neither.body(), "details")).keySet().stream().map(String::valueOf).toList())
                .contains("email");
        // A phone alone, not confirmed: no address, not linked, answered by hand (call them)
        Reply call = post("/admin/tickets/from-email", emailForm(null, "9123456789", "Ravi", "",
                "He called: the salon charged him twice."), neha);
        assertThat(call.status()).as(call.text()).isEqualTo(201);
        String id = (String) field(field(call.body(), "ticket"), "id");
        assertThat(field(call.body(), "requesterEmail")).isNull();
        assertThat(field(call.body(), "requesterId")).isNull();
        assertThat(field(call.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat((List<?>) field(call.body(), "manualAck")).isNotEmpty();
        Reply kept = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999, "body", "Refunded."), neha);
        assertThat(kept.status()).as(kept.text()).isEqualTo(200);
        assertThat(count("ticket_emails")).isZero();
        // A phone alone, confirmed as an account's: linked, as with an address
        Map<String, Object> confirmed = emailForm("  ", "9000000003", "Asha", "", "She called about her booking.");
        confirmed.put("phoneConfirmed", true);
        Reply linked = post("/admin/tickets/from-email", confirmed, neha);
        assertThat(linked.status()).as(linked.text()).isEqualTo(201);
        assertThat(field(linked.body(), "requesterId")).isEqualTo(customer.toString());
        assertThat(field(linked.body(), "replyVia")).isEqualTo("APP");
    }

    /** The "New ticket from an email" form as the admin website sends it (a new request id). */
    private static Map<String, Object> emailForm(String email, String phone, String name, String subject,
                                                 String message) {
        Map<String, Object> m = new HashMap<>();
        m.put("requestId", UUID.randomUUID().toString());
        if (email != null) {
            m.put("email", email);
        }
        if (phone != null) {
            m.put("phone", phone);
        }
        m.put("name", name);
        m.put("subject", subject);
        m.put("message", message);
        m.put("arrivedAt", ARRIVED.toString());
        return m;
    }

    /** When the emails in these tests arrived: an hour before support typed them in. */
    static final Instant ARRIVED = NOW.minus(Duration.ofHours(1));

    private UUID userIdOf(String phone) {
        return jdbc.queryForObject("SELECT id FROM users WHERE phone = ?", UUID.class, phone);
    }

    @Test
    void aTypedPhoneThatIsntConfirmedNeverLinksTheTicketNorShowsTheEmailToThatAccount() {
        UUID neha = support("9800000001", "Neha");
        // Asha's phone typed from someone else's email, not confirmed: not hers, nothing in her app
        Reply made = post("/admin/tickets/from-email", emailForm("someone@yahoo.com", "9000000003", "Someone",
                "Private", "My private complaint about a salon."), neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        assertThat(field(made.body(), "requesterId")).isNull();
        assertThat(field(made.body(), "matchedByWhatsApp")).isEqualTo(false);
        assertThat(field(made.body(), "phoneConfirmed")).isEqualTo(false);
        assertThat(field(made.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat((List<?>) field(made.body(), "profile")).isEmpty();
        assertThat(field(field(made.body(), "ticket"), "requester")).isEqualTo("Someone");
        assertThat(field(field(made.body(), "ticket"), "requesterPhone")).isEqualTo("+91 90000 00003");
        assertThat(get("/helpdesk/tickets/" + id, customer).status()).isEqualTo(404);
        assertThat(get("/helpdesk/tickets", customer).text()).doesNotContain("Private");
        // The reply stays here, never in her app nor emailed
        assertThat(post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999, "body", "We'll call you."),
                neha).status()).isEqualTo(200);
        assertThat(count("ticket_emails")).isZero();
        assertThat(count("notification_jobs WHERE type = 'CUSTOMERHELP_REPLIED' AND user_id = '" + customer + "'"))
                .isZero();
        // Confirmed: linked to her account, in her app
        Map<String, Object> sure = emailForm("asha@gmail.com", "9000000003", "Asha", "", "My own complaint.");
        sure.put("phoneConfirmed", true);
        Reply linked = post("/admin/tickets/from-email", sure, neha);
        assertThat(field(linked.body(), "requesterId")).isEqualTo(customer.toString());
        assertThat(field(linked.body(), "phoneConfirmed")).isEqualTo(true);
        assertThat(get("/helpdesk/tickets/" + field(field(linked.body(), "ticket"), "id"), customer).status())
                .isEqualTo(200);
    }

    @Test
    void emailArrivedAtIsTheTicketsStartAndAFewMinutesAheadIsReadAsNow() {
        UUID neha = support("9800000001", "Neha");
        Map<String, Object> old = emailForm("a@gmail.com", null, "A", "", "Arrived six days ago");
        old.put("arrivedAt", NOW.minus(Duration.ofDays(6)).toString());
        Reply sixDays = post("/admin/tickets/from-email", old, neha);
        assertThat(sixDays.status()).as(sixDays.text()).isEqualTo(201);
        assertThat(Instant.parse((String) field(field(sixDays.body(), "ticket"), "dueBy")))
                .isEqualTo(NOW.plus(Duration.ofDays(1)));
        assertThat(field(sixDays.body(), "events").toString()).contains("Made by hand (it came in 6 Nov 2026, 12:00)");
        // A browser clock 3 minutes fast: read as now, never a ticket from the future
        Map<String, Object> fast = emailForm("b@gmail.com", null, "B", "", "Arrived just now");
        fast.put("arrivedAt", NOW.plus(Duration.ofMinutes(3)).toString());
        Reply now = post("/admin/tickets/from-email", fast, neha);
        assertThat(now.status()).as(now.text()).isEqualTo(201);
        // (the test clock ticks a little on each read)
        assertThat(Instant.parse((String) field(field(now.body(), "ticket"), "createdAt")))
                .isBetween(NOW, NOW.plusSeconds(5));
        // Six days old: in the list in order of arrival, after the newer one
        List<?> list = (List<?>) get("/admin/tickets", neha).body();
        assertThat(list.stream().map(t -> field(t, "requester")).toList()).containsExactly("B", "A");
    }

    @Test
    void anEmailAboutATicketIsAddedAsTheirMessageOnlyFromTheTicketsOwnAddress() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Please help me with my booking");
        long version = ((Number) field(get("/admin/tickets/" + id, neha).body(), "version")).longValue();
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999, "version", version), neha);
        // From the address on the ticket (any case): their incoming message, but pasted by support, so not proven: not
        // in their app, no author; the ticket opens again
        Reply theirs = post("/admin/tickets/" + id + "/from-email", Map.of("email", "9000000003@TEST.in",
                "message", "Re: [CLZ-1001] It's still not fixed.", "arrivedAt", ARRIVED.toString()), neha);
        assertThat(theirs.status()).as(theirs.text()).isEqualTo(200);
        assertThat(field(field(theirs.body(), "ticket"), "status")).isEqualTo("OPEN");
        List<?> messages = (List<?>) field(theirs.body(), "messages");
        Object pasted = messages.get(messages.size() - 1);
        assertThat(field(pasted, "direction")).isEqualTo("IN");
        assertThat(field(pasted, "senderVerified")).isEqualTo(false);
        assertThat((String) field(pasted, "body")).startsWith("(Pasted by support from an email: sender not proven)")
                .contains("It's still not fixed.");
        assertThat(jdbc.queryForObject("SELECT author_id IS NULL FROM ticket_messages WHERE body LIKE "
                + "'%still not fixed%'", Boolean.class)).isTrue();
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).doesNotContain("It's still not fixed.");
        assertThat(count("ticket_events WHERE event = 'EMAIL_ADDED'")).isEqualTo(1);
        // The same again (a double tap): added once
        post("/admin/tickets/" + id + "/from-email", Map.of("email", "9000000003@test.in",
                "message", "Re: [CLZ-1001] It's still not fixed.", "arrivedAt", ARRIVED.toString()), neha);
        assertThat(count("ticket_messages WHERE ticket_id = '" + id + "' AND body LIKE '%still not fixed%'"))
                .isEqualTo(1);
        // From another address: support's internal note, never in their app, not waiting on us because of it
        Reply other = post("/admin/tickets/" + id + "/from-email", Map.of("email", "stranger@gmail.com",
                "message", "I am writing about CLZ-1001 too.", "arrivedAt", ARRIVED.toString()), neha);
        assertThat(other.status()).as(other.text()).isEqualTo(200);
        List<?> after = (List<?>) field(other.body(), "messages");
        Object note = after.get(after.size() - 1);
        assertThat(field(note, "direction")).isEqualTo("NOTE");
        assertThat(field(note, "author")).isEqualTo("Neha");
        assertThat((String) field(note, "body")).startsWith("Email from stranger@gmail.com (not the address on this "
                + "ticket), arrived 12 Nov 2026, 11:00:").contains("I am writing about CLZ-1001 too.");
        assertThat(get("/helpdesk/tickets/" + id, customer).text()).doesNotContain("writing about");
        assertThat(field(other.body(), "lastIncomingSeq")).isEqualTo(field(theirs.body(), "lastIncomingSeq"));
        // Checked as the form is; someone it isn't given to: 404
        assertThat(post("/admin/tickets/" + id + "/from-email", Map.of("email", "x", "message", "Hello there",
                "arrivedAt", ARRIVED.toString()), neha).status()).isEqualTo(400);
        UUID ravi = support("9800000002", "Ravi");
        assertThat(post("/admin/tickets/" + id + "/from-email", Map.of("email", "a@b.co", "message", "Hello there",
                "arrivedAt", ARRIVED.toString()), ravi).status()).isEqualTo(404);
    }

    // ---------------- super admins ----------------

    @Test
    void theSuperAdminSeesHowManyEachPersonHas() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question one about bookings");
        ask(customer, "Question two about bookings");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        Reply stats = get("/admin/tickets/stats", boss);
        Map<?, ?> row = (Map<?, ?>) ((List<?>) field(stats.body(), "people")).get(0);
        assertThat(row.get("name")).isEqualTo("Neha");
        assertThat(row.get("open")).isEqualTo(1);
        assertThat(row.get("resolved")).isEqualTo(1);
        assertThat(row.get("support")).isEqualTo(true);
        assertThat((List<?>) get("/admin/tickets?assignee=" + neha + "&view=RESOLVED", boss).body()).hasSize(1);
    }

    @Test
    void whenSomeoneLeavesSupportTheirOpenTicketsMoveToTheOthers() {
        UUID neha = support("9800000001", "Neha");
        ask(customer, "Question one about bookings");
        ask(customer, "Question two about bookings");
        UUID ravi = support("9800000002", "Ravi");
        assertThat(delete("/admin/team/" + neha, boss).status()).isEqualTo(204);
        assertThat(open(ravi)).isEqualTo(2);
        assertThat(count("ticket_events WHERE event = 'REASSIGNED'")).isEqualTo(2);

        // The last one leaving: back to Unassigned
        long version = ((Number) field(((List<?>) get("/admin/team", boss).body()).stream()
                .filter(m -> ravi.toString().equals(field(m, "userId"))).findFirst().orElseThrow(), "version"))
                .longValue();
        Map<String, Object> agent = member("9800000002", "ravi@example.com", "Ravi", "FIELD_AGENT",
                List.of("500084"));
        agent.put("version", version);
        assertThat(put("/admin/team/" + ravi, agent, boss).status()).isEqualTo(200);
        assertThat((List<?>) get("/admin/tickets?view=UNASSIGNED", boss).body()).hasSize(2);
    }

    @Test
    void withWhatsAppSwitchedOffRepliesGoExactlyAsBefore() {
        // WHATSAPP_ENABLED is off here (the default): the webhook isn't there, and a reply is emailed as on main
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        Integer webhook = http.post().uri("/helpdesk/whatsapp/webhook").contentType(MediaType.APPLICATION_JSON)
                .body("{}").exchange((rq, res) -> res.getStatusCode().value());
        assertThat(webhook).isEqualTo(404);
        Reply detail = get("/admin/tickets/" + id, neha);
        assertThat(field(detail.body(), "replyVia")).isEqualTo("EMAIL");
        assertThat(field(detail.body(), "whatsapp")).isNull();
        assertThat(post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999, "body", "Fixed."), neha)
                .status()).isEqualTo(200);
        assertThat(count("ticket_emails")).isEqualTo(2);   // the acknowledgement and the reply
        assertThat(count("ticket_whatsapp")).isZero();
        assertThat(field(get("/admin/tickets/whatsapp", neha).body(), "enabled")).isEqualTo(false);
    }

    @Test
    void aDeletedAccountsTicketsForgetTheirAddressAndNothingMoreIsSent() {
        support("9800000001", "Neha");
        String id = ask(customer, "Please delete my data");
        deletion.accountDeleted(customer, NOW);
        // As AuthService.deleteAccount does after the listeners: the account itself is gone (no app to reply in)
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL, name = NULL, email = NULL, "
                + "email_verified_at = NULL WHERE id = ?", customer);
        assertThat(emailJob.runOnce()).isZero();
        Reply detail = get("/admin/tickets/" + id, boss);
        assertThat(field(detail.body(), "requesterEmail")).isNull();
        Reply r = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", 999_999, "body", "Done"), boss);
        assertThat(field(r.body(), "code")).isEqualTo("REQUESTER_GONE");
        assertThat(post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), boss).status()).isEqualTo(200);
    }

    // ---------------- "Write to us" adds to the open request (apps), and moving a message to a new ticket -------

    @Test
    void theOpenRequestsListGivesEveryOpenOneWithWhereItCameFromBeyondTheLatestThirty() {
        Instant base = Instant.parse("2026-11-01T10:00:00Z");
        String[] sources = {"CUSTOMER", "PARTNER", "WHATSAPP", "EMAIL", "EMAIL_MANUAL"};
        for (int i = 0; i < 37; i++) {
            java.sql.Timestamp at = java.sql.Timestamp.from(base.plusSeconds(i * 60L));
            jdbc.update("INSERT INTO tickets (id, source, status, subject, requester_id, requester_email, created_at, "
                    + "updated_at, last_message_at) VALUES (?, ?, ?, ?, ?, 'asha@x.in', ?, ?, ?)", UUID.randomUUID(),
                    sources[i % sources.length], i >= 35 ? "RESOLVED" : i % 2 == 0 ? "OPEN" : "WAITING",
                    "Question " + i, customer, at, at, at);
        }
        UUID other = person("9000000005");
        jdbc.update("INSERT INTO tickets (id, source, status, subject, requester_id, created_at, updated_at, "
                + "last_message_at) VALUES (?, 'CUSTOMER', 'OPEN', 'Not hers', ?, now(), now(), now())",
                UUID.randomUUID(), other);

        List<?> open = (List<?>) get("/helpdesk/tickets?open=true", customer).body();
        assertThat(open).hasSize(35);   // every open one, not only the latest 30; the resolved and others' left out
        assertThat(field(open.get(0), "subject")).isEqualTo("Question 34");   // newest sent first
        assertThat(field(open.get(34), "subject")).isEqualTo("Question 0");
        assertThat(open.stream().map(x -> field(x, "source")).distinct().toList())
                .containsExactlyInAnyOrder((Object[]) sources);
        assertThat(field(open.get(0), "dueBy")).isNotNull();
        assertThat((List<?>) get("/helpdesk/tickets", customer).body()).hasSize(30);   // My requests as before
        assertThat(field(((List<?>) get("/helpdesk/tickets", customer).body()).get(0), "source")).isNotNull();
    }

    @Test
    void addingToARequestResolvedMoreThanAWeekAgoIsRefusedAndAMalformedSendIsRefusedBeforeAnythingElse() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(6));
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "It happened again"), customer)
                .status()).isEqualTo(200);   // within the week: opened again
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(7).plusMinutes(1));
        Reply closed = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "And again"), customer);
        assertThat(closed.status()).as(closed.text()).isEqualTo(409);
        assertThat(field(closed.body(), "code")).isEqualTo("TICKET_CLOSED");
        assertThat(count("ticket_messages WHERE body = 'And again'")).isZero();

        // 400 before 404: a bad send to someone else's request says what is wrong with it, never whose it is
        UUID other = person("9000000005");
        Reply bad = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "x"), other);
        assertThat(bad.status()).isEqualTo(400);
        Reply badAbout = post("/helpdesk/tickets/" + id + "/messages",
                Map.of("message", "Hello there", "about", "My bookings!"), other);
        assertThat(badAbout.status()).isEqualTo(400);
        assertThat(badAbout.text()).contains("about");
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Hello there"), other).status())
                .isEqualTo(404);
    }

    @Test
    void aRequestIsOpenedAgainFromTheAppAtMostThreeTimesADay() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        for (int i = 0; i < 3; i++) {
            post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
            CLOCK.advance(Duration.ofMinutes(5));
            assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Again " + i), customer)
                    .status()).isEqualTo(200);
        }
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        Reply fourth = post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Fourth time"), customer);
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(field(fourth.body(), "code")).isEqualTo("TOO_MANY_REOPENS");
        CLOCK.advance(Duration.ofDays(1));
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Fourth time"), customer)
                .status()).isEqualTo(200);
    }

    @Test
    void afterAReopenDueByCountsFromTheReopenNotFromWhenItFirstCameIn() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(5));
        Instant reopened = CLOCK.instant();
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "It happened again"), customer);
        Object ticket = field(get("/admin/tickets/" + id, neha).body(), "ticket");
        assertThat(Instant.parse((String) field(ticket, "reopenedAt"))).isEqualTo(reopened);
        assertThat(Instant.parse((String) field(ticket, "dueBy"))).isEqualTo(reopened.plus(Duration.ofDays(7)));
        Object mine = ((List<?>) get("/helpdesk/tickets?open=true", customer).body()).get(0);
        assertThat(Instant.parse((String) field(mine, "dueBy"))).isEqualTo(reopened.plus(Duration.ofDays(7)));
        // 9 days after it first came in, 4 after the reopen: neither overdue nor due soon
        CLOCK.advance(Duration.ofDays(4));
        assertThat((List<?>) get("/admin/tickets?view=OVERDUE", neha).body()).isEmpty();
        assertThat(field(get("/admin/tickets/counts", neha).body(), "overdue")).isEqualTo(0);
        assertThat((List<?>) get("/admin/tickets?view=DUE_SOON", neha).body()).isEmpty();
        // 9 days after the reopen: overdue
        CLOCK.advance(Duration.ofDays(5));
        assertThat((List<?>) get("/admin/tickets?view=OVERDUE", neha).body()).hasSize(1);
    }

    @Test
    void theScreenAMessageWasWrittenFromIsKeptForSupport() {
        UUID neha = support("9800000001", "Neha");
        Reply asked = post("/helpdesk/tickets", Map.of("app", "PARTNER", "message", "The board shows the wrong day",
                "about", "salon/day"), customer);
        assertThat(asked.status()).as(asked.text()).isEqualTo(201);
        String id = (String) field(asked.body(), "id");
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Also on bookings",
                "about", "bookings/:id"), customer).status()).isEqualTo(200);
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "And this one"), customer)
                .status()).isEqualTo(200);
        List<?> messages = (List<?>) field(get("/admin/tickets/" + id, neha).body(), "messages");
        assertThat(messages.stream().map(m -> field(m, "about")).toList())
                .containsExactly("salon/day", "bookings/:id", null);
        Reply bad = post("/helpdesk/tickets", Map.of("app", "CUSTOMER", "message", "Something is wrong here",
                "about", "A problem in the app"), customer);
        assertThat(bad.status()).isEqualTo(400);   // a key, never translated words
        assertThat(field(field(bad.body(), "details"), "about")).isNotNull();
    }

    @Test
    void addingToARequestSendsTheSameCopyAsANewOneAndARepeatedSendSendsNone() {
        support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        assertThat(emailJob.runOnce()).isEqualTo(1);   // the acknowledgement of the new request
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Here is one more detail"),
                customer).status()).isEqualTo(200);
        assertThat(emailJob.runOnce()).as(queuedEmails()).isEqualTo(1);
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("CLZ-1001")
                .contains("added your message to ticket CLZ-1001").contains("Here is one more detail");
        // The answer was lost and they sent it again: kept once, and no second copy
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Here is one more detail"),
                customer).status()).isEqualTo(200);
        assertThat(emailJob.runOnce()).isZero();
    }

    @Test
    void theAdminListShowsTheNewestMessageAndUnreadUntilSupportOpensIt() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        Map<?, ?> row = only(get("/admin/tickets", neha));
        assertThat(row.get("preview")).isEqualTo("Question about my booking");
        assertThat(row.get("previewFrom")).isEqualTo("IN");
        assertThat(row.get("unread")).isEqualTo(true);
        get("/admin/tickets/" + id, neha);
        assertThat(only(get("/admin/tickets", neha)).get("unread")).isEqualTo(false);
        CLOCK.advance(Duration.ofMinutes(3));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "A photo is coming too"), customer);
        row = only(get("/admin/tickets", neha));
        assertThat(row.get("preview")).isEqualTo("A photo is coming too");
        assertThat(row.get("unread")).isEqualTo(true);
        assertThat(only(get("/admin/tickets/search?q=CLZ-1001", neha)).get("unread")).isEqualTo(true);
        // Support's own reply is the newest message, and nothing of theirs is unread
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Thanks, got it.", "resolve", false),
                neha);
        row = only(get("/admin/tickets", neha));
        assertThat(row.get("previewFrom")).isEqualTo("OUT");
        assertThat(row.get("unread")).isEqualTo(false);
    }

    @Test
    void supportMovesAMessageAboutSomethingElseToANewTicketAndThePersonIsTold() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        emailJob.runOnce();
        CLOCK.advance(Duration.ofHours(2));
        Instant sentAt = CLOCK.instant();
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Different problem: my payout did not come",
                "about", "subscription"), customer);
        emailJob.runOnce();
        CLOCK.advance(Duration.ofMinutes(30));
        Object before = get("/admin/tickets/" + id, neha).body();
        long version = ((Number) field(before, "version")).longValue();
        List<?> messages = (List<?>) field(before, "messages");
        long first = ((Number) field(messages.get(0), "seq")).longValue();
        long second = ((Number) field(messages.get(1), "seq")).longValue();

        assertThat(field(post("/admin/tickets/" + id + "/messages/" + first + "/move", Map.of("version", version),
                neha).body(), "code")).isEqualTo("FIRST_MESSAGE");
        assertThat(field(post("/admin/tickets/" + id + "/messages/" + second + "/move", Map.of("version",
                version - 1), neha).body(), "code")).isEqualTo("TICKET_CHANGED");
        UUID ravi = support("9800000002", "Ravi");
        assertThat(post("/admin/tickets/" + id + "/messages/" + second + "/move", Map.of("version", version), ravi)
                .status()).isEqualTo(404);   // not his ticket

        Reply moved = post("/admin/tickets/" + id + "/messages/" + second + "/move", Map.of("version", version),
                neha);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        Object made = field(moved.body(), "ticket");
        assertThat(field(made, "number")).isEqualTo("CLZ-1002");
        assertThat(field(made, "source")).isEqualTo("CUSTOMER");
        assertThat(field(made, "assigneeId")).isEqualTo(neha.toString());
        assertThat(Instant.parse((String) field(made, "createdAt"))).isEqualTo(sentAt);   // dated at that message
        List<?> moving = (List<?>) field(moved.body(), "messages");
        assertThat(moving).hasSize(1);
        assertThat(field(moving.get(0), "body")).isEqualTo("Different problem: my payout did not come");
        assertThat(field(moving.get(0), "about")).isEqualTo("subscription");
        assertThat(strings(((List<?>) field(moved.body(), "events")).stream().map(e -> field(e, "detail")).toList()))
                .anyMatch(d -> d.startsWith("Moved from CLZ-1001"));

        Object old = get("/admin/tickets/" + id, neha).body();
        assertThat((List<?>) field(old, "messages")).hasSize(1);
        assertThat(strings(((List<?>) field(old, "events")).stream().map(e -> field(e, "event")).toList()))
                .contains("MOVED_OUT");
        assertThat((List<?>) get("/helpdesk/tickets", customer).body()).hasSize(2);
        assertThat(emailJob.runOnce()).as(queuedEmails()).isEqualTo(1);
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("CLZ-1002")
                .contains("moved your message of 12 November 2026 from ticket CLZ-1001 to a new ticket, CLZ-1002")
                .contains("resolve it by 19 November 2026")
                .contains("Different problem: my payout did not come");   // their words: their own verified address

        // Support's own reply is not theirs to move
        long seen = ((Number) field(old, "lastIncomingSeq")).longValue();
        Object replied = post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "We are on it.",
                "resolve", false), neha).body();
        List<?> now = (List<?>) field(replied, "messages");
        long ours = ((Number) field(now.get(now.size() - 1), "seq")).longValue();
        assertThat(field(post("/admin/tickets/" + id + "/messages/" + ours + "/move", Map.of("version",
                ((Number) field(replied, "version")).longValue()), neha).body(), "code")).isEqualTo("NOT_THEIRS");
    }

    // ---------------- round 3: the review panel's rechecks ----------------

    @Test
    void onlyTheirOwnProvenMessagesMoveAndAnUnprovenEmailNeverDoes() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        // Pasted by support from an inbox: never proven
        assertThat(post("/admin/tickets/" + id + "/from-email", Map.of("email", "9000000003@test.in", "message",
                "Someone pretending to be her", "arrivedAt", CLOCK.instant().toString()), neha).status()).isEqualTo(200);
        Object d = get("/admin/tickets/" + id, neha).body();
        List<?> messages = (List<?>) field(d, "messages");
        Object unproven = messages.get(messages.size() - 1);
        assertThat(field(unproven, "body")).asString().endsWith("Someone pretending to be her");
        assertThat(field(unproven, "movable")).isEqualTo(false);
        assertThat(field(messages.get(0), "movable")).isEqualTo(false);   // the first one stays
        Reply r = post("/admin/tickets/" + id + "/messages/" + field(unproven, "seq") + "/move",
                Map.of("version", field(d, "version")), neha);
        assertThat(r.status()).isEqualTo(400);
        assertThat(field(r.body(), "code")).isEqualTo("NOT_THEIRS");
    }

    @Test
    void movingTheMessageThatReopenedItPutsTheOldTicketBackResolvedWithItsDueDay() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Done.", "resolve", true), neha);
        CLOCK.advance(Duration.ofDays(2));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Something else: my payout"), customer);
        Object d = get("/admin/tickets/" + id, neha).body();
        assertThat(field(field(d, "ticket"), "reopenedAt")).isNotNull();
        List<?> messages = (List<?>) field(d, "messages");
        Object reopener = messages.get(messages.size() - 1);
        assertThat(field(reopener, "moveVia")).isEqualTo("EMAIL");
        post("/admin/tickets/" + id + "/messages/" + field(reopener, "seq") + "/move",
                Map.of("version", field(d, "version")), neha);
        Object old = field(get("/admin/tickets/" + id, neha).body(), "ticket");
        assertThat(field(old, "status")).isEqualTo("RESOLVED");
        assertThat(field(old, "reopenedAt")).isNull();
        assertThat(field(old, "dueBy")).isNull();
    }

    @Test
    void movingALaterMessageAfterSupportsReplyLeavesTheOldTicketWaitingOnThem() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Which booking?", "resolve", false),
                neha);
        CLOCK.advance(Duration.ofMinutes(5));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Another thing: the offer"), customer);
        Object d = get("/admin/tickets/" + id, neha).body();
        List<?> messages = (List<?>) field(d, "messages");
        post("/admin/tickets/" + id + "/messages/" + field(messages.get(messages.size() - 1), "seq") + "/move",
                Map.of("version", field(d, "version")), neha);
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "status")).isEqualTo("WAITING");
    }

    @Test
    void thisAndTheirLaterMessagesMoveTogetherWithTheirFiles() throws Exception {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        CLOCK.advance(Duration.ofMinutes(5));
        String photo = (String) field(upload(jpeg(), "payout.jpg", customer).body(), "id");
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "My payout did not come",
                "fileIds", List.of(photo)), customer);
        CLOCK.advance(Duration.ofMinutes(1));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "It was due on Monday"), customer);
        Object d = get("/admin/tickets/" + id, neha).body();
        List<?> messages = (List<?>) field(d, "messages");
        Reply moved = post("/admin/tickets/" + id + "/messages/" + field(messages.get(1), "seq") + "/move",
                Map.of("version", field(d, "version"), "andLater", true), neha);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        List<?> made = (List<?>) field(moved.body(), "messages");
        assertThat(made.stream().map(m -> field(m, "body")).toList())
                .containsExactly("My payout did not come", "It was due on Monday");
        assertThat((List<?>) field(made.get(0), "files")).hasSize(1);
        assertThat(count("ticket_message_files WHERE ticket_id = '" + field(field(moved.body(), "ticket"), "id")
                + "'")).isEqualTo(1);
        assertThat((List<?>) field(get("/admin/tickets/" + id, neha).body(), "messages")).hasSize(1);
        // In their app, the old request says where the rest went
        List<?> movedTo = (List<?>) field(get("/helpdesk/tickets/" + id, customer).body(), "movedTo");
        assertThat(movedTo).hasSize(1);
        assertThat(field(movedTo.get(0), "number")).isEqualTo("CLZ-1002");
    }

    @Test
    void movingFromAVeryLongTicketTakesOnlyTheirLaterMessagesAndReadsNoneOfTheOthers() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        fill(id, customer, "IN", 600);
        fill(id, neha, "OUT", 1);
        fill(id, customer, "IN", 1);
        long from = jdbc.queryForObject("SELECT max(seq) FROM ticket_messages", Long.class);
        fill(id, neha, "OUT", 1);
        fill(id, neha, "NOTE", 1);
        fill(id, null, "IN", 1);   // an email nobody proved
        fill(id, customer, "IN", 120);
        Object d = get("/admin/tickets/" + id, neha).body();
        Reply moved = post("/admin/tickets/" + id + "/messages/" + from + "/move", Map.of("version", field(d, "version"),
                "andLater", true), neha);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        String made = (String) field(field(moved.body(), "ticket"), "id");
        assertThat(count("ticket_messages WHERE ticket_id = '" + made + "'")).isEqualTo(121);
        assertThat(count("ticket_messages WHERE ticket_id = '" + made + "' AND (direction <> 'IN' OR author_id IS NULL)"))
                .isZero();
        assertThat(count("ticket_messages WHERE ticket_id = '" + id + "'")).isEqualTo(605);
        assertThat(get("/admin/tickets/" + id, neha).text()).contains("Their 121 messages from ");
        // A message that is on another ticket isn't there
        assertThat(post("/admin/tickets/" + id + "/messages/" + from + "/move", Map.of("version",
                field(get("/admin/tickets/" + id, neha).body(), "version")), neha).status()).isEqualTo(404);
    }

    private void fill(String ticket, UUID author, String direction, int many) {
        jdbc.update("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, sender_verified, created_at) "
                        + "SELECT gen_random_uuid(), ?, ?, CAST(? AS uuid), 'Words', ?, ? FROM generate_series(1, ?)",
                UUID.fromString(ticket), direction, author == null ? null : author.toString(), author != null,
                java.sql.Timestamp.from(CLOCK.instant()), many);
    }

    @Test
    void supportsOwnReopenNeitherRestartsDueByNorCountsTowardTheirLimit() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        Object due = field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "dueBy");   // day 7
        for (int i = 0; i < 3; i++) {
            post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
            CLOCK.advance(Duration.ofDays(i == 0 ? 5 : 0).plusMinutes(1));
            long version = ((Number) field(get("/admin/tickets/" + id, neha).body(), "version")).longValue();
            post("/admin/tickets/" + id + "/reopen", Map.of("version", version), neha);
        }
        Object t = field(get("/admin/tickets/" + id, neha).body(), "ticket");
        assertThat(field(t, "reopenedAt")).isNull();
        assertThat(field(t, "dueBy")).isEqualTo(due);   // support reopened on day 5: still due on day 7
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        assertThat(post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "It happened again"), customer)
                .status()).isEqualTo(200);   // support's three don't count: this is their first
    }

    @Test
    void aReopenByEmailOrFromTheAppIsAcknowledgedWithTheNewResolveByDay() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        emailJob.runOnce();
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(9));
        inbound(email("9000000003@test.in", "Asha", "Re: [CLZ-1001] Question", "It broke again", "<r1@x>"));
        assertThat(emailJob.runOnce()).as(queuedEmails()).isEqualTo(1);
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("Your message has opened ticket CLZ-1001 again")
                .contains("resolve it by 28 November 2026").contains("We'll reply by email and in the Clozest app.");
        // Back after more than a week: support is told to check whether it's a new problem
        assertThat(strings(((List<?>) field(get("/admin/tickets/" + id, neha).body(), "events")).stream()
                .map(e -> field(e, "event")).toList())).contains("LATE_RETURN");

        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofHours(1));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "And again from the app"), customer);
        assertThat(emailJob.runOnce()).isEqualTo(1);
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("opened ticket CLZ-1001 again");
    }

    @Test
    void aRunOfAddsSendsOneCopyUntilSupportRepliesAndNeverQuotesThemToAnotherAddress() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        emailJob.runOnce();
        CLOCK.advance(Duration.ofMinutes(1));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "One more detail"), customer);
        CLOCK.advance(Duration.ofMinutes(1));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "And another detail"), customer);
        assertThat(emailJob.runOnce()).as(queuedEmails()).isEqualTo(1);   // one copy for the two
        assertThat(LAST_EMAIL.get("9000000003@test.in")).contains("One more detail").contains("resolve it by");
        long seen = ((Number) field(get("/admin/tickets/" + id, neha).body(), "lastIncomingSeq")).longValue();
        post("/admin/tickets/" + id + "/reply", Map.of("seenSeq", seen, "body", "Noted.", "resolve", false), neha);
        emailJob.runOnce();
        CLOCK.advance(Duration.ofHours(2));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Thanks, one question"), customer);
        assertThat(emailJob.runOnce()).isEqualTo(1);   // the first add after their reply gets one
    }

    @Test
    void newMessageClearsOnlyForWhoeverHoldsTheTicket() {
        UUID neha = support("9800000001", "Neha");
        ask(customer, "Question about my booking");
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        get("/admin/tickets/" + id, boss);   // a super admin looking in
        assertThat(only(get("/admin/tickets", neha)).get("unread")).isEqualTo(true);
        get("/admin/tickets/" + id, neha);
        assertThat(only(get("/admin/tickets", neha)).get("unread")).isEqualTo(false);
    }

    @Test
    void aClosedRequestSaysItCantTakeMoreInTheirApp() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        Object mine = ((List<?>) get("/helpdesk/tickets", customer).body()).get(0);
        assertThat(field(mine, "canAdd")).isEqualTo(true);
        assertThat(field(mine, "resolvedAt")).isNotNull();
        CLOCK.advance(Duration.ofDays(8));
        assertThat(field(((List<?>) get("/helpdesk/tickets", customer).body()).get(0), "canAdd")).isEqualTo(false);
    }

    @Test
    void aTicketByHandIsListedUnderTellThemYourselfUntilSupportSaysTheyDid() {
        UUID neha = support("9800000001", "Neha");
        Reply made = post("/admin/tickets/from-email", emailForm("vikram@gmail.com", null, "Vikram S", "Refund",
                "Where is my refund for the cancelled booking?"), neha);
        assertThat(made.status()).as(made.text()).isIn(200, 201);
        assertThat((List<?>) get("/admin/tickets?view=TO_TELL", neha).body()).hasSize(1);
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTell")).isEqualTo(1);
        String id = (String) field(field(made.body(), "ticket"), "id");
        post("/admin/tickets/" + id + "/acknowledged", Map.of(), neha);
        assertThat((List<?>) get("/admin/tickets?view=TO_TELL", neha).body()).isEmpty();
    }

    @Test
    void openedFromKeepsTheAppEachMessageWasSentFrom() {
        UUID neha = support("9800000001", "Neha");
        Reply r = post("/helpdesk/tickets", Map.of("app", "CUSTOMER", "message", "Question about my booking",
                "about", "bookings"), customer);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        String id = (String) field(r.body(), "id");
        CLOCK.advance(Duration.ofMinutes(1));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "Also from my salon's day",
                "about", "salon/day", "app", "PARTNER"), customer);
        CLOCK.advance(Duration.ofMinutes(1));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "And from an older app",
                "about", "bookings"), customer);
        List<?> messages = (List<?>) field(get("/admin/tickets/" + id, neha).body(), "messages");
        assertThat(messages.stream().map(m -> field(m, "aboutApp")).toList())
                .containsExactly("CUSTOMER", "PARTNER", null);   // null: the admin names it from the ticket
    }

    @Test
    void movedToFindsTheNewTicketByItsIdAndOlderEventsByTheirWords() {
        UUID neha = support("9800000001", "Neha");
        String id = ask(customer, "Question about my booking");
        CLOCK.advance(Duration.ofMinutes(5));
        post("/helpdesk/tickets/" + id + "/messages", Map.of("message", "My payout did not come"), customer);
        Object d = get("/admin/tickets/" + id, neha).body();
        Reply moved = post("/admin/tickets/" + id + "/messages/" + field(((List<?>) field(d, "messages")).get(1), "seq")
                + "/move", Map.of("version", field(d, "version")), neha);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        // The history's words don't matter any more: the event names the ticket by its id
        jdbc.update("UPDATE ticket_events SET detail = 'Their message moved' WHERE event = 'MOVED_OUT'");
        List<?> movedTo = (List<?>) field(get("/helpdesk/tickets/" + id, customer).body(), "movedTo");
        assertThat(movedTo).hasSize(1);
        assertThat(field(movedTo.get(0), "number")).isEqualTo("CLZ-1002");
        // An event from before V116 (no id): found by the number in its words
        jdbc.update("UPDATE ticket_events SET ref_ticket_id = NULL, detail = 'Their message of 10 Dec moved to "
                + "CLZ-1002 by Neha' WHERE event = 'MOVED_OUT'");
        movedTo = (List<?>) field(get("/helpdesk/tickets/" + id, customer).body(), "movedTo");
        assertThat(movedTo).hasSize(1);
        assertThat(field(movedTo.get(0), "number")).isEqualTo("CLZ-1002");
    }

    @Test
    void aResolvedTicketStaysUnderTellThemYourselfAndAReopenNothingReachesLandsThere() {
        UUID neha = support("9800000001", "Neha");
        Reply made = post("/admin/tickets/from-email", emailForm("vikram@gmail.com", null, "Vikram S", "Refund",
                "Where is my refund for the cancelled booking?"), neha);
        assertThat(made.status()).as(made.text()).isIn(200, 201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        String number = (String) field(field(made.body(), "ticket"), "number");
        // Resolved without telling them: still on the list, with when the 24 hours run out
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        List<?> toTell = (List<?>) get("/admin/tickets?view=TO_TELL", neha).body();
        assertThat(toTell).hasSize(1);
        assertThat(field(toTell.get(0), "status")).isEqualTo("RESOLVED");
        assertThat(field(toTell.get(0), "tellBy")).isNotNull();
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTell")).isEqualTo(1);
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTellLate")).isEqualTo(0);
        CLOCK.advance(Duration.ofHours(25));   // its 24 hours ran out: late (the admin's count turns red)
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTellLate")).isEqualTo(1);
        post("/admin/tickets/" + id + "/acknowledged", Map.of(), neha);
        assertThat((List<?>) get("/admin/tickets?view=TO_TELL", neha).body()).isEmpty();
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTellLate")).isEqualTo(0);

        // A day later he writes again by email: it opens again, and nothing can tell him so from here (a ticket
        // made by hand gets no emails), so it is back on the list with its own 24 hours
        CLOCK.advance(Duration.ofDays(1));
        String byHand = "ticket_events WHERE event = 'ACK_BY_HAND' AND ticket_id = '" + id + "'";
        long before = count(byHand);   // the one from when it was made by hand
        assertThat(inbound(email("vikram@gmail.com", "Vikram S", "Re: [" + number + "] Refund",
                "Still no refund, please check", "<v2@gmail.com>")).status()).isEqualTo(200);
        Object t = field(get("/admin/tickets/" + id, neha).body(), "ticket");
        assertThat(field(t, "status")).isEqualTo("OPEN");
        assertThat(field(t, "notAcknowledged")).isEqualTo(true);
        assertThat(count(byHand)).isEqualTo(before + 1);   // this reopen's own
        toTell = (List<?>) get("/admin/tickets?view=TO_TELL", neha).body();
        assertThat(toTell).hasSize(1);
        assertThat(Instant.parse((String) field(toTell.get(0), "tellBy")))
                .isEqualTo(Instant.parse((String) field(t, "reopenedAt")).plus(Duration.ofHours(24)));
    }

    // ---------------- helpers ----------------

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
    }

    private UUID support(String phone, String name) {
        CLOCK.set(CLOCK.instant().plusSeconds(1));
        Reply r = post("/admin/team", member(phone, phone + "@example.com", name, "SUPPORT", List.of()), boss);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return userId(r);
    }

    /** A ticket from the customer app; returns its id. */
    private String ask(UUID who, String message) {
        Reply r = post("/helpdesk/tickets", Map.of("app", "CUSTOMER", "message", message), who);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return (String) field(r.body(), "id");
    }

    /** A ticket that came by email, as they did before the round of December 2026; its id. */
    private String emailTicket(String from, String name, String subject, String message) {
        return emailTicket(from, name, subject, message, true);
    }

    private String emailTicket(String from, String name, String subject, String message, boolean proven) {
        return EmailTickets.open(ticketService, assigner, transactions, from, name, subject, message, proven,
                CLOCK.instant());
    }

    /** The newest message on any ticket. */
    private String lastBody() {
        return jdbc.queryForObject("SELECT body FROM ticket_messages ORDER BY seq DESC LIMIT 1", String.class);
    }

    private long open(UUID assignee) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE assignee_id = ? AND status <> 'RESOLVED'",
                Long.class, assignee);
        return n == null ? 0 : n;
    }

    private static Map<String, Object> member(String phone, String email, String name, String designation,
                                              List<String> pincodes) {
        Map<String, Object> m = new HashMap<>();
        m.put("phone", phone);
        m.put("email", email);
        m.put("name", name);
        m.put("role", "ADMIN");
        m.put("designation", designation);
        m.put("pincodes", pincodes);
        return m;
    }

    /** An email as Cloudflare hands it over: with its DMARC pass on top (a proven sender). */
    private static byte[] email(String from, String name, String subject, String text, String messageId) {
        return email(from, name, subject, text, messageId, true);
    }

    private static byte[] email(String from, String name, String subject, String text, String messageId,
                                boolean proven) {
        String domain = from.substring(from.indexOf('@') + 1);
        String raw = (proven ? "ARC-Authentication-Results: i=1; mx.cloudflare.net; dkim=pass header.d=" + domain
                + "; dmarc=pass header.from=" + domain + "\r\n" : "")
                + "From: " + (name.isEmpty() ? from : "\"" + name + "\" <" + from + ">") + "\r\n"
                + "To: support@clozest.in\r\nSubject: " + subject + "\r\nMessage-ID: " + messageId + "\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n" + text.replace("\n", "\r\n");
        return raw.getBytes(StandardCharsets.UTF_8);
    }

    private Reply inbound(byte[] raw) {
        long ts = CLOCK.instant().getEpochSecond();
        Reply r = rawInbound(raw, String.valueOf(ts), sign(ts, raw));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r;
    }

    private Reply rawInbound(byte[] raw, String ts, String sig) {
        return http.post().uri("/helpdesk/inbound").contentType(MediaType.parseMediaType("message/rfc822"))
                .headers(h -> {
                    if (ts != null) {
                        h.set("X-Helpdesk-Timestamp", ts);
                    }
                    if (sig != null) {
                        h.set("X-Helpdesk-Signature", sig);
                    }
                }).body(raw).exchange((rq, res) -> read(res));
    }

    private static String sign(long ts, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private long count(String fromWhere) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
        return n == null ? 0 : n;
    }

    private static Map<?, ?> only(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        List<?> list = (List<?>) r.body();
        assertThat(list).hasSize(1);
        return (Map<?, ?>) list.get(0);
    }

    private String token(UUID who) {
        Boolean isAdmin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class,
                who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(isAdmin)),
                sessions.currentGeneration(who)).token();
    }

    private static UUID userId(Reply r) {
        return UUID.fromString((String) field(r.body(), "userId"));
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, token(who));
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, token(who));
    }

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, token(who));
    }

    private Reply delete(String path, UUID who) {
        return call(HttpMethod.DELETE, path, null, token(who));
    }

    private Reply call(HttpMethod method, String path, Object body, String token) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (token != null) {
                h.setBearerAuth(token);
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static List<String> strings(Object list) {
        return ((List<?>) list).stream().map(String::valueOf).toList();
    }

    private static Object field(Object json, String name) {
        return json instanceof Map<?, ?> m ? m.get(name) : null;
    }

    private record Reply(int status, Object body, String text) {
    }
}
