package in.apnidukan.salon;

import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.helpdesk.service.Msg91Events;
import in.apnidukan.salon.repo.WalkInWhatsAppStore;
import in.apnidukan.salon.service.WalkInWhatsApp;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The walk-ins' thank-you through MSG91 end to end (api.md part 3): real Postgres and Redis, the real ClozestTemplates and
 * Msg91WhatsApp against a fake MSG91 on this machine (nothing leaves the test), the real webhook and its worker, and a
 * clock the test moves. WhatsApp's people in any 24 hours are 2 here (WHATSAPP_DAILY_PEOPLE).
 *
 * "Now" is Wednesday 16 Dec 2026, 12:00 in India; a walk-in's Haircut ends 30 minutes later.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, Msg91WhatsAppIntegrationTest.Fakes.class})
class Msg91WhatsAppIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String PHONE = "9848012345";
    static final String WORDS = "2026-12-21";
    static final String SECRET = "test-webhook-secret-0123456789-abcdef";
    static final String WEBHOOK = "/webhooks/msg91/whatsapp";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** What the fake MSG91 received, in order. */
    static final List<JsonNode> MSG91 = new CopyOnWriteArrayList<>();
    static volatile int status = 200;
    /** The fake's answer; %d: its request number. */
    static volatile String answer = "{\"status\":\"success\",\"hasError\":false,\"request_id\":\"req-%d\"}";
    /** The fake's next answers, one per call, before {@link #answer}. */
    static final java.util.Queue<String> NEXT = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Run once while the fake MSG91 is being asked (something happening during the call), then cleared. */
    static volatile Runnable duringSend = null;
    static final HttpServer FAKE = fake();

    private static HttpServer fake() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/", exchange -> {
                byte[] in = exchange.getRequestBody().readAllBytes();
                MSG91.add(JSON.readTree(in));
                Runnable meanwhile = duringSend;
                if (meanwhile != null) {
                    duringSend = null;
                    meanwhile.run();
                }
                String next = NEXT.poll();
                byte[] out = String.format(next != null ? next : answer, MSG91.size()).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
            });
            s.setExecutor(Executors.newFixedThreadPool(4));
            s.start();
            return s;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.whatsapp.provider", () -> "msg91");
        registry.add("app.whatsapp.integrated-number", () -> "919000000001");
        registry.add("app.whatsapp.auth-value", () -> "test-auth-key");
        registry.add("app.whatsapp.msg91.url", () -> "http://127.0.0.1:" + FAKE.getAddress().getPort()
                + "/api/v5/whatsapp/whatsapp-outbound-message/bulk/");
        registry.add("app.whatsapp.webhook-secret", () -> SECRET);
        registry.add("app.whatsapp.walk-in.templates", () -> "THANK_YOU=clozest_thank_you");
        registry.add("app.whatsapp.daily-people", () -> "2");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired WalkInWhatsApp whatsApp;
    @Autowired WalkInWhatsAppStore store;
    @Autowired Msg91Events events;
    @Autowired in.apnidukan.salon.service.WalkInRetentionJob retention;
    @Autowired java.util.List<in.apnidukan.common.context.AccountDeletionListener> deletions;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID ravi;
    int people;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl(base()).build();
        TestData.clean(jdbc);
        for (String t : List.of("whatsapp_events", "whatsapp_words", "whatsapp_user_ids", "whatsapp_day_people",
                "whatsapp_pauses", "whatsapp_opt_outs", "whatsapp_messages", "whatsapp_day_slots", "whatsapp_thanked",
                "whatsapp_salon_holds")) {
            jdbc.update("DELETE FROM " + t);
        }
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        MSG91.clear();
        status = 200;
        answer = "{\"status\":\"success\",\"hasError\":false,\"request_id\":\"req-%d\"}";
        duringSend = null;
        NEXT.clear();
        people = 0;
        owner = person("Owner");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        haircut = id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 15000),
                owner));
        Reply hours = put("/salon/hours", Map.of("days", week()), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        ravi = barber("Ravi");
    }

    // ---------- the thank-you through MSG91, and its delivery reports ----------

    @Test
    void theThankYouGoesThroughMsg91WithOurIdAndItsReportsMoveForwardOnly() {
        UUID visit = thankYouFor(PHONE);
        UUID second = thankYouFor("9848012346");
        CLOCK.set(NOW.plus(Duration.ofMinutes(31)));
        assertThat(whatsApp.runOnce()).isEqualTo(2);
        UUID ours = messageOf(visit);
        assertThat(MSG91).hasSize(2);
        JsonNode sent = MSG91.get(0);
        assertThat(sent.path("integrated_number").asString()).isEqualTo("919000000001");
        assertThat(sent.path("CRQID").asString()).isEqualTo(ours.toString());
        JsonNode one = sent.path("payload").path("template").path("to_and_components").path(0);
        assertThat(one.path("to").path(0).asString()).isEqualTo("91" + PHONE);
        assertThat(one.path("components").path("body_1").path("value").asString()).isEqualTo("Sharma Hair");
        assertThat(one.path("components").path("body_2").path("value").asString()).isEqualTo(Long.toString(shopCode()));
        assertThat(sent.path("payload").path("template").path("name").asString()).isEqualTo("clozest_thank_you");
        assertThat(jdbc.queryForObject("SELECT status || ' ' || provider_id FROM whatsapp_messages WHERE id = ?",
                String.class, ours)).isEqualTo("SENT req-1");
        assertThat(count("whatsapp_day_people WHERE phone = '" + PHONE + "' AND message_id = '" + ours + "'"))
                .isEqualTo(1);

        // MSG91's reports, by our id and the number; the same event twice is kept once
        assertThat(webhook(report(ours, PHONE, "wamid.1", "delivered", "13:00:00"), SECRET).body())
                .isEqualTo(Map.of("received", 1));
        assertThat(webhook(report(ours, PHONE, "wamid.1", "delivered", "13:00:00"), SECRET).body())
                .isEqualTo(Map.of("received", 0));
        events.drain();
        assertThat(delivery(ours)).isEqualTo("DELIVERED");
        // An older "sent" arriving late doesn't take it back; "read" moves it on; a failure after delivery doesn't
        webhook(report(ours, PHONE, "wamid.1", "sent", "12:31:00"), SECRET);
        webhook(report(ours, PHONE, "wamid.1", "failed", "13:05:00"), SECRET);
        events.drain();
        assertThat(delivery(ours)).isEqualTo("DELIVERED");
        webhook(report(ours, PHONE, "wamid.1", "read", "13:10:00"), SECRET);
        events.drain();
        assertThat(delivery(ours)).isEqualTo("READ");
        // Only for our own id and that number
        UUID other = messageOf(second);
        webhook(report(other, PHONE, "wamid.2", "delivered", "13:11:00"), SECRET);
        webhook(report(UUID.randomUUID(), PHONE, "wamid.3", "delivered", "13:11:00"), SECRET);
        events.drain();
        assertThat(delivery(other)).as("our id with another number").isNull();
        webhook(report(other, "9848012346", "wamid.4", "delivered", "13:12:00"), SECRET);
        events.drain();
        assertThat(delivery(other)).isEqualTo("DELIVERED");
        assertThat(count("whatsapp_events WHERE status = 'PENDING'")).isZero();
        assertThat(count("whatsapp_events WHERE phone IS NOT NULL OR bsuid IS NOT NULL"))
                .as("handled events keep no number").isZero();
    }

    @Test
    void aReportThatComesBeforeOurSendIsRecordedWaitsForIt() {
        UUID visit = thankYouFor(PHONE);
        CLOCK.set(NOW.plus(Duration.ofMinutes(30)));
        // MSG91's report comes while we are still waiting for its answer: the message is still being sent
        duringSend = () -> {
            UUID ours = messageOf(visit);
            webhook(report(ours, PHONE, "wamid.9", "sent", "12:30:01"), SECRET);
            events.drain();
        };
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        UUID ours = messageOf(visit);
        assertThat(delivery(ours)).isNull();
        assertThat(count("whatsapp_events WHERE status = 'PENDING'")).as("waits for our send").isEqualTo(1);
        CLOCK.advance(Duration.ofSeconds(11));
        events.drain();
        assertThat(delivery(ours)).isEqualTo("SENT");
        assertThat(count("whatsapp_events WHERE status = 'PENDING'")).isZero();
    }

    @Test
    void aMissingReportIsAnAlertAfterSixHours() {
        thankYouFor(PHONE);
        CLOCK.set(NOW.plus(Duration.ofMinutes(30)));
        whatsApp.runOnce();
        CLOCK.advance(Duration.ofHours(5));
        assertThat(whatsApp.checkReports()).isZero();
        CLOCK.advance(Duration.ofMinutes(90));
        assertThat(whatsApp.checkReports()).isEqualTo(1);
        CLOCK.advance(Duration.ofHours(2));
        assertThat(whatsApp.checkReports()).as("alerted once, in its hour").isZero();
    }

    // ---------- the webhook's checks ----------

    @Test
    void aWrongOrMissingSecretIsRefusedAndNothingIsKept() {
        UUID ours = UUID.randomUUID();
        String body = report(ours, PHONE, "wamid.1", "delivered", "13:00:00");
        assertThat(webhook(body, "wrong-" + SECRET).status()).isEqualTo(403);
        assertThat(webhook(body, null).status()).isEqualTo(403);
        assertThat(webhook(body, "").status()).isEqualTo(403);
        assertThat(count("whatsapp_events")).isZero();
        // 10 in an hour alert the super admins (at most once an hour)
        for (int i = 0; i < 8; i++) {
            webhook(body, "nope");
        }
        assertThat(redis.opsForValue().get("rl:msg91-wa-bad-secret")).isEqualTo("11");
        // Over 64 KB: refused before anything reads it, even with the right secret
        String big = "{\"text\":\"" + "x".repeat(70 * 1024) + "\"}";
        assertThat(webhook(big, SECRET).status()).isEqualTo(413);
        // Not JSON, or nothing of ours: 200, nothing kept (MSG91 would only send it again)
        assertThat(webhook("not json", SECRET).status()).isEqualTo(200);
        assertThat(webhook("{\"eventName\":\"clicked\"}", SECRET).body()).isEqualTo(Map.of("received", 0));
        assertThat(count("whatsapp_events")).isZero();
    }

    @Test
    void theSupportNumbersOldWebhookTakesNothingAndMakesNoTicket() {
        String body = report(UUID.randomUUID(), PHONE, "wamid.1", "delivered", "13:00:00");
        Reply old = http.method(HttpMethod.POST).uri(java.net.URI.create(base() + "/helpdesk/whatsapp/webhook"))
                .headers(h -> h.set("X-Clozest-Webhook-Secret", SECRET)).contentType(MediaType.APPLICATION_JSON)
                .body(body).exchange((rq, res) -> read(res));
        assertThat(old.status()).as("WHATSAPP_ENABLED stays off with MSG91").isEqualTo(404);
        assertThat(count("whatsapp_inbox")).isZero();
        assertThat(count("tickets")).isZero();
    }

    // ---------- STOP and START, by the event's own time ----------

    @Test
    void stopStopsTheThankYouAndAnOlderStartArrivingLateNeverUndoesIt() {
        UUID visit = thankYouFor(PHONE);
        CLOCK.set(NOW.plus(Duration.ofMinutes(29)));   // 12:29: every word below was written before now
        webhook(incoming(PHONE, "wamid.S", "STOP", "12:10:00"), SECRET);
        events.drain();
        assertThat(count("whatsapp_opt_outs WHERE phone = '91" + PHONE + "'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status || ' ' || reason FROM whatsapp_messages WHERE id = ?",
                String.class, messageOf(visit))).isEqualTo("CANCELLED STOPPED");
        // A START written before the STOP, arriving after it: the STOP stays
        webhook(incoming(PHONE, "wamid.E", "start", "12:05:00"), SECRET);
        events.drain();
        assertThat(count("whatsapp_opt_outs WHERE phone = '91" + PHONE + "'")).isEqualTo(1);
        // A newer START undoes it (and is never a yes of its own)
        webhook(incoming(PHONE, "wamid.F", "START", "12:20:00"), SECRET);
        events.drain();
        assertThat(count("whatsapp_opt_outs")).isZero();
        // A STOP older than that START, arriving last, changes nothing
        webhook(incoming(PHONE, "wamid.G", "stop", "12:15:00"), SECRET);
        events.drain();
        assertThat(count("whatsapp_opt_outs")).isZero();
        assertThat(count("whatsapp_words")).as("one row: the newest word").isEqualTo(1);
        // Anything else they write is not kept at all
        assertThat(webhook(incoming(PHONE, "wamid.H", "Is the salon open?", "12:25:00"), SECRET).body())
                .isEqualTo(Map.of("received", 0));
        assertThat(count("tickets")).isZero();
    }

    @Test
    void aStopWithOnlyMetasUserIdFindsItsPhoneFromAReportOfOurs() {
        UUID visit = thankYouFor(PHONE);
        CLOCK.set(NOW.plus(Duration.ofMinutes(30)));
        whatsApp.runOnce();
        UUID ours = messageOf(visit);
        webhook(report(ours, PHONE, "wamid.1", "delivered", "13:00:00").replace("}", ",\"bsuid\":\"IN.abc123\"}"),
                SECRET);
        events.drain();
        assertThat(count("whatsapp_user_ids WHERE bsuid = 'IN.abc123' AND phone = '" + PHONE + "'")).isEqualTo(1);
        // A report naming only the user id is matched by our id alone
        webhook(report(ours, PHONE, "wamid.1", "read", "13:02:00").replace("\"customerNumber\":\"91" + PHONE + "\",",
                "").replace("}", ",\"bsuid\":\"IN.abc123\"}"), SECRET);
        // A STOP naming only the user id: its phone is known
        webhook(incoming(PHONE, "wamid.S", "STOP", "13:05:00").replace("\"customerNumber\":\"91" + PHONE + "\",", "")
                .replace("}", ",\"bsuid\":\"IN.abc123\"}"), SECRET);
        // One from a user id we never saw: nothing to act on
        webhook(incoming(PHONE, "wamid.T", "STOP", "13:06:00").replace("\"customerNumber\":\"91" + PHONE + "\",", "")
                .replace("}", ",\"bsuid\":\"IN.unknown\"}"), SECRET);
        events.drain();
        assertThat(delivery(ours)).isEqualTo("READ");
        assertThat(count("whatsapp_opt_outs WHERE phone = '91" + PHONE + "'")).isEqualTo(1);
        assertThat(count("whatsapp_opt_outs")).isEqualTo(1);
    }

    // ---------- 250 people in any 24 hours (2 here), all salons together ----------

    @Test
    void aPhoneCountedTodayCostsNothingAndTheRestWaitForRoom() {
        // Two people counted already: 10:00 and 11:00 India time; one of them is PHONE
        jdbc.update("INSERT INTO whatsapp_day_people (phone, counted_at) VALUES ('9000000001', ?), (?, ?)",
                Timestamp.from(NOW.minus(Duration.ofHours(2))), PHONE, Timestamp.from(NOW.minus(Duration.ofHours(1))));
        UUID known = thankYouFor(PHONE);
        UUID fresh = thankYouFor("9848012399");
        UUID later = thankYouFor("9848012398");
        CLOCK.set(NOW.plus(Duration.ofMinutes(31)));
        assertThat(whatsApp.runOnce()).as("only the phone counted already").isEqualTo(1);
        assertThat(statusOf(known)).isEqualTo("SENT");
        Instant room = NOW.minus(Duration.ofHours(2)).plus(Duration.ofHours(24));   // tomorrow 10:00
        for (UUID v : List.of(fresh, later)) {
            assertThat(statusOf(v)).isEqualTo("READY");
            assertThat(sendAt(v)).as("all moved in one go, not claimed again and again").isEqualTo(room);
        }
        assertThat(count("whatsapp_messages WHERE reason = 'DAY_FULL'")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT counted_at FROM whatsapp_day_people WHERE phone = ?", Timestamp.class,
                PHONE).toInstant()).as("moved forward to its newest message").isEqualTo(CLOCK.instant());
        CLOCK.set(room);
        assertThat(whatsApp.runOnce()).as("10:00's person is out of the window: room for one").isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE status = 'SENT'")).isEqualTo(2);
    }

    @Test
    void aClearRefusalGivesBackTheDaysPersonAndNoAnswerKeepsIt() {
        // An earlier count of PHONE, outside the window: a refusal puts it back as it was
        Instant earlier = NOW.minus(Duration.ofHours(30));
        jdbc.update("INSERT INTO whatsapp_day_people (phone, counted_at) VALUES (?, ?)", PHONE, Timestamp.from(earlier));
        // One round each: of two messages due in one round, either may go first
        UUID refused = thankYouFor(PHONE);
        CLOCK.set(NOW.plus(Duration.ofMinutes(31)));
        NEXT.add("{\"status\":\"fail\",\"hasError\":true,\"errors\":\"x\"}");
        whatsApp.runOnce();
        UUID none = thankYouFor("9848012399");
        CLOCK.set(NOW.plus(Duration.ofMinutes(62)));
        NEXT.add("{}");   // taken without a request id
        whatsApp.runOnce();
        assertThat(jdbc.queryForObject("SELECT status || ' ' || reason FROM whatsapp_messages WHERE ref_id = ?",
                String.class, refused)).isEqualTo("FAILED MSG91_REFUSED");
        assertThat(jdbc.queryForObject("SELECT counted_at FROM whatsapp_day_people WHERE phone = ?", Timestamp.class,
                PHONE).toInstant()).isEqualTo(earlier);
        assertThat(jdbc.queryForObject("SELECT status || ' ' || reason FROM whatsapp_messages WHERE ref_id = ?",
                String.class, none)).isEqualTo("UNKNOWN MSG91_NO_REQUEST_ID");
        assertThat(count("whatsapp_day_people WHERE phone = '9848012399'")).as("it may have gone: kept").isEqualTo(1);
        assertThat(MSG91).hasSize(2);
        // Never sent again
        CLOCK.advance(Duration.ofHours(1));
        whatsApp.runOnce();
        assertThat(MSG91).hasSize(2);
    }

    @Test
    void twoServersAtOnceCountOneAfterTheOther() throws Exception {
        // One place left: two servers deciding two thank-yous at the same moment never both take it
        jdbc.update("INSERT INTO whatsapp_day_people (phone, counted_at) VALUES ('9000000001', ?)",
                Timestamp.from(NOW.minus(Duration.ofHours(1))));
        thankYouFor("9848012397");
        thankYouFor("9848012398");
        CLOCK.set(NOW.plus(Duration.ofMinutes(31)));
        ExecutorService two = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            runs.add(two.submit(() -> {
                go.await();
                return whatsApp.runOnce();
            }));
        }
        go.countDown();
        int sent = 0;
        for (Future<Integer> r : runs) {
            sent += r.get(60, TimeUnit.SECONDS);
        }
        two.shutdown();
        assertThat(sent).isEqualTo(1);
        assertThat(MSG91).hasSize(1);
        assertThat(count("whatsapp_day_people")).isEqualTo(2);
        assertThat(count("whatsapp_messages WHERE status = 'READY' AND reason = 'DAY_FULL'")).isEqualTo(1);
    }

    // ---------- salons take turns ----------

    @Test
    void eachSalonSendsOneARoundTheOneThatWaitedLongestFirst() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Instant t = NOW.minus(Duration.ofMinutes(10));
        UUID a1 = raw(a, t);
        UUID a2 = raw(a, t.plusSeconds(1));
        raw(a, t.plusSeconds(2));
        UUID b1 = raw(b, t.plusSeconds(3));
        assertThat(claim(List.of())).isEqualTo(a1);
        assertThat(claim(List.of(a))).as("A had its turn: B next, though A waits longer").isEqualTo(b1);
        assertThat(claim(List.of(a, b))).as("every salon had its turn this round").isNull();
        assertThat(claim(List.of())).as("the next round").isEqualTo(a2);
        // While paused only in-app messages are claimed
        assertThat(store.claimDue(NOW, 1, List.of(), true)).isEmpty();
    }

    // ---------- our team's one stop ----------

    @Test
    void onlyASuperAdminPausesAndWhatWaitsKeepsItsDate() {
        UUID boss = person("Prem");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        UUID support = person("Sita");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", support);
        assertThat(admin("/admin/whatsapp/pause", Map.of("reason", "too many STOPs"), support).status()).isEqualTo(403);
        assertThat(admin("/admin/whatsapp/pause", Map.of("reason", " "), boss).code()).isEqualTo("VALIDATION_FAILED");
        Reply paused = admin("/admin/whatsapp/pause", Map.of("reason", "too many STOPs"), boss);
        assertThat(paused.status()).as(paused.text()).isEqualTo(200);
        assertThat(map(paused.body())).containsEntry("paused", true).containsEntry("reason", "too many STOPs");
        assertThat(map(adminGet("/admin/system/whatsapp", boss).body())).containsEntry("paused", true)
                .containsEntry("live", true);

        UUID visit = thankYouFor(PHONE);
        Instant due = sendAt(visit);
        CLOCK.set(due.plus(Duration.ofMinutes(5)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(MSG91).isEmpty();
        assertThat(statusOf(visit)).isEqualTo("READY");
        assertThat(sendAt(visit)).as("its date unchanged").isEqualTo(due);

        assertThat(admin("/admin/whatsapp/resume", Map.of(), boss).status()).isEqualTo(200);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("whatsapp_pauses WHERE by_user = '" + boss + "'")).as("both logged").isEqualTo(2);
    }

    // ---------- retention: the new tables that hold numbers ----------

    @Test
    void supportsDeleteOfTheLastSalonsNumberTakesItsDayCountWordsAndUserIds() {
        thankYouFor(PHONE);
        keep(PHONE);
        UUID support = person("Sita");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", support);
        Reply deleted = admin("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(), "phone", PHONE),
                support);
        assertThat(deleted.status()).as(deleted.text()).isEqualTo(200);
        assertThat(heldFor(PHONE)).isZero();
        assertThat(count("whatsapp_opt_outs WHERE phone = '91" + PHONE + "'")).as("a STOP stays: their own choice")
                .isEqualTo(1);
        // Meta still counts that person today: the slot stays, without the number, until its 24 hours are over
        assertThat(count("whatsapp_day_slots")).isEqualTo(1);
        assertThat(store.peopleSince(CLOCK.instant().minus(Duration.ofHours(24)))).isEqualTo(1);
        CLOCK.advance(Duration.ofHours(26));
        whatsApp.checkReports();
        assertThat(count("whatsapp_day_slots")).isZero();
    }

    @Test
    void aDeletedAccountsNumberLosesItsDayCountWordsAndUserIds() {
        UUID account = person("Asha");
        String phone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, account);
        keep(phone);
        keep(PHONE);
        for (String kind : List.of("APP_WISH", "COME_BACK")) {   // its in-app messages waiting in the queue
            jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                    + "status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'en', ARRAY['Haircut', 'Sharma Hair'], ?, "
                    + "'READY', ?, ?)", UUID.randomUUID(), salon, phone, kind, UUID.randomUUID(),
                    Timestamp.from(CLOCK.instant()), Timestamp.from(CLOCK.instant()), Timestamp.from(CLOCK.instant()));
        }
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(t ->
                deletions.forEach(l -> l.accountDeleted(account, CLOCK.instant())));
        assertThat(heldFor(phone)).isZero();
        assertThat(count("whatsapp_messages WHERE phone = '" + phone + "'")).as("its in-app messages go at once").isZero();
        assertThat(heldFor(PHONE)).as("someone else's stay").isEqualTo(3);
    }

    @Test
    void theRetentionJobTakesWhatNoSalonHoldsAndKeepsAFreshWord() {
        thankYouFor(PHONE);
        keep(PHONE);
        keep("9848012390");   // no salon holds it
        jdbc.update("UPDATE whatsapp_words SET said_at = ?", Timestamp.from(CLOCK.instant().minus(Duration.ofDays(2))));
        keep("9848012391");   // nor this one, but its word is fresh: a late STOP or START still needs it
        jdbc.update("DELETE FROM whatsapp_day_people WHERE phone IN ('9848012390', '9848012391')");
        jdbc.update("INSERT INTO whatsapp_day_people (phone, counted_at) VALUES ('9848012392', ?)",
                Timestamp.from(CLOCK.instant()));
        retention.runOnce();
        assertThat(heldFor(PHONE)).as("held by a salon").isEqualTo(3);
        assertThat(heldFor("9848012390")).isZero();
        assertThat(count("whatsapp_words WHERE phone = '9848012391'")).isEqualTo(1);
        assertThat(count("whatsapp_user_ids WHERE phone = '9848012391'")).isZero();
        assertThat(count("whatsapp_day_people WHERE phone = '9848012392'")).isZero();
    }

    /** A day count, a STOP and a user id for this number. */
    private void keep(String phone) {
        Timestamp now = Timestamp.from(CLOCK.instant());
        jdbc.update("INSERT INTO whatsapp_day_people (phone, counted_at) VALUES (?, ?)", phone, now);
        jdbc.update("INSERT INTO whatsapp_words (phone, word, said_at) VALUES (?, 'STOP', ?)", phone, now);
        jdbc.update("INSERT INTO whatsapp_user_ids (bsuid, phone, seen_at) VALUES (?, ?, ?)", "IN." + phone, phone, now);
        jdbc.update("INSERT INTO whatsapp_opt_outs (phone, since) VALUES (?, ?) ON CONFLICT DO NOTHING", "91" + phone,
                now);
    }

    /** How many of those three rows this number still has. */
    private int heldFor(String phone) {
        return count("whatsapp_day_people WHERE phone = '" + phone + "'") + count("whatsapp_words WHERE phone = '"
                + phone + "'") + count("whatsapp_user_ids WHERE phone = '" + phone + "'");
    }

    // ---------- helpers ----------

    /** A walk-in in the chair now with the number's yes; returns the visit (its thank-you is due at its end). */
    private UUID thankYouFor(String phone) {
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE status = 'IN_SERVICE'");
        Map<String, Object> body = new HashMap<>(Map.of("phone", phone, "whatsappOk", true, "waWords", WORDS));
        body.put("serviceIds", List.of(haircut));
        body.put("staffId", ravi.toString());
        Reply added = send(HttpMethod.POST, "/salon/walk-ins", body, token(owner, false), UUID.randomUUID());
        CLOCK.advance(Duration.ofSeconds(1));
        UUID visit = id(added);
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU' AND ref_id = '" + visit + "'")).isEqualTo(1);
        return visit;
    }

    private UUID messageOf(UUID visit) {
        return jdbc.queryForObject("SELECT id FROM whatsapp_messages WHERE kind = 'THANK_YOU' AND ref_id = ?",
                UUID.class, visit);
    }

    private String statusOf(UUID visit) {
        return jdbc.queryForObject("SELECT status FROM whatsapp_messages WHERE ref_id = ?", String.class, visit);
    }

    private Instant sendAt(UUID visit) {
        return jdbc.queryForObject("SELECT send_at FROM whatsapp_messages WHERE ref_id = ?", Timestamp.class, visit)
                .toInstant();
    }

    private String delivery(UUID message) {
        return jdbc.queryForObject("SELECT delivery FROM whatsapp_messages WHERE id = ?", String.class, message);
    }

    /** A thank-you row of a salon (no salon row: only the queue's order is looked at). */
    private UUID raw(UUID shop, Instant sendAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, status, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'THANK_YOU', ?, 'en', '{}', ?, 'WAITING', ?, ?)", id, shop,
                "98480" + String.format("%05d", ++people), UUID.randomUUID(), Timestamp.from(sendAt),
                Timestamp.from(sendAt), Timestamp.from(sendAt));
        return id;
    }

    /** The next message claimed, as a round would (its claim taken back, so the next call sees the rest). */
    private UUID claim(List<UUID> served) {
        List<WalkInWhatsAppStore.Message> m = store.claimDue(NOW, 1, served, false);
        if (m.isEmpty()) {
            return null;
        }
        jdbc.update("UPDATE whatsapp_messages SET status = 'SKIPPED' WHERE id = ?", m.get(0).id());
        return m.get(0).id();
    }

    /** MSG91's delivery report, as its webhook sends one (India time today). */
    private static String report(UUID ours, String phone, String wamid, String event, String time) {
        return "{\"crqid\":\"" + ours + "\",\"customerNumber\":\"91" + phone + "\",\"requestId\":\"r1\",\"uuid\":\""
                + wamid + "\",\"eventName\":\"" + event + "\",\"direction\":\"1\",\"integratedNumber\":\"919000000001\","
                + "\"templateName\":\"clozest_thank_you\",\"reason\":\"\",\"ts\":\"2026-12-16 " + time + "\"}";
    }

    /** A message someone wrote to our number, as MSG91's webhook sends it. */
    private static String incoming(String phone, String wamid, String text, String time) {
        return "{\"customerNumber\":\"91" + phone + "\",\"uuid\":\"" + wamid + "\",\"eventName\":\"inbound\","
                + "\"integratedNumber\":\"919000000001\",\"contentType\":\"text\",\"text\":\"" + text
                + "\",\"customerName\":\"Venu\",\"ts\":\"2026-12-16 " + time + "\"}";
    }

    private Reply webhook(String body, String secret) {
        return http.method(HttpMethod.POST).uri(java.net.URI.create(base() + WEBHOOK)).headers(h -> {
            if (secret != null) {
                h.set("X-Clozest-Webhook-Secret", secret);
            }
        }).contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> read(res));
    }

    private long shopCode() {
        Long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        return code == null ? 0 : code;
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "93" + String.format("%08d", ++people));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private UUID barber(String name) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", List.of(haircut)),
                owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", "08:00", "end", "22:00"));
        }
        Reply h = put("/salon/staff/" + id + "/hours", Map.of("version", map(s.body()).get("version"), "hours",
                hours), owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        return id;
    }

    private static List<Map<String, Object>> week() {
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(Map.of("weekday", d, "open", "08:00", "close", "22:00"));
        }
        return days;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who, boolean admin) {
        return jwt.issue(new AuthPrincipal(who, null, null, admin), sessions.currentGeneration(who)).token();
    }

    private Reply post(String path, Object body, UUID who) {
        return send(HttpMethod.POST, path, body, token(who, false), null);
    }

    private Reply put(String path, Object body, UUID who) {
        return send(HttpMethod.PUT, path, body, token(who, false), null);
    }

    private Reply admin(String path, Object body, UUID who) {
        return send(HttpMethod.POST, path, body, token(who, true), null);
    }

    private Reply adminGet(String path, UUID who) {
        return send(HttpMethod.GET, path, null, token(who, true), null);
    }

    private Reply send(HttpMethod method, String path, Object body, String token, UUID key) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path)).headers(h -> {
            h.setBearerAuth(token);
            if (key != null) {
                h.set("Idempotency-Key", key.toString());
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private String base() {
        return "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1";
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = text.isBlank() ? Map.of() : MAPPER.readValue(text, Object.class);
        } catch (RuntimeException notJson) {
            parsed = text;
        }
        return new Reply(status, parsed, text);
    }

    private static final tools.jackson.databind.ObjectMapper MAPPER = new tools.jackson.databind.ObjectMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) map(r.body()).get("id"));
    }

    private record Reply(int status, Object body, String text) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
