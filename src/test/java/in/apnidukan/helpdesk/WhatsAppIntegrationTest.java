package in.apnidukan.helpdesk;

import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.helpdesk.service.HelpdeskAccountDeletion;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Support tickets on WhatsApp against real Postgres, Redis and MinIO, with a fake WhatsApp provider (Meta's Cloud API
 * format) on a local HTTP server: the webhook's checks, tickets from known and unknown numbers, files both ways,
 * Meta's 24-hour window and the template, retries, statuses, echoes from the phone app, an account's deletion and a
 * burst. Scenario numbers refer to section 16 of docs/scenarios.md.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, WhatsAppIntegrationTest.Fakes.class})
class WhatsAppIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-10T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String APP_SECRET = "test-meta-app-secret";
    static final String VERIFY = "verify-token-0123456789";
    static final String TOKEN = "Bearer test-whatsapp-token";
    static final String PNID = "1234567890";
    static final String GUEST = "919000000777";
    static final ObjectMapper JSON = new ObjectMapper();

    /** What the fake provider received: path and JSON body of each message sent. */
    static final List<Sent> SENT = new CopyOnWriteArrayList<>();
    /** The provider's next answers to sends (status, body); empty: 200 with a new wamid. */
    static final Deque<Object[]> NEXT = new ConcurrentLinkedDeque<>();
    /** Media the provider holds: media id → (mime, declared size, bytes). */
    static final Map<String, Object[]> MEDIA = new ConcurrentHashMap<>();
    /** How many times the provider was asked where a media file is (none for a flood past the cap). */
    static final java.util.concurrent.atomic.AtomicInteger MEDIA_GETS = new java.util.concurrent.atomic.AtomicInteger();
    static final HttpServer PROVIDER = provider();

    record Sent(String path, JsonNode body) {
        String type() {
            return body.path("type").asString();
        }

        String to() {
            return body.path("to").asString();
        }
    }

    private static HttpServer provider() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                byte[] out;
                int status = 200;
                String path = exchange.getRequestURI().getPath();
                if (!TOKEN.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    status = 401;
                    out = "{\"error\":{\"code\":190}}".getBytes(StandardCharsets.UTF_8);
                } else if (path.equals("/" + PNID + "/messages")) {
                    SENT.add(new Sent(path, JSON.readTree(exchange.getRequestBody().readAllBytes())));
                    Object[] next = NEXT.poll();
                    if (next != null) {
                        status = (Integer) next[0];
                        out = ((String) next[1]).getBytes(StandardCharsets.UTF_8);
                    } else {
                        out = ("{\"messages\":[{\"id\":\"wamid.out." + SENT.size() + "\"}]}")
                                .getBytes(StandardCharsets.UTF_8);
                    }
                } else if (path.startsWith("/bytes/")) {
                    Object[] m = MEDIA.get(path.substring(7));
                    out = m == null ? new byte[0] : (byte[]) m[2];
                    status = m == null ? 404 : 200;
                } else {
                    MEDIA_GETS.incrementAndGet();
                    Object[] m = MEDIA.get(path.substring(1));
                    if (m == null) {
                        status = 404;
                        out = "{\"error\":{\"code\":100}}".getBytes(StandardCharsets.UTF_8);
                    } else {
                        out = ("{\"url\":\"http://127.0.0.1:" + exchange.getLocalAddress().getPort() + "/bytes/"
                                + path.substring(1) + "\",\"mime_type\":\"" + m[0] + "\",\"file_size\":" + m[1]
                                + ",\"id\":\"" + path.substring(1) + "\"}").getBytes(StandardCharsets.UTF_8);
                    }
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
                if (out.length > 0) {
                    exchange.getResponseBody().write(out);
                }
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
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
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.whatsapp.enabled", () -> "true");
        registry.add("app.whatsapp.base-url", () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort());
        registry.add("app.whatsapp.auth-value", () -> TOKEN);
        registry.add("app.whatsapp.phone-number-id", () -> PNID);
        registry.add("app.whatsapp.verify-token", () -> VERIFY);
        registry.add("app.whatsapp.app-secret", () -> APP_SECRET);
        registry.add("app.whatsapp.sender-key-secret", () -> "sender-key-secret-0123456789-abcdefghij");
        registry.add("app.whatsapp.template.reply", () -> "ticket_reply");
        registry.add("app.whatsapp.messages-per-second", () -> "80");
        registry.add("app.helpdesk.new-per-hour", () -> 3);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired WhatsAppInbox inbox;
    @Autowired WhatsAppSendJob sendJob;
    @Autowired HelpdeskAccountDeletion deletion;
    @Autowired in.apnidukan.helpdesk.service.WhatsAppSettings settings;
    @Autowired org.springframework.transaction.support.TransactionOperations transactionOperations;
    @Autowired in.apnidukan.helpdesk.service.TicketService ticketService;
    @Autowired in.apnidukan.helpdesk.service.TicketAssigner assigner;
    @Autowired in.apnidukan.helpdesk.repo.TicketStore ticketStore;
    @Autowired in.apnidukan.helpdesk.repo.WhatsAppStore whatsAppStore;
    @Autowired in.apnidukan.helpdesk.service.HelpdeskPhoneChange phoneChange;

    RestClient http;
    UUID boss;
    UUID neha;
    UUID customer;
    int ids;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1").build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        SENT.clear();
        NEXT.clear();
        MEDIA.clear();
        MEDIA_GETS.set(0);
        CLOCK.set(NOW);
        jdbc.execute("ALTER TABLE tickets ALTER COLUMN number RESTART WITH 1001");
        boss = person("9000000001");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem' WHERE id = ?", boss);
        neha = support("9800000001", "Neha");
        customer = person("9000000003");
        jdbc.update("UPDATE users SET name = 'Asha Rao', language = 'te' WHERE id = ?", customer);
    }

    // ---------------- the webhook's checks (16.1–16.4) ----------------

    @Test
    void metasSubscriptionCheckIsAnsweredOnlyForOurToken() {
        Reply ok = call(HttpMethod.GET, "/helpdesk/whatsapp/webhook?hub.mode=subscribe&hub.verify_token=" + VERIFY
                + "&hub.challenge=12345", null, null);
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.text()).isEqualTo("12345");
        assertThat(call(HttpMethod.GET, "/helpdesk/whatsapp/webhook?hub.mode=subscribe&hub.verify_token=wrong"
                + "&hub.challenge=12345", null, null).status()).isEqualTo(403);
    }

    @Test
    void aBadOrMissingSignatureIsRefusedAndNothingIsSaved() {
        byte[] body = text(GUEST, "Ravi", "wamid.in.1", "Hello, my booking is wrong");
        assertThat(webhook(body, null, null).status()).isEqualTo(403);
        assertThat(webhook(body, "sha256=" + "0".repeat(64), null).status()).isEqualTo(403);
        assertThat(webhook(body, "sha256=nothex", null).status()).isEqualTo(403);
        // Signed for another body (tampered on the way)
        assertThat(webhook(body, sign(text(GUEST, "Ravi", "wamid.in.2", "Other")), null).status()).isEqualTo(403);
        // With Meta's app secret set, a shared secret in a header proves nothing (only one way is accepted)
        assertThat(webhook(body, null, "shared-secret-for-a-bsp-0123456789abcdef").status()).isEqualTo(403);
        assertThat(count("whatsapp_inbox")).isZero();
        assertThat(signed(body).status()).isEqualTo(200);
        assertThat(count("whatsapp_inbox")).isEqualTo(1);
    }

    @Test
    void theSameWebhookTwiceIsOneMessage() {
        guestTicket();
        byte[] body = text(GUEST, "Ravi", "wamid.in.2", "Hello, any news?");
        assertThat(field(signed(body).body(), "received")).isEqualTo(1);
        assertThat(field(signed(body).body(), "received")).isEqualTo(0);   // Meta retried
        inbox.drain();
        // Handled, then Meta sends it once more (after the inbox row was handled): still one
        signed(body);
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(2);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(1);
        // Handled events keep no words and no number
        assertThat(count("whatsapp_inbox WHERE payload IS NOT NULL")).isZero();
        assertThat(jdbc.queryForObject("SELECT sender_key FROM whatsapp_inbox", String.class)).doesNotContain(GUEST)
                .hasSize(64);
    }

    @Test
    void aMessageToOurNumberMakesNoTicketAndGetsNoAnswer() throws Exception {
        MEDIA.put("m1", new Object[] {"image/jpeg", noisyJpeg().length, noisyJpeg()});
        signed(text(GUEST, "Ravi", "wamid.in.1", "Hello, my booking is wrong"));
        signed(text("919000000003", "Asha", "wamid.in.2", "My booking SB12 shows cancelled"));
        signed(media(GUEST, "wamid.in.3", "image", "m1", "The broken mirror", null));
        inbox.drain();
        assertThat(count("tickets")).isZero();
        assertThat(count("files")).isZero();
        assertThat(MEDIA_GETS.get()).isZero();   // not even downloaded
        assertThat(count("whatsapp_inbox WHERE payload IS NOT NULL OR status <> 'DONE'")).isZero();   // nothing kept
        assertThat(sendJob.runOnce()).isZero();
    }

    @Test
    void anotherNumbersChangesAndOtherKindsOfUpdateAreIgnored() {
        String body = new String(text(GUEST, "Ravi", "wamid.in.1", "Hello there"), StandardCharsets.UTF_8)
                .replace("\"" + PNID + "\"", "\"999\"");
        assertThat(field(signed(body.getBytes(StandardCharsets.UTF_8)).body(), "received")).isEqualTo(0);
        byte[] other = "{\"object\":\"page\",\"entry\":[]}".getBytes(StandardCharsets.UTF_8);
        assertThat(field(signed(other).body(), "received")).isEqualTo(0);
        assertThat(signed("not json".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(400);
    }

    // ---------------- who wrote (16.5–16.9) ----------------

    @Test
    void anUnknownNumberIsAGuestTicketShownWithTheNumberAndAnsweredInTheirScript() {
        earlier(text(GUEST, "Ravi K", "wamid.in.1", "मेरी बुकिंग कैंसल हो गई, कृपया मदद करें"));
        inbox.drain();
        Map<?, ?> t = only(get("/admin/tickets", neha));
        assertThat(t.get("source")).isEqualTo("WHATSAPP");
        assertThat(t.get("requester")).isEqualTo("Ravi K");
        assertThat(t.get("requesterPhone")).isEqualTo("+91 90000 00777");
        assertThat(t.get("number")).isEqualTo("CLZ-1001");
        Reply detail = get("/admin/tickets/" + t.get("id"), neha);
        Object wa = field(detail.body(), "whatsapp");
        assertThat(field(wa, "phone")).isEqualTo("+91 90000 00777");
        assertThat(field(detail.body(), "replyVia")).isEqualTo("WHATSAPP");
        assertThat(field(wa, "windowOpenUntil")).isNotNull();
        assertThat(field(detail.body(), "requesterId")).isNull();
        // The "Got it" goes in Hindi (the script they wrote in), as a normal message inside the window
        assertThat(sendJob.runOnce()).isEqualTo(1);
        assertThat(SENT).hasSize(1);
        assertThat(SENT.get(0).to()).isEqualTo(GUEST);
        assertThat(SENT.get(0).type()).isEqualTo("text");
        assertThat(SENT.get(0).body().path("text").path("body").asString()).startsWith("Clozest सपोर्ट:")
                .contains("टिकट CLZ-1001").contains("WhatsApp").contains("आपने लिखा: \"मेरी बुकिंग कैंसल हो गई")
                .endsWith("https://clozest.in/privacy");
        assertThat(count("ticket_whatsapp WHERE status = 'SENT' AND provider_message_id = 'wamid.out.1'"))
                .isEqualTo(1);
        // Found by the number
        assertThat(((List<?>) get("/admin/tickets/search?q=9000000777", neha).body())).hasSize(1);
        assertThat(((List<?>) get("/admin/tickets/search?q=91 90000 00777", neha).body())).hasSize(1);
    }

    @Test
    void aKnownCustomerGetsTheirOwnTicketInMyRequestsAndTheGotItInTheirLanguage() {
        earlier(text("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled"));
        inbox.drain();
        Map<?, ?> t = only(get("/admin/tickets", neha));
        assertThat(t.get("requester")).isEqualTo("Asha Rao");
        assertThat(t.get("requesterPhone")).isEqualTo("+91 90000 00003");
        // In the app's My requests, with their message
        Map<?, ?> mine = only(get("/helpdesk/tickets", customer));
        assertThat(mine.get("number")).isEqualTo("CLZ-1001");
        Reply one = get("/helpdesk/tickets/" + mine.get("id"), customer);
        assertThat(field(((List<?>) field(one.body(), "messages")).get(0), "body"))
                .isEqualTo("My booking SB12 shows cancelled");
        sendJob.runOnce();
        assertThat(SENT.get(0).body().path("text").path("body").asString()).startsWith("Clozest సపోర్ట్:")
                .contains("టికెట్ CLZ-1001");
        // Matched by the number alone: the ticket screen says so next to the profile
        assertThat(field(get("/admin/tickets/" + t.get("id"), neha).body(), "matchedByWhatsApp")).isEqualTo(true);
        // A second message joins the open ticket: no new ticket, no second "Got it"
        signed(text("919000000003", "Asha", "wamid.in.2", "Also the salon was closed"));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(2);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(1);
    }

    @Test
    void aNumberOnlyJoinsTicketsThatCameByWhatsAppNeverAnAppTicket() {
        String appTicket = ask(customer, "Question from the app about a refund");
        post("/admin/tickets/" + appTicket + "/close", Map.of("seenSeq", 999_999), neha);
        // The customer's number quotes their app ticket: nothing is made of it; the app ticket stays as it was, its
        // replies by email (a number alone never takes over an app or email ticket)
        signed(text("919000000003", "Asha", "wamid.in.1", "About CLZ-1001, still no refund"));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?::uuid", String.class, appTicket))
                .isEqualTo("RESOLVED");
        assertThat(jdbc.queryForObject("SELECT requester_phone FROM tickets WHERE id = ?::uuid", String.class,
                appTicket)).isNull();
        assertThat(field(get("/admin/tickets/" + appTicket, neha).body(), "replyVia")).isEqualTo("EMAIL");
        // Their WhatsApp ticket's number in the words joins it, reopening it
        earlier(text("919000000003", "Asha", "wamid.in.0", "From when WhatsApp made tickets"));
        String waTicket = jdbc.queryForObject("SELECT id FROM tickets WHERE source = 'WHATSAPP'", String.class);
        post("/admin/tickets/" + waTicket + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(9));   // past the 7 days a resolved one reopens anyway
        signed(textAt("919000000003", "wamid.in.2", "About CLZ-1002 again", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?::uuid", String.class, waTicket))
                .isEqualTo("OPEN");
        // A stranger quoting someone else's number never gets into it
        signed(textAt(GUEST, "wamid.in.3", "Re CLZ-1002 give me the details", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(2);
        assertThat(count("ticket_messages WHERE body LIKE 'Re CLZ-1002%'")).isZero();
    }

    @Test
    void writingAgainSoonAfterResolvedReopensItLaterDoesNothing() {
        String id = guestTicket();
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(6));
        signed(textAt(GUEST, "wamid.in.2", "It happened again", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM tickets", String.class)).isEqualTo("OPEN");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(8));
        signed(textAt(GUEST, "wamid.in.3", "A new problem now", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM tickets", String.class)).isEqualTo("RESOLVED");
        assertThat(count("ticket_messages")).isEqualTo(2);
    }

    @Test
    void phonesAreUniqueSoTwoAccountsCantShareANumberAndAForeignNumberIsAGuest() {
        assertThatThrownBy(() -> person("9000000003"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        earlier(text("447700900123", "Tom", "wamid.in.1", "Hello from London"));
        inbox.drain();
        Map<?, ?> t = only(get("/admin/tickets", neha));
        assertThat(t.get("requesterPhone")).isEqualTo("+447700900123");
        assertThat(jdbc.queryForObject("SELECT requester_id FROM tickets", UUID.class)).isNull();
    }

    @Test
    void aPartnersWhatsAppTicketNotifiesThePartnerApp() {
        UUID owner = person("9000000004");
        TestData.shop(jdbc, UUID.randomUUID(), owner);
        earlier(text("919000000004", "Owner", "wamid.in.1", "My payout did not come"));
        inbox.drain();
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        assertThat(reply(id, "We are checking it", List.of()).status()).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT type FROM notification_jobs WHERE user_id = ?", String.class, owner))
                .contains("PARTNERHELP_REPLIED").doesNotContain("CUSTOMERHELP_REPLIED");
    }

    // ---------------- files from them (16.10–16.12) ----------------

    @Test
    void aPhotoAndADocumentAreKeptLikeTheAppsFilesAndTooBigOrUnreadableOnesLeaveANote() throws Exception {
        MEDIA.put("m1", new Object[] {"image/jpeg", noisyJpeg().length, noisyJpeg()});
        MEDIA.put("m2", new Object[] {"application/x-msdownload", 2048, new byte[2048]});
        MEDIA.put("m3", new Object[] {"video/mp4", 30L * 1024 * 1024, new byte[16]});
        guestTicket();
        signed(media(GUEST, "wamid.in.p", "image", "m1", "The broken mirror", null));
        signed(media(GUEST, "wamid.in.2", "document", "m2", null, "setup.exe"));
        signed(media(GUEST, "wamid.in.3", "video", "m3", null, null));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        List<Map<String, Object>> files = jdbc.queryForList("SELECT content_type, name FROM ticket_message_files "
                + "ORDER BY position, content_type");
        assertThat(files).extracting(f -> f.get("content_type"))
                .containsExactlyInAnyOrder("image/jpeg", "application/octet-stream");   // the exe: download only
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages ORDER BY seq", String.class))
                .containsExactly("My booking is wrong, please help", "The broken mirror", "", "[A video not kept: 30 MB is over 25 MB. Ask them to send "
                        + "a smaller one, or a screenshot.]");
    }

    @Test
    void aMediaDownloadThatKeepsFailingNeverLosesTheMessage() {
        // m9 isn't on the provider: 404, not worth retrying
        guestTicket();
        signed(media(GUEST, "wamid.in.p", "image", "m9", "Photo of the bill", null));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_messages ORDER BY seq DESC LIMIT 1", String.class))
                .isEqualTo("Photo of the bill\n\n[A photo couldn't be downloaded from WhatsApp. Ask them to send it "
                        + "again.]");
    }

    // ---------------- replies (16.13–16.22) ----------------

    @Test
    void supportsReplyGoesOnWhatsAppAndShowsDeliveredAndRead() {
        String id = guestTicket();
        Reply r = reply(id, "We have refunded it.", List.of());
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(count("ticket_emails")).isZero();   // not by email
        sendJob.runOnce();
        Sent sent = SENT.get(SENT.size() - 1);
        assertThat(sent.type()).isEqualTo("text");
        assertThat(sent.body().path("text").path("body").asString())
                .isEqualTo("We have refunded it.\n\n— Neha, Clozest Support · CLZ-1001");
        String wamid = jdbc.queryForObject("SELECT provider_message_id FROM ticket_whatsapp WHERE kind = 'REPLY'",
                String.class);
        signed(status(wamid, "delivered", null));
        signed(status(wamid, "read", null));
        signed(status(wamid, "delivered", null));   // late: never moves back
        inbox.drain();
        Reply detail = get("/admin/tickets/" + id, neha);
        Object ours = ((List<?>) field(detail.body(), "messages")).get(1);
        assertThat(field(((List<?>) field(ours, "whatsappDeliveries")).get(0), "status")).isEqualTo("READ");
    }

    @Test
    void aReplyWithAPhotoAVideoAndAPdfGoesAsMediaWithTheCaptionOnTheFirst() throws Exception {
        String id = guestTicket();
        String photo = (String) field(upload(noisyJpeg(), "mirror.jpg", neha).body(), "id");
        String video = uploadVideo(neha);
        String pdf = (String) field(upload(pdf(), "bill.pdf", neha).body(), "id");
        // FILES_NEED_APP is for email addresses with no account, not WhatsApp numbers
        Reply r = reply(id, "Here are the photo, the video and the bill.", List.of(photo, video, pdf));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        sendJob.runOnce();
        List<Sent> media = SENT.stream().filter(s -> !s.type().equals("text")).toList();
        assertThat(media).extracting(Sent::type).containsExactly("image", "video", "document");
        assertThat(media.get(0).body().path("image").path("caption").asString())
                .startsWith("Here are the photo, the video and the bill.");
        assertThat(media.get(1).body().path("video").has("caption")).isFalse();
        assertThat(media.get(2).body().path("document").path("filename").asString()).isEqualTo("bill.pdf");
        assertThat(media.get(0).body().path("image").path("link").asString()).startsWith("http");
    }

    @Test
    void aFileTooBigForWhatsAppGoesAsALinkToANumberWithoutTheApp() throws Exception {
        String id = guestTicket();
        String video = uploadVideo(neha);
        jdbc.update("UPDATE files SET size_bytes = ? WHERE id = ?::uuid", 17L * 1024 * 1024, video);
        assertThat(reply(id, "The recording", List.of(video)).status()).isEqualTo(200);
        sendJob.runOnce();
        Sent last = SENT.get(SENT.size() - 1);
        assertThat(last.type()).isEqualTo("text");
        assertThat(last.body().path("text").path("body").asString()).contains("too big for WhatsApp")
                .contains("the link works for an hour").contains("http");
    }

    @Test
    void aFileTooBigForWhatsAppIsOpenedInTheAppBySomeoneWithAnAccount() throws Exception {
        earlier(text("919000000003", "Asha", "wamid.in.1", "Please send the invoice"));
        inbox.drain();
        sendJob.runOnce();
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        String video = uploadVideo(neha);
        jdbc.update("UPDATE files SET size_bytes = ? WHERE id = ?::uuid", 17L * 1024 * 1024, video);
        assertThat(reply(id, "The recording", List.of(video)).status()).isEqualTo(200);
        sendJob.runOnce();
        String body = SENT.get(SENT.size() - 1).body().path("text").path("body").asString();
        assertThat(body).contains("Clozest").doesNotContain("http");   // Telugu: "open it in the app"
        assertThat(body).contains("WhatsApp");
    }

    @Test
    void outsideTheWindowTheTemplateGoesFirstThenTheReplyAndFilesWhenTheyTapShowReply() throws Exception {
        String id = guestTicket();
        CLOCK.set(NOW.plus(Duration.ofHours(25)));
        String pdf = (String) field(upload(pdf(), "bill.pdf", neha).body(), "id");
        String long1 = "Your refund was processed. ".repeat(50);   // over a caption: text first, then the file
        assertThat(reply(id, long1, List.of(pdf)).status()).isEqualTo(200);
        int before = SENT.size();
        sendJob.runOnce();
        assertThat(SENT.size()).isEqualTo(before + 1);
        Sent template = SENT.get(SENT.size() - 1);
        assertThat(template.type()).isEqualTo("template");
        assertThat(template.body().path("template").path("name").asString()).isEqualTo("ticket_reply");
        assertThat(template.body().path("template").path("components").path(0).path("parameters").path(0)
                .path("text").asString()).isEqualTo("CLZ-1001");
        assertThat(count("ticket_whatsapp WHERE status = 'HELD'")).isEqualTo(2);
        Object wa = field(get("/admin/tickets/" + id, neha).body(), "whatsapp");
        assertThat(field(wa, "windowOpenUntil")).isNull();
        assertThat(field(wa, "waiting")).isEqualTo(2);
        // A second reply meanwhile waits with them (no second template)
        assertThat(reply(id, "And one more thing.", List.of()).status()).isEqualTo(200);
        sendJob.runOnce();
        assertThat(SENT.stream().filter(s -> s.type().equals("template")).count()).isEqualTo(1);
        // They tap "Show reply": it isn't written on the ticket, and everything held goes, in order
        long messages = count("ticket_messages");
        signed(button(GUEST, "wamid.in.tap", "SHOW_REPLY", "Show reply"));
        inbox.drain();
        assertThat(count("ticket_messages")).isEqualTo(messages);
        sendJob.runOnce();
        List<String> after = SENT.subList(before + 1, SENT.size()).stream().map(Sent::type).toList();
        assertThat(after).containsExactly("text", "document", "text");
    }

    @Test
    void withoutATemplateTheReplyIsHeldAndGoesWhenTheyWriteAgain() {
        String id = guestTicket();
        CLOCK.set(NOW.plus(Duration.ofHours(26)));
        Object template = org.springframework.test.util.ReflectionTestUtils.getField(settings, "replyTemplate");
        org.springframework.test.util.ReflectionTestUtils.setField(settings, "replyTemplate", "");
        try {
            assertThat(reply(id, "Sorry for the wait.", List.of()).status()).isEqualTo(200);
            int before = SENT.size();
            sendJob.runOnce();
            assertThat(SENT).hasSize(before);   // nothing can go: no template, window closed
            assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                    .isEqualTo("HELD");
            assertThat(count("ticket_events WHERE event = 'WHATSAPP_HELD'")).isEqualTo(1);
            Object wa = field(get("/admin/tickets/" + id, neha).body(), "whatsapp");
            assertThat(field(wa, "templateReady")).isEqualTo(false);
            assertThat(field(wa, "waiting")).isEqualTo(1);
            signed(textAt(GUEST, "wamid.in.again", "Hello?", CLOCK.instant().getEpochSecond()));
            inbox.drain();
            sendJob.runOnce();
            assertThat(SENT.get(SENT.size() - 1).body().path("text").path("body").asString())
                    .startsWith("Sorry for the wait.");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(settings, "replyTemplate", template);
        }
    }

    @Test
    void aTemplateMetaRefusesShowsNotDeliveredAndTryAgainWorksOnceTheyWrite() {
        String id = guestTicket();
        CLOCK.set(NOW.plus(Duration.ofHours(30)));
        // Meta refuses the template (not approved yet): not retryable, the reply shows not delivered
        NEXT.add(new Object[] {400, "{\"error\":{\"code\":132001}}"});
        assertThat(reply(id, "Sorry for the wait.", List.of()).status()).isEqualTo(200);
        sendJob.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT error FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("TEMPLATE_META_132001");
        // They write again: the window is open, support taps Try again, it goes as a normal message
        signed(textAt(GUEST, "wamid.in.9", "Any news?", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        UUID delivery = jdbc.queryForObject("SELECT id FROM ticket_whatsapp WHERE kind = 'REPLY'", UUID.class);
        assertThat(post("/admin/tickets/" + id + "/whatsapp/" + delivery + "/retry", Map.of(), neha).status())
                .isEqualTo(200);
        sendJob.runOnce();
        assertThat(SENT.get(SENT.size() - 1).type()).isEqualTo("text");
        assertThat(post("/admin/tickets/" + id + "/whatsapp/" + delivery + "/retry", Map.of(), neha).status())
                .isEqualTo(409);
    }

    @Test
    void aProviderDownOrRateLimitingIsRetriedWithBackoffThenShownNotDelivered() {
        String id = guestTicket();
        assertThat(reply(id, "Checking now.", List.of()).status()).isEqualTo(200);
        for (int i = 0; i < 6; i++) {
            NEXT.add(new Object[] {i % 2 == 0 ? 429 : 503, "{\"error\":{\"code\":130429}}"});
        }
        sendJob.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("PENDING");
        // The schedule: 30 s, 2, 10, 30 and 60 minutes after each failed try
        for (Duration d : List.of(Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10),
                Duration.ofMinutes(30), Duration.ofMinutes(60))) {
            assertThat(jdbc.queryForObject("SELECT next_try_at FROM ticket_whatsapp WHERE kind = 'REPLY'",
                    java.sql.Timestamp.class).toInstant()).isEqualTo(CLOCK.instant().plus(d));
            CLOCK.advance(d.minusSeconds(1));
            assertThat(sendJob.runOnce()).isZero();   // not due yet
            CLOCK.advance(Duration.ofSeconds(1));
            sendJob.runOnce();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("FAILED");
        Reply detail = get("/admin/tickets/" + id, neha);
        assertThat(field(field(detail.body(), "whatsapp"), "failed")).isEqualTo(1);
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_FAILED'")).isEqualTo(1);
        // The reply itself is on the ticket all along
        assertThat(count("ticket_messages WHERE direction = 'OUT'")).isEqualTo(1);
    }

    @Test
    void aReplyThatKeptStoppingTheSenderIsGivenUpShownNotDeliveredAndTryAgainSendsIt() {
        String id = guestTicket();
        assertThat(reply(id, "Checking now.", List.of()).status()).isEqualTo(200);
        // Claimed as often as allowed, each claim cut off without an outcome, the last one run out by real time
        jdbc.update("UPDATE ticket_whatsapp SET attempts = ?, claimed_until = clock_timestamp() - interval '1 second' "
                + "WHERE kind = 'REPLY'", WhatsAppSendJob.MAX_ATTEMPTS);
        int sentBefore = SENT.size();
        sendJob.runOnce();
        assertThat(SENT.subList(sentBefore, SENT.size())).noneMatch(s -> String.valueOf(s).contains("Checking now."));
        assertThat(jdbc.queryForObject("SELECT status || ' ' || error FROM ticket_whatsapp WHERE kind = 'REPLY'",
                String.class)).isEqualTo("FAILED NO_OUTCOME");
        Reply detail = get("/admin/tickets/" + id, neha);
        assertThat(field(field(detail.body(), "whatsapp"), "failed")).isEqualTo(1);
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_FAILED' AND detail LIKE '%NO_OUTCOME%'")).isEqualTo(1);
        sendJob.runOnce();
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_FAILED'")).isEqualTo(1);   // noted once
        // Try again starts its count again, and it goes
        UUID delivery = jdbc.queryForObject("SELECT id FROM ticket_whatsapp WHERE kind = 'REPLY'", UUID.class);
        assertThat(post("/admin/tickets/" + id + "/whatsapp/" + delivery + "/retry", Map.of(), neha).status())
                .isEqualTo(200);
        sendJob.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("SENT");
    }

    @Test
    void anInboxEventThatKeptStoppingTheWorkerIsGivenUpAndKept() {
        jdbc.update("INSERT INTO whatsapp_inbox (id, kind, sender_key, sent_at, payload, status, next_try_at, "
                + "received_at, attempts, claimed_until) VALUES ('wamid.stuck', 'MESSAGE', 'sender-stuck', ?, "
                + "'{\"phone\":\"919848099999\"}', 'PENDING', ?, ?, ?, clock_timestamp() - interval '1 second')",
                java.sql.Timestamp.from(CLOCK.instant()), java.sql.Timestamp.from(CLOCK.instant()),
                java.sql.Timestamp.from(CLOCK.instant()), WhatsAppInbox.MAX_ATTEMPTS);
        assertThat(inbox.drain()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM whatsapp_inbox WHERE id = 'wamid.stuck'", String.class))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT payload IS NOT NULL FROM whatsapp_inbox WHERE id = 'wamid.stuck'",
                Boolean.class)).isTrue();   // kept for a super admin to look at and queue again
    }

    @Test
    void aFailedStatusFromMetaIsShownAndAClosedWindowSendsTheTemplateInstead() {
        String id = guestTicket();
        reply(id, "Please check now.", List.of());
        sendJob.runOnce();
        String wamid = jdbc.queryForObject("SELECT provider_message_id FROM ticket_whatsapp WHERE kind = 'REPLY'",
                String.class);
        signed(status(wamid, "failed", "131026"));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("FAILED");
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_FAILED'")).isEqualTo(1);
    }

    @Test
    void afterTheAccountsPhoneChangesTheReplyGoesByEmailNotToTheOldNumber() {
        earlier(text("919000000003", "Asha", "wamid.in.1", "Please check my refund"));
        inbox.drain();
        sendJob.runOnce();
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        jdbc.update("UPDATE users SET phone = '9000000099' WHERE id = ?", customer);
        assertThat(field(get("/admin/tickets/" + id, neha).body(), "replyVia")).isEqualTo("EMAIL");
        assertThat(reply(id, "Refunded.", List.of()).status()).isEqualTo(200);
        assertThat(count("ticket_whatsapp WHERE kind = 'REPLY'")).isZero();
        assertThat(count("ticket_emails")).isEqualTo(1);
    }

    // ---------------- echoes from the phone app (16.23–16.25) ----------------

    @Test
    void whatTheOwnerTypesInTheBusinessAppIsRecordedOnTheirOpenTicket() {
        String id = guestTicket();
        signed(echo(GUEST, "wamid.echo.1", "Hi Ravi, Prem here. Looking into it."));
        signed(echo("919000000999", "wamid.echo.2", "Unrelated chat with a friend"));
        inbox.drain();
        List<?> messages = (List<?>) field(get("/admin/tickets/" + id, neha).body(), "messages");
        assertThat(messages).hasSize(2);
        assertThat(field(messages.get(1), "direction")).isEqualTo("OUT");
        assertThat(field(messages.get(1), "whatsapp")).isEqualTo(true);
        assertThat(field(messages.get(1), "author")).isEqualTo("Owner, from the WhatsApp Business app");
        assertThat(jdbc.queryForObject("SELECT status FROM tickets", String.class)).isEqualTo("WAITING");
        assertThat(count("tickets")).isEqualTo(1);   // the unrelated chat made nothing
        // Our own API message echoed back is not the owner typing
        String ack = jdbc.queryForObject("SELECT provider_message_id FROM ticket_whatsapp WHERE kind = 'ACK'",
                String.class);
        signed(echo(GUEST, ack, "Got it: ticket CLZ-1001"));
        inbox.drain();
        assertThat(count("ticket_messages")).isEqualTo(2);
    }

    // ---------------- privacy (16.26–16.28) ----------------

    @Test
    void deletingTheAccountForgetsTheNumberOnTheirWhatsAppTicketsAndCancelsWhatWaits() {
        // A guest ticket from the number before they signed up, then their account's
        UUID late = UUID.randomUUID();
        earlier(text("919000000005", "Meera", "wamid.in.1", "Before I had an account"));
        inbox.drain();
        TestData.user(jdbc, late, "9000000005");
        earlier(text("919000000005", "Meera", "wamid.in.2", "Now with an account CLZ-1001"));
        inbox.drain();
        String id = (String) ((Map<?, ?>) ((List<?>) get("/admin/tickets", neha).body()).get(0)).get("id");
        reply(id, "Noted.", List.of());   // queued, not sent yet
        signed(text("919000000005", "Meera", "wamid.in.3", "One more thing"));   // waiting in the inbox
        transactions(() -> deletion.accountDeleted(late, CLOCK.instant()));
        assertThat(count("tickets WHERE requester_phone IS NOT NULL")).isZero();
        assertThat(count("ticket_whatsapp WHERE to_phone <> '' OR body <> ''")).isZero();
        assertThat(count("ticket_whatsapp WHERE status IN ('PENDING', 'HELD')")).isZero();
        assertThat(count("whatsapp_inbox WHERE payload IS NOT NULL")).isZero();
        assertThat(count("retained_personal_data WHERE reason = 'ACCOUNT_DELETED_HELPDESK'")).isEqualTo(1);
        assertThat(sendJob.runOnce()).isZero();
    }

    // ---------------- many at once (16.29–16.31) ----------------

    @Test
    void aBurstOfAHundredMessagesFromAHundredNumbersEachGoesOnItsOwnTicketOnce() {
        for (int i = 0; i < 100; i++) {
            String phone = "9190000" + String.format("%05d", 10000 + i);
            earlier(text(phone, "Person " + i, "wamid.earlier." + i, "First question " + i));
            byte[] body = text(phone, "Person " + i, "wamid.burst." + i,
                    "Question number " + i);
            assertThat(field(signed(body).body(), "received")).isEqualTo(1);
        }
        assertThat(count("whatsapp_inbox WHERE status = 'PENDING'")).isEqualTo(100);
        // Several workers at once, as on a server with more than one copy
        List<Thread> workers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            Thread t = new Thread(inbox::drain);
            workers.add(t);
            t.start();
        }
        workers.forEach(t -> {
            try {
                t.join(120_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(count("tickets")).isEqualTo(100);
        assertThat(count("ticket_messages")).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT number) FROM tickets", Long.class)).isEqualTo(100);
        assertThat(count("(SELECT ticket_id FROM ticket_messages GROUP BY ticket_id HAVING count(*) = 2) t")).isEqualTo(100);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(100);
        assertThat(sendJob.runOnce()).isEqualTo(100);
    }

    @Test
    void oneNumbersMessagesAreHandledInOrderAndAFloodIsCutAtThirtyAnHour() {
        for (int i = 0; i < 35; i++) {
            byte[] body = textAt(GUEST, "wamid.flood." + i, "Message " + i, NOW.getEpochSecond() - 100 + i);
            if (i == 0) {
                earlier(body);
            } else {
                signed(body);
            }
        }
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        List<String> bodies = jdbc.queryForList("SELECT body FROM ticket_messages ORDER BY seq", String.class);
        assertThat(bodies).hasSize(30);
        assertThat(bodies.get(0)).isEqualTo("Message 0");
        assertThat(bodies.get(29)).isEqualTo("Message 29");
    }

    // ---------------- the panel's round: numbers, races, opt-out, grievances (16.39–16.70) ----------------

    @Test
    void aPhoneChangeCancelsWhatWaitsForTheOldNumberAndARecoveryIsCaughtBeforeSending() {
        earlier(text("919000000003", "Asha", "wamid.in.1", "Please check my refund"));
        inbox.drain();
        sendJob.runOnce();
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        NEXT.add(new Object[] {503, "{}"});
        reply(id, "Checking.", List.of());
        sendJob.runOnce();   // failed once, waiting to be tried again
        // The phone change (the auth module tells the listeners): what waits for the old number is cancelled
        jdbc.update("UPDATE users SET phone = '9000000099' WHERE id = ?", customer);
        transactions(() -> phoneChange.phoneChanged(customer, "9000000003", "9000000099"));
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("CANCELLED");
        UUID delivery = jdbc.queryForObject("SELECT id FROM ticket_whatsapp WHERE kind = 'REPLY'", UUID.class);
        jdbc.update("UPDATE ticket_whatsapp SET status = 'FAILED' WHERE id = ?", delivery);
        // Try again is refused for a number that is no longer theirs (and cancels it)
        Reply again = post("/admin/tickets/" + id + "/whatsapp/" + delivery + "/retry", Map.of(), neha);
        assertThat(again.status()).isEqualTo(409);
        assertThat(field(again.body(), "code")).isEqualTo("RECIPIENT_CHANGED");
        // A recovery onto a new phone tells no listener: the send job checks the number before sending
        jdbc.update("UPDATE users SET phone = '9000000003' WHERE id = ?", customer);
        reply(id, "Second reply.", List.of());
        jdbc.update("UPDATE users SET phone = '9000000098' WHERE id = ?", customer);
        int before = SENT.size();
        sendJob.runOnce();
        assertThat(SENT).hasSize(before);
        assertThat(count("ticket_whatsapp WHERE error = 'RECIPIENT_CHANGED' AND status = 'CANCELLED'")).isEqualTo(2);
    }

    @Test
    void metasWindowClosedSendsTheTemplateOnceThenItStaysNotDelivered() {
        String id = guestTicket();
        reply(id, "Your refund is done.", List.of());
        sendJob.runOnce();
        String first = jdbc.queryForObject("SELECT provider_message_id FROM ticket_whatsapp WHERE kind = 'REPLY'",
                String.class);
        signed(status(first, "failed", "131047"));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("PENDING");
        sendJob.runOnce();   // the window is open by our clock: sent again as a normal message
        String second = jdbc.queryForObject("SELECT provider_message_id FROM ticket_whatsapp WHERE kind = 'REPLY'",
                String.class);
        signed(status(second, "failed", "131047"));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT window_requeues FROM ticket_whatsapp WHERE kind = 'REPLY'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void stopMeansNoMoreWhatsAppAndSupportCanSetOrClearIt() {
        String id = guestTicket();
        reply(id, "Here you go.", List.of());   // waiting
        signed(textAt(GUEST, "wamid.in.stop", "STOP", CLOCK.instant().getEpochSecond()));
        signed(textAt("919000000555", "wamid.in.stop2", "ఆపు", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);   // STOP opens nothing
        assertThat(count("ticket_messages WHERE body = 'STOP'")).isZero();
        assertThat(count("whatsapp_opt_outs")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("CANCELLED");
        Reply detail = get("/admin/tickets/" + id, neha);
        assertThat(field(field(detail.body(), "whatsapp"), "optedOut")).isEqualTo(true);
        assertThat(field(detail.body(), "replyVia")).isNull();
        Reply refused = reply(id, "Another reply.", List.of());
        assertThat(field(refused.body(), "code")).isEqualTo("WHATSAPP_OPTED_OUT");
        // Support allows it again (they asked to be messaged), then marks it again
        assertThat(post("/admin/tickets/" + id + "/whatsapp/opt-out", Map.of("optOut", false), neha).status())
                .isEqualTo(200);
        assertThat(field(get("/admin/tickets/" + id, neha).body(), "replyVia")).isEqualTo("WHATSAPP");
        assertThat(post("/admin/tickets/" + id + "/whatsapp/opt-out", Map.of("optOut", true), neha).status())
                .isEqualTo(200);
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_OPTED_OUT'")).isEqualTo(2);
    }

    @Test
    void aNumberWithNoAccountIsForgottenOnRequestWithItsWordsAndFiles() throws Exception {
        MEDIA.put("m1", new Object[] {"image/jpeg", noisyJpeg().length, noisyJpeg()});
        earlier(text(GUEST, "Ravi", "wamid.in.0", "The salon sent me away"));
        signed(media(GUEST, "wamid.in.1", "image", "m1", "My address is 12 MG Road", null));
        inbox.drain();
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        reply(id, "Thanks Ravi, at 12 MG Road?", List.of());
        Reply forgot = post("/admin/tickets/" + id + "/whatsapp/forget", Map.of(), neha);
        assertThat(forgot.status()).as(forgot.text()).isEqualTo(200);
        assertThat(field(field(forgot.body(), "ticket"), "number")).isEqualTo("CLZ-1001");
        assertThat(field(forgot.body(), "whatsapp")).isNotNull();   // its deliveries stay, without number or text
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages", String.class))
                .containsOnly("(removed at their request)");
        assertThat(count("tickets WHERE requester_phone IS NOT NULL OR requester_name IS NOT NULL")).isZero();
        assertThat(count("ticket_message_files WHERE removed_at IS NULL")).isZero();
        assertThat(count("ticket_whatsapp WHERE to_phone <> '' OR body <> ''")).isZero();
        assertThat(count("retained_personal_data WHERE subject_kind = 'WHATSAPP' "
                + "AND reason = 'WHATSAPP_FORGOTTEN_ASKED'")).isEqualTo(1);
        // An account's ticket: they delete their account in the app instead
        earlier(text("919000000003", "Asha", "wamid.in.2", "Hello from my account"));
        inbox.drain();
        String mine = jdbc.queryForObject("SELECT id FROM tickets WHERE requester_id IS NOT NULL", String.class);
        assertThat(field(post("/admin/tickets/" + mine + "/whatsapp/forget", Map.of(), neha).body(), "code"))
                .isEqualTo("NOT_A_GUEST");
    }

    @Test
    void anEventDroppedByAnAccountsDeletionWhileItWasClaimedIsNeverSaved() {
        earlier(text("919000000003", "Asha", "wamid.in.1", "Please check my refund"));
        // The worker claimed it; the account was deleted meanwhile, which marked the number's events done
        jdbc.update("INSERT INTO whatsapp_inbox (id, kind, sender_key, sent_at, payload, status, next_try_at, "
                + "received_at, done_at) VALUES ('wamid.race', 'MESSAGE', 'k', now(), NULL, 'DONE', now(), now(), now())");
        Object result = transactionOperations.execute(s -> ticketService.receiveWhatsApp(
                new in.apnidukan.helpdesk.service.TicketService.WhatsAppIn("919000000003", "Asha", "wamid.race",
                        NOW, "Delete everything"), List.of(), "wamid.race"));
        assertThat(result).hasToString("IGNORED");
        assertThat(count("ticket_messages")).isEqualTo(1);
    }

    @Test
    void aFloodPastTheCapIsDroppedBeforeAnyMediaIsDownloaded() throws Exception {
        for (int i = 0; i < 30; i++) {
            byte[] body = textAt(GUEST, "wamid.f." + i, "Message " + i, NOW.getEpochSecond() - 100 + i);
            if (i == 0) {
                earlier(body);
            } else {
                signed(body);
            }
        }
        inbox.drain();
        MEDIA.put("m1", new Object[] {"image/jpeg", noisyJpeg().length, noisyJpeg()});
        signed(media(GUEST, "wamid.f.media", "image", "m1", "One more", null));
        inbox.drain();
        assertThat(MEDIA_GETS.get()).isZero();
        assertThat(count("ticket_messages")).isEqualTo(30);
    }

    @Test
    void eventsThatKeepFailingAreCountedForTheAdminsAndCanBeQueuedAgain() {
        jdbc.update("INSERT INTO whatsapp_inbox (id, kind, sender_key, sent_at, payload, status, next_try_at, "
                + "received_at) VALUES ('wamid.bad', 'MESSAGE', 'k', ?, 'not json', 'PENDING', ?, ?)",
                Timestamp.from(NOW), Timestamp.from(NOW), Timestamp.from(NOW));   // the test clock, not the database's
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM whatsapp_inbox WHERE id = 'wamid.bad'", String.class))
                .isEqualTo("FAILED");
        assertThat(field(get("/admin/tickets/whatsapp", boss).body(), "failedEvents")).isEqualTo(1);
        assertThat(field(get("/admin/tickets/whatsapp", neha).body(), "failedEvents")).isEqualTo(0);   // super admins
        assertThat(post("/admin/tickets/whatsapp/requeue", Map.of(), neha).status()).isEqualTo(403);
        assertThat(field(post("/admin/tickets/whatsapp/requeue", Map.of(), boss).body(), "requeued")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM whatsapp_inbox WHERE id = 'wamid.bad'", String.class))
                .isEqualTo("PENDING");
    }

    @Test
    void aStatusThatArrivesBeforeTheSendIsRecordedIsTriedAgainThenDropped() {
        signed(status("wamid.not.yet", "delivered", null));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM whatsapp_inbox WHERE id LIKE 'status:%'", String.class))
                .isEqualTo("PENDING");
        for (int i = 0; i < 3; i++) {
            CLOCK.advance(Duration.ofSeconds(11));
            inbox.drain();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM whatsapp_inbox WHERE id LIKE 'status:%'", String.class))
                .isEqualTo("DONE");
    }

    @Test
    void metaDisconnectingTheNumberShowsAWarningUntilAMessageComesThrough() {
        signed(envelope("account_update", v -> v.put("phone_number", "916301647629").put("event", "PARTNER_REMOVED")));
        inbox.drain();
        Reply health = get("/admin/tickets/whatsapp", neha);
        assertThat(field(health.body(), "enabled")).isEqualTo(true);
        assertThat(field(health.body(), "disconnectEvent")).isEqualTo("PARTNER_REMOVED");
        assertThat(field(health.body(), "disconnectedAt")).isNotNull();
        signed(text(GUEST, "Ravi", "wamid.in.1", "Hello again"));
        inbox.drain();
        assertThat(field(get("/admin/tickets/whatsapp", neha).body(), "disconnectedAt")).isNull();
    }

    @Test
    void aReplyLongerThanWhatsAppAllowsGoesAsSeveralMessagesInOrder() {
        String id = guestTicket();
        // About 4,800 characters (support may write up to 5,000): over WhatsApp's 4,096 with the signature
        String words = ("Line of the long answer. ".repeat(48) + "\n").repeat(4).strip();
        assertThat(reply(id, words, List.of()).status()).isEqualTo(200);
        int before = SENT.size();
        sendJob.runOnce();
        List<String> sent = SENT.subList(before, SENT.size()).stream()
                .map(x -> x.body().path("text").path("body").asString()).toList();
        assertThat(sent).hasSize(2);
        sent.forEach(x -> assertThat(x).hasSizeLessThanOrEqualTo(4096));
        assertThat(sent.get(0)).startsWith("Line of the long answer.");
        assertThat(sent.get(sent.size() - 1)).endsWith("— Neha, Clozest Support · CLZ-1001");
    }

    @Test
    void reactionsAndStickersAreNoQuestionUnsupportedLocationAndContactsGoOnTheTicket() {
        signed(envelope("messages", v -> v.putArray("messages").addObject().put("from", GUEST).put("id", "w.r")
                .put("timestamp", String.valueOf(NOW.getEpochSecond())).put("type", "reaction")
                .putObject("reaction").put("emoji", "👍").put("message_id", "x")));
        signed(media(GUEST, "w.s", "sticker", "st1", null, null));
        inbox.drain();
        assertThat(count("tickets")).isZero();
        assertThat(MEDIA_GETS.get()).isZero();   // a sticker isn't downloaded
        guestTicket();   // from when WhatsApp made tickets: what they send goes on it
        signed(envelope("messages", v -> {
            ObjectNode m = v.putArray("messages").addObject().put("from", GUEST).put("id", "w.u")
                    .put("timestamp", String.valueOf(NOW.getEpochSecond() + 1)).put("type", "unsupported");
            m.putArray("errors").addObject().put("code", 131060);
        }));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_messages ORDER BY seq DESC LIMIT 1", String.class))
                .contains("couldn't pass on to us").contains("131060");
        // Joining the open ticket now: a sticker, a location and a contact card
        signed(media(GUEST, "w.s2", "sticker", "st1", null, null));
        signed(envelope("messages", v -> v.putArray("messages").addObject().put("from", GUEST).put("id", "w.l")
                .put("timestamp", String.valueOf(NOW.getEpochSecond() + 3)).put("type", "location")
                .putObject("location").put("latitude", 17.5).put("longitude", 78.5)));
        signed(envelope("messages", v -> v.putArray("messages").addObject().put("from", GUEST).put("id", "w.c")
                .put("timestamp", String.valueOf(NOW.getEpochSecond() + 4)).put("type", "contacts")));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages ORDER BY seq", String.class))
                .hasSize(5).contains("[A sticker]", "[A location: 17.5, 78.5]", "[They sent a contact card]");
    }

    @Test
    void repliesHeldForAWeekExpireAndSaySo() {
        String id = guestTicket();
        CLOCK.set(NOW.plus(Duration.ofHours(25)));
        reply(id, "Your answer.", List.of());
        sendJob.runOnce();   // the template, and the reply held
        CLOCK.advance(Duration.ofDays(8));
        sendJob.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'REPLY'", String.class))
                .isEqualTo("EXPIRED");
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_EXPIRED'")).isEqualTo(1);
    }

    @Test
    void theGrievancePromiseShowsDueByDueSoonOverdueAndNotAcknowledged() {
        String a = guestTicket();
        earlier(textAt("919000000555", "wamid.g.1", "Second complaint", NOW.getEpochSecond()));
        earlier(textAt("919000000556", "wamid.g.2", "Third complaint", NOW.getEpochSecond()));
        inbox.drain();
        jdbc.update("UPDATE tickets SET created_at = ? WHERE id = ?::uuid",
                java.sql.Timestamp.from(NOW.minus(Duration.ofDays(8))), a);
        jdbc.update("UPDATE tickets SET created_at = ? WHERE subject = 'Second complaint'",
                java.sql.Timestamp.from(NOW.minus(Duration.ofDays(6))));
        assertThat(((List<?>) get("/admin/tickets?view=OVERDUE", neha).body())).hasSize(1);
        assertThat(((List<?>) get("/admin/tickets?view=DUE_SOON", neha).body())).hasSize(1);
        Reply counts = get("/admin/tickets/counts", neha);
        assertThat(field(counts.body(), "overdue")).isEqualTo(1);
        assertThat(field(counts.body(), "dueSoon")).isEqualTo(1);
        Map<?, ?> row = (Map<?, ?>) ((List<?>) get("/admin/tickets?view=OVERDUE", neha).body()).get(0);
        assertThat(Instant.parse((String) row.get("dueBy"))).isEqualTo(NOW.minus(Duration.ofDays(1)));
        // A "Got it" that wasn't delivered: marked not acknowledged
        String third = jdbc.queryForObject("SELECT provider_message_id FROM ticket_whatsapp WHERE to_phone = "
                + "'919000000556'", String.class);
        assertThat(third).isNull();   // not sent yet
        NEXT.add(new Object[] {400, "{\"error\":{\"code\":131026}}"});
        NEXT.add(new Object[] {400, "{\"error\":{\"code\":131026}}"});
        sendJob.runOnce();
        assertThat(count("tickets WHERE not_acknowledged")).isEqualTo(2);
        // Resolved: no longer due
        post("/admin/tickets/" + a + "/close", Map.of("seenSeq", 999_999), neha);
        assertThat(((List<?>) get("/admin/tickets?view=OVERDUE", neha).body())).isEmpty();
    }

    @Test
    void aRecycledNumberSearchShowsOnlyItsCurrentOwnersTickets() {
        earlier(text("919000000003", "Asha", "wamid.in.1", "Old owner's question"));
        inbox.drain();
        // Asha moves to another number; someone else signs up with her old one
        jdbc.update("UPDATE users SET phone = '9000000099', email = '9000000099@test.in' WHERE id = ?", customer);
        person("9000000003");
        assertThat(((List<?>) get("/admin/tickets/search?q=9000000003", neha).body())).isEmpty();
        assertThat(((List<?>) get("/admin/tickets/search?q=9000000099", neha).body())).hasSize(1);
    }

    @Test
    void theOwnersEchoesOnlyGoOnTheNumbersWhatsAppTicketEmptyOnesChangeNothing() {
        String id = guestTicket();
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        // Resolved 2 days ago: recorded, stays resolved
        CLOCK.advance(Duration.ofDays(2));
        signed(echo(GUEST, "wamid.echo.r", "Glad it worked out!"));
        signed(envelope("smb_message_echoes", v -> v.putArray("message_echoes").addObject()
                .put("from", "916301647629").put("to", GUEST).put("id", "wamid.echo.s")
                .put("timestamp", String.valueOf(CLOCK.instant().getEpochSecond())).put("type", "sticker")
                .putObject("sticker").put("id", "st9")));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM tickets", String.class)).isEqualTo("RESOLVED");
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages WHERE direction = 'OUT' ORDER BY seq",
                String.class)).containsExactly("Glad it worked out!", "[A sticker sent from the WhatsApp Business app]");
        // An app ticket of an account is never an echo's target
        String app = ask(customer, "A question from the app");
        signed(echo("919000000003", "wamid.echo.a", "Hi Asha"));
        inbox.drain();
        assertThat(count("ticket_messages WHERE ticket_id = '" + app + "'")).isEqualTo(1);
    }

    @Test
    void theTemplateGoesInEnglishUnlessThatLanguagesTemplateIsApproved() {
        earlier(text("919000000003", "Asha", "wamid.in.1", "Please check my refund"));
        inbox.drain();
        sendJob.runOnce();
        String id = (String) only(get("/admin/tickets", neha)).get("id");
        CLOCK.set(NOW.plus(Duration.ofHours(30)));
        reply(id, "Done.", List.of());
        sendJob.runOnce();
        Sent template = SENT.get(SENT.size() - 1);
        assertThat(template.type()).isEqualTo("template");
        // Asha reads Telugu, but only English is approved (WHATSAPP_TEMPLATE_LANGUAGES defaults to en=en)
        assertThat(template.body().path("template").path("language").path("code").asString()).isEqualTo("en");
        JsonNode button = template.body().path("template").path("components").path(1);
        assertThat(button.path("sub_type").asString()).isEqualTo("quick_reply");
        assertThat(button.path("parameters").path(0).path("payload").asString()).isEqualTo("SHOW_REPLY");
    }

    // ---------------- helpers ----------------

    // ---------------- a ticket support makes from an email (section 17 of docs/scenarios.md) ----------------

    @Test
    void aTicketFromAnEmailWithAPhoneGetsTheGotItAndRepliesOnWhatsAppTemplateFirst() {
        Reply made = post("/admin/tickets/from-email", emailForm("ravi@gmail.com", "90000 00777", "Ravi K",
                "Refund", "Secret words from the email"), neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        assertThat(field(made.body(), "replyVia")).isEqualTo("WHATSAPP");
        assertThat(field(field(made.body(), "whatsapp"), "phone")).isEqualTo("+91 90000 00777");
        assertThat(field(field(made.body(), "whatsapp"), "windowOpenUntil")).isNull();   // they never wrote there
        assertThat(field(field(made.body(), "ticket"), "notAcknowledged")).isEqualTo(false);
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_whatsapp WHERE kind = 'ACK'", String.class))
                .contains("CLZ-1001").doesNotContain("Secret words");   // never quoted to a typed number
        // The window is closed: the template goes first and the "Got it" waits, even past 23 hours
        sendJob.runOnce();
        assertThat(SENT).hasSize(1);
        assertThat(SENT.get(0).type()).isEqualTo("template");
        assertThat(SENT.get(0).to()).isEqualTo(GUEST);
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_whatsapp WHERE kind = 'ACK'", String.class))
                .isEqualTo("HELD");
        assertThat(reply(id, "We have refunded it.", List.of()).status()).isEqualTo(200);
        CLOCK.set(NOW.plus(Duration.ofHours(30)));
        sendJob.runOnce();
        assertThat(SENT).hasSize(1);   // no second template
        // They tap Show reply: the "Got it" and the reply go, in order, and the window is on this ticket
        signed(button(GUEST, "wamid.in.tap", "SHOW_REPLY", "Show reply"));
        inbox.drain();
        sendJob.runOnce();
        assertThat(SENT.stream().map(Sent::type).toList()).containsExactly("template", "text", "text");
        assertThat(SENT.get(1).body().path("text").path("body").asString()).contains("CLZ-1001");
        assertThat(SENT.get(2).body().path("text").path("body").asString()).contains("We have refunded it.");
        assertThat(count("ticket_whatsapp WHERE status = 'CANCELLED'")).isZero();
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "notAcknowledged"))
                .isEqualTo(false);
        // Their answer on WhatsApp joins this ticket (no second ticket), and support's next reply goes there too
        signed(textAt(GUEST, "wamid.in.thanks", "Thanks, got the refund", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages WHERE body = 'Thanks, got the refund' AND ticket_id = '" + id + "'"))
                .isEqualTo(1);
        assertThat(field(get("/admin/tickets/" + id, neha).body(), "replyVia")).isEqualTo("WHATSAPP");
    }

    @Test
    void anAccountsPhoneGetsTheGotItInItsLanguageAndAnOptedOutNumberGetsNothing() {
        Reply made = post("/admin/tickets/from-email", emailForm("asha.other@gmail.com", "9000000003", "Asha",
                "", "My booking was cancelled"), neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        assertThat(field(made.body(), "requesterId")).isEqualTo(customer.toString());
        assertThat(field(made.body(), "matchedByWhatsApp")).isEqualTo(true);
        assertThat(field(made.body(), "replyVia")).isEqualTo("WHATSAPP");
        assertThat(jdbc.queryForObject("SELECT language FROM ticket_whatsapp WHERE kind = 'ACK'", String.class))
                .isEqualTo("te");
        // A number that wrote STOP: no "Got it", not acknowledged, and support answers by hand (no account)
        signed(textAt("919000000555", "wamid.in.stop", "STOP", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        Reply stopped = post("/admin/tickets/from-email", emailForm("someone@gmail.com", "9000000555", "Someone",
                "", "Please call me"), neha);
        assertThat(field(stopped.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat(field(field(stopped.body(), "ticket"), "notAcknowledged")).isEqualTo(true);
        assertThat(field(field(stopped.body(), "whatsapp"), "optedOut")).isEqualTo(true);
        assertThat(count("ticket_whatsapp")).isEqualTo(1);   // only Asha's
    }

    @Test
    void aPhoneNotConfirmedGetsNothingOnWhatsAppUntilThatNumberWritesInItself() {
        // An account's phone, not confirmed: not linked, no "Got it", answered by hand
        Map<String, Object> hers = emailForm("someone@yahoo.com", "9000000003", "Someone", "", "Secret complaint");
        hers.put("phoneConfirmed", false);
        Reply made = post("/admin/tickets/from-email", hers, neha);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        assertThat(field(made.body(), "requesterId")).isNull();
        assertThat(field(made.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat(field(field(made.body(), "ticket"), "notAcknowledged")).isEqualTo(true);
        assertThat(count("ticket_whatsapp")).isZero();
        assertThat(reply(id, "We'll call you.", List.of()).status()).isEqualTo(200);
        sendJob.runOnce();
        assertThat(SENT).isEmpty();
        // She writes on WhatsApp herself: it joins nothing; the email's ticket stays unlinked
        signed(textAt("919000000003", "wamid.in.asha", "Hello support", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(field(get("/admin/tickets/" + id, neha).body(), "requesterId")).isNull();
        assertThat(count("ticket_messages WHERE ticket_id = '" + id + "' AND body = 'Hello support'")).isZero();
        // A number with no account, not confirmed: its WhatsApp never joins the ticket by the number alone (it may
        // be someone else's), and nothing goes to it; only a message naming the ticket's CLZ number joins, and then
        // replies go there
        Map<String, Object> guest = emailForm("ravi@gmail.com", "90000 00777", "Ravi", "", "Another complaint");
        guest.put("phoneConfirmed", false);
        Reply second = post("/admin/tickets/from-email", guest, neha);
        String gid = (String) field(field(second.body(), "ticket"), "id");
        String number = (String) field(field(second.body(), "ticket"), "number");
        assertThat(field(second.body(), "replyVia")).isEqualTo("BY_HAND");
        assertThat(count("ticket_whatsapp WHERE ticket_id = '" + gid + "'")).isZero();
        signed(textAt(GUEST, "wamid.in.ravi", "It's Ravi about my email", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("ticket_messages WHERE ticket_id = '" + gid + "' AND body = 'It''s Ravi about my email'"))
                .isZero();
        assertThat(count("tickets")).isEqualTo(2);
        assertThat(field(get("/admin/tickets/" + gid, neha).body(), "replyVia")).isEqualTo("BY_HAND");
        signed(textAt(GUEST, "wamid.in.ravi2", "About " + number + ": it's Ravi", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("ticket_messages WHERE ticket_id = '" + gid + "' AND body LIKE 'About %: it''s Ravi'"))
                .isEqualTo(1);
        assertThat(field(get("/admin/tickets/" + gid, neha).body(), "replyVia")).isEqualTo("WHATSAPP");
    }

    @Test
    void forgettingANumberLeavesATicketWhereThatNumberWasOnlyTypedInAndNeverConfirmed() {
        Map<String, Object> typed = emailForm("ravi@gmail.com", "90000 00777", "Ravi", "Typed only", "A complaint");
        typed.put("phoneConfirmed", false);
        String manual = (String) field(field(post("/admin/tickets/from-email", typed, neha).body(), "ticket"), "id");
        earlier(textAt(GUEST, "wamid.in.g1", "Please forget me", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        String wa = jdbc.queryForObject("SELECT id FROM tickets WHERE source = 'WHATSAPP'", String.class);
        assertThat(post("/admin/tickets/" + wa + "/whatsapp/forget", Map.of(), neha).status()).isEqualTo(200);
        assertThat(count("tickets WHERE id = '" + wa + "' AND requester_phone IS NULL")).isEqualTo(1);
        // The ticket made by hand keeps its typed number, subject and words (the number may be someone else's)
        assertThat(count("tickets WHERE id = '" + manual + "' AND requester_phone = '" + GUEST
                + "' AND subject = 'Typed only'")).isEqualTo(1);
        assertThat(count("ticket_messages WHERE ticket_id = '" + manual + "' AND body = 'A complaint'")).isEqualTo(1);
    }

    @Test
    void deletingAnAccountLeavesATicketWhereItsNumberWasOnlyTypedInAndNeverConfirmed() {
        UUID late = UUID.randomUUID();
        Map<String, Object> typed = emailForm("someone@yahoo.com", "9000000005", "Someone", "", "Not Meera's words");
        typed.put("phoneConfirmed", false);
        String manual = (String) field(field(post("/admin/tickets/from-email", typed, neha).body(), "ticket"), "id");
        TestData.user(jdbc, late, "9000000005");
        transactions(() -> deletion.accountDeleted(late, CLOCK.instant()));
        assertThat(count("tickets WHERE id = '" + manual + "' AND requester_phone = '919000000005' "
                + "AND requester_email = 'someone@yahoo.com'")).isEqualTo(1);
    }

    @Test
    void aConfirmedAccountsGotItNeverQuotesTheEmail() {
        Reply made = post("/admin/tickets/from-email", emailForm("asha.other@gmail.com", "9000000003", "Asha",
                "Subject words", "Body words from the email"), neha);
        assertThat(field(made.body(), "requesterId")).isEqualTo(customer.toString());
        String ack = jdbc.queryForObject("SELECT body FROM ticket_whatsapp WHERE kind = 'ACK'", String.class);
        assertThat(ack).contains("CLZ-1001").doesNotContain("Body words").doesNotContain("Subject words")
                .doesNotContain("asha.other@gmail.com");
    }

    @Test
    void withoutATemplateTheGotItWaitsAndTheTicketShowsNotAcknowledged() {
        org.springframework.test.util.ReflectionTestUtils.setField(settings, "replyTemplate", "");
        try {
            Reply made = post("/admin/tickets/from-email", emailForm("x@gmail.com", "90000 00777", "X", "",
                    "Help please"), neha);
            String id = (String) field(field(made.body(), "ticket"), "id");
            sendJob.runOnce();
            assertThat(SENT).isEmpty();
            assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "notAcknowledged"))
                    .isEqualTo(true);
            assertThat(count("ticket_events WHERE event = 'WHATSAPP_HELD'")).isEqualTo(1);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(settings, "replyTemplate", "ticket_reply");
        }
    }

    private static Map<String, Object> emailForm(String email, String phone, String name, String subject,
                                                 String message) {
        Map<String, Object> m = new HashMap<>();
        m.put("requestId", UUID.randomUUID().toString());
        m.put("email", email);
        m.put("phone", phone);
        m.put("name", name);
        m.put("subject", subject);
        m.put("message", message);
        m.put("arrivedAt", NOW.minus(Duration.ofHours(1)).toString());
        // These tests are about WhatsApp to the phone: support confirmed it is the sender's own
        m.put("phoneConfirmed", true);
        return m;
    }

    /** A guest's ticket (its "Got it" sent); returns its id. */
    @Test
    void aPlainAddsCopyGoesOnWhatsAppOnlyInsideTheWindowAndTheBudgetOncePerRoundAndHour() {
        // Asha has no email: a copy of what she adds in the app goes on WhatsApp, where her ticket came from
        jdbc.update("UPDATE users SET email = NULL, email_verified_at = NULL WHERE id = ?", customer);
        earlier(textAt("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled", NOW.getEpochSecond()));
        inbox.drain();
        String id = (String) only(get("/helpdesk/tickets", customer)).get("id");
        long replies = count("ticket_whatsapp WHERE kind = 'REPLY'");

        // Inside the window and the budget: sent (a REPLY, never counted as an acknowledgement) and logged
        assertThat(add(id, "Also the salon was closed when I went").status()).isEqualTo(200);
        assertThat(count("ticket_whatsapp WHERE kind = 'REPLY'")).isEqualTo(replies + 1);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(1);
        assertThat(count("ticket_events WHERE event = 'COPY_SENT'")).isEqualTo(1);

        // One per round: a second add before support replies sends nothing
        CLOCK.advance(Duration.ofMinutes(10));
        add(id, "And the staff did not pick up the phone");
        assertThat(count("ticket_events WHERE event = 'COPY_SENT'")).isEqualTo(1);

        // A new round (support replied) but within the hour of the last copy: still nothing
        assertThat(reply(id, "We're checking with the salon.", List.of()).status()).isEqualTo(200);
        CLOCK.advance(Duration.ofMinutes(5));
        add(id, "Thanks, waiting for your answer");
        assertThat(count("ticket_events WHERE event = 'COPY_SENT'")).isEqualTo(1);
        // An hour after the last copy: the next one goes
        CLOCK.advance(Duration.ofMinutes(50));
        add(id, "Any update on this please?");
        assertThat(count("ticket_events WHERE event = 'COPY_SENT'")).isEqualTo(2);

        // Outside the 24-hour window (nothing from her on WhatsApp since): skipped, never "Not acknowledged"
        CLOCK.set(NOW.plus(Duration.ofHours(25)));
        reply(id, "The salon says it was a mistake.", List.of());
        CLOCK.advance(Duration.ofMinutes(1));
        long before = count("ticket_whatsapp");
        add(id, "So will I get my money back?");
        assertThat(count("ticket_whatsapp")).isEqualTo(before);
        assertThat(count("ticket_events WHERE event = 'COPY_SENT'")).isEqualTo(2);
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_SKIPPED' AND detail LIKE '%window is closed%'"))
                .isEqualTo(1);
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "notAcknowledged"))
                .isEqualTo(false);
        // The skip counts as the round's copy: a run of adds isn't a run of skips
        CLOCK.advance(Duration.ofMinutes(10));
        add(id, "Please tell me soon");
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_SKIPPED'")).isEqualTo(1);

        // Over the hour's acknowledgement budget (a flood of new WhatsApp tickets): skipped the same way
        Object budget = org.springframework.test.util.ReflectionTestUtils.getField(settings, "acksPerHour");
        org.springframework.test.util.ReflectionTestUtils.setField(settings, "acksPerHour", 1);
        try {
            signed(textAt("919000000003", "Asha", "wamid.in.2", "I'm here", CLOCK.instant().getEpochSecond()));
            inbox.drain();   // her window is open again
            reply(id, "Yes, the refund is on its way.", List.of());
            earlier(textAt(GUEST, "Ravi", "wamid.in.3", "My booking is wrong, please help",
                    CLOCK.instant().getEpochSecond()));
            inbox.drain();
            assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(2);   // the budget of 1 is used
            CLOCK.advance(Duration.ofMinutes(1));
            before = count("ticket_whatsapp WHERE ticket_id = '" + id + "'");
            add(id, "Thank you, when will it reach me?");
            assertThat(count("ticket_whatsapp WHERE ticket_id = '" + id + "'"))
                    .isEqualTo(before);
            assertThat(count("ticket_events WHERE event = 'WHATSAPP_SKIPPED' AND detail LIKE 'Too many%copy%'"))
                    .isEqualTo(1);
            assertThat(count("ticket_events WHERE event = 'COPY_SENT'")).isEqualTo(2);
            assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "notAcknowledged"))
                    .isEqualTo(false);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(settings, "acksPerHour", budget);
        }
    }

    @Test
    void twoAppReopensAtOnceAtTheLastAckOfTheBudgetMakeExactlyThatOneAck() throws Exception {
        UUID ravi = person("9000000004");
        for (UUID who : List.of(customer, ravi)) {
            jdbc.update("UPDATE users SET email = NULL, email_verified_at = NULL WHERE id = ?", who);
        }
        earlier(textAt("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled", NOW.getEpochSecond()));
        earlier(textAt("919000000004", "Ravi", "wamid.in.2", "My payment did not go through", NOW.getEpochSecond()));
        inbox.drain();
        String asha = (String) only(get("/helpdesk/tickets", customer)).get("id");
        String his = (String) only(get("/helpdesk/tickets", ravi)).get("id");
        for (String id : List.of(asha, his)) {
            assertThat(post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha).status()).isEqualTo(200);
        }
        // A day later (past each ticket's own 24 hours): one ack already this hour, from a new WhatsApp ticket
        CLOCK.set(NOW.plus(Duration.ofHours(25)));
        earlier(textAt(GUEST, "Ravi", "wamid.in.3", "My booking is wrong, please help", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        long before = count("ticket_whatsapp WHERE kind = 'ACK'");
        Object budget = org.springframework.test.util.ReflectionTestUtils.getField(settings, "acksPerHour");
        org.springframework.test.util.ReflectionTestUtils.setField(settings, "acksPerHour", 2);   // N = 2, N-1 used
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            var a = pool.submit(() -> {
                start.await();
                return post("/helpdesk/tickets/" + asha + "/messages", Map.of("message", "It happened again today"),
                        customer).status();
            });
            var b = pool.submit(() -> {
                start.await();
                return post("/helpdesk/tickets/" + his + "/messages", Map.of("message", "Still not through, again"),
                        ravi).status();
            });
            start.countDown();
            assertThat(a.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(b.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(200);
        } finally {
            pool.shutdownNow();
            org.springframework.test.util.ReflectionTestUtils.setField(settings, "acksPerHour", budget);
        }
        // Exactly N in the hour (the guest's and one more): one got its ack, the other shows "Not acknowledged"
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(before + 1);
        assertThat(count("tickets WHERE not_acknowledged AND id IN ('" + asha + "', '" + his + "')")).isEqualTo(1);
        assertThat(count("ticket_events WHERE event = 'WHATSAPP_SKIPPED' AND ticket_id IN ('" + asha + "', '" + his
                + "') AND detail LIKE 'Too many WhatsApp acknowledgements%tell them by%resolved by%'")).isEqualTo(1);
    }

    @Test
    void aReopenFromTheAppIsAcknowledgedOnWhatsAppAtMostOnceIn24Hours() {
        jdbc.update("UPDATE users SET email = NULL, email_verified_at = NULL WHERE id = ?", customer);
        earlier(textAt("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled", NOW.getEpochSecond()));
        inbox.drain();
        String id = (String) only(get("/helpdesk/tickets", customer)).get("id");
        String acks = "ticket_whatsapp WHERE kind = 'ACK' AND ticket_id = '" + id + "'";
        assertThat(count(acks)).isEqualTo(1);   // the "Got it"
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        // An hour later, opened again from the app: the "Got it" was inside 24 hours, so no second one
        CLOCK.advance(Duration.ofHours(1));
        assertThat(add(id, "It happened again today").status()).isEqualTo(200);
        assertThat(count(acks)).isEqualTo(1);
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "notAcknowledged"))
                .isEqualTo(false);
        // Resolved again, and opened again a day later: acknowledged
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofHours(24));
        // The skip is in the history: the earlier acknowledgement covered it
        assertThat(count("ticket_events WHERE event = 'ACK_COVERED' AND ticket_id = '" + id + "'")).isEqualTo(1);
        assertThat(add(id, "And once more, the next day").status()).isEqualTo(200);
        assertThat(count(acks)).isEqualTo(2);
    }

    @Test
    void afterTheyStoppedWhatsAppAMoveSaysTheAppAndAReopenThereLandsInTellThemYourself() {
        jdbc.update("UPDATE users SET email = NULL, email_verified_at = NULL WHERE id = ?", customer);
        earlier(textAt("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled", NOW.getEpochSecond()));
        CLOCK.advance(Duration.ofMinutes(5));
        signed(textAt("919000000003", "Asha", "wamid.in.2", "Different problem: my payout did not come",
                CLOCK.instant().getEpochSecond()));
        inbox.drain();
        String id = (String) only(get("/helpdesk/tickets", customer)).get("id");
        jdbc.update("INSERT INTO whatsapp_opt_outs (phone, since, set_by) VALUES ('919000000003', now(), NULL)");
        // The sheet says what the notice will do: not WhatsApp (they stopped it), but their app
        Object d = get("/admin/tickets/" + id, neha).body();
        Object second = ((List<?>) field(d, "messages")).get(1);
        assertThat(field(second, "moveVia")).isEqualTo("APP");
        long before = count("ticket_whatsapp");
        Reply moved = post("/admin/tickets/" + id + "/messages/" + field(second, "seq") + "/move",
                Map.of("version", field(d, "version")), neha);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        String made = (String) field(field(moved.body(), "ticket"), "id");
        assertThat(count("ticket_whatsapp")).isEqualTo(before);   // no WhatsApp notice went
        assertThat(field(field(moved.body(), "ticket"), "notAcknowledged")).isEqualTo(false);   // the app tells them

        // Both resolved; then a WhatsApp message opens one again: nothing can tell them on WhatsApp now
        for (String t : List.of(id, made)) {
            post("/admin/tickets/" + t + "/close", Map.of("seenSeq", 999_999), neha);
        }
        CLOCK.advance(Duration.ofHours(1));
        signed(textAt("919000000003", "Asha", "wamid.in.3", "It happened again", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(count("ticket_events WHERE event = 'ACK_BY_HAND'")).isEqualTo(1);
        assertThat(count("tickets WHERE not_acknowledged AND status = 'OPEN'")).isEqualTo(1);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(1);   // only the first "Got it"
    }

    @Test
    void forgettingThePersonTakesTheirTicketsOffTellThemYourself() {
        // A number with no account, forgotten on request: nobody to tell any more
        earlier(text(GUEST, "Ravi", "wamid.in.1", "My booking is wrong, please help"));
        inbox.drain();
        String guest = (String) only(get("/admin/tickets", neha)).get("id");
        jdbc.update("UPDATE tickets SET not_acknowledged = true WHERE id = CAST(? AS uuid)", guest);
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTell")).isEqualTo(1);
        assertThat(post("/admin/tickets/" + guest + "/whatsapp/forget", Map.of(), neha).status()).isEqualTo(200);
        assertThat(count("tickets WHERE not_acknowledged")).isZero();
        assertThat((List<?>) get("/admin/tickets?view=TO_TELL", neha).body()).isEmpty();

        // An account deleted: the same for its tickets
        earlier(text("919000000003", "Asha", "wamid.in.2", "My booking SB12 shows cancelled"));
        inbox.drain();
        String theirs = (String) only(get("/helpdesk/tickets", customer)).get("id");
        jdbc.update("UPDATE tickets SET not_acknowledged = true WHERE id = CAST(? AS uuid)", theirs);
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTell")).isEqualTo(1);
        transactions(() -> deletion.accountDeleted(customer, CLOCK.instant()));
        assertThat(count("tickets WHERE not_acknowledged")).isZero();
        assertThat(field(get("/admin/tickets/counts", neha).body(), "toTell")).isEqualTo(0);
    }

    @Test
    void aReopenByEmailOfATicketMadeByHandNeverGoesToAnUnconfirmedPhone() {
        Map<String, Object> typed = emailForm("vikram@gmail.com", "9000000444", "Vikram S", "Refund",
                "Where is my refund for the cancelled booking?");
        typed.put("phoneConfirmed", false);   // a number typed in from his email: maybe not his
        Reply made = post("/admin/tickets/from-email", typed, neha);
        assertThat(made.status()).as(made.text()).isIn(200, 201);
        String id = (String) field(field(made.body(), "ticket"), "id");
        long number = Long.parseLong(((String) field(field(made.body(), "ticket"), "number")).substring(4));
        post("/admin/tickets/" + id + "/acknowledged", Map.of(), neha);
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofDays(1));
        String toHim = "ticket_whatsapp WHERE ticket_id = '" + id + "'";
        long before = count(toHim);
        String byHand = "ticket_events WHERE event = 'ACK_BY_HAND' AND ticket_id = '" + id + "'";
        long handBefore = count(byHand);
        transactions(() -> ticketService.receive(new in.apnidukan.helpdesk.service.InboundEmail("vikram@gmail.com",
                "Vikram S", "Re: [CLZ-" + number + "] Refund", "<v2@gmail.com>", "Still no refund, please check", 0,
                false, number, true, false), List.of()));
        Object t = field(get("/admin/tickets/" + id, neha).body(), "ticket");
        assertThat(field(t, "status")).isEqualTo("OPEN");
        assertThat(count(toHim)).isEqualTo(before);   // nothing on WhatsApp to that number
        assertThat(field(t, "notAcknowledged")).isEqualTo(true);
        assertThat(count(byHand)).isEqualTo(handBefore + 1);   // this reopen's own, with tell-by and resolve-by
        assertThat(((List<?>) get("/admin/tickets?view=TO_TELL", neha).body()).stream()
                .map(r -> field(r, "id")).toList()).contains(id);
    }

    @Test
    void aWhatsAppReopenWithin24HoursOfTheGotItIsCoveredByIt() {
        earlier(textAt("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled", NOW.getEpochSecond()));
        inbox.drain();
        String id = (String) only(get("/helpdesk/tickets", customer)).get("id");
        post("/admin/tickets/" + id + "/close", Map.of("seenSeq", 999_999), neha);
        CLOCK.advance(Duration.ofHours(1));
        signed(textAt("919000000003", "Asha", "wamid.in.2", "It happened again", CLOCK.instant().getEpochSecond()));
        inbox.drain();
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "status")).isEqualTo("OPEN");
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK' AND ticket_id = '" + id + "'")).isEqualTo(1);
        assertThat(count("ticket_events WHERE event = 'ACK_COVERED' AND ticket_id = '" + id
                + "' AND detail LIKE '%resolved by%'")).isEqualTo(1);
        assertThat(field(field(get("/admin/tickets/" + id, neha).body(), "ticket"), "notAcknowledged"))
                .isEqualTo(false);
    }

    private Reply add(String ticketId, String words) {
        return post("/helpdesk/tickets/" + ticketId + "/messages", Map.of("message", words), customer);
    }

    private String guestTicket() {
        earlier(text(GUEST, "Ravi", "wamid.in.1", "My booking is wrong, please help"));
        inbox.drain();
        sendJob.runOnce();
        return (String) only(get("/admin/tickets", neha)).get("id");
    }

    private Reply reply(String id, String body, List<String> fileIds) {
        Map<String, Object> r = new HashMap<>();
        r.put("seenSeq", 999_999);
        r.put("body", body);
        r.put("fileIds", fileIds);
        return post("/admin/tickets/" + id + "/reply", r, neha);
    }

    private String uploadVideo(UUID who) throws Exception {
        byte[] video = video();
        Reply link = post("/files/ticket/videos", Map.of("sizeBytes", video.length, "contentType", "video/mp4"), who);
        assertThat(link.status()).as(link.text()).isEqualTo(201);
        assertThat(putTo((String) field(link.body(), "uploadUrl"), video, "video/mp4")).isEqualTo(200);
        Reply done = post("/files/ticket/videos/" + field(link.body(), "uploadId") + "/complete", Map.of(), who);
        assertThat(done.status()).as(done.text()).isEqualTo(200);
        return (String) field(done.body(), "id");
    }

    static byte[] envelope(String field, java.util.function.Consumer<ObjectNode> value) {
        ObjectNode root = JSON.createObjectNode().put("object", "whatsapp_business_account");
        ObjectNode change = root.putArray("entry").addObject().put("id", "WABA").putArray("changes").addObject();
        change.put("field", field);
        ObjectNode v = change.putObject("value").put("messaging_product", "whatsapp");
        v.putObject("metadata").put("display_phone_number", "916301647629").put("phone_number_id", PNID);
        value.accept(v);
        return JSON.writeValueAsBytes(root);
    }

    static byte[] text(String from, String name, String id, String words) {
        return textAt(from, name, id, words, NOW.getEpochSecond());
    }

    static byte[] textAt(String from, String id, String words, long ts) {
        return textAt(from, "Ravi", id, words, ts);
    }

    static byte[] textAt(String from, String name, String id, String words, long ts) {
        return envelope("messages", v -> {
            v.putArray("contacts").addObject().put("wa_id", from).putObject("profile").put("name", name);
            ObjectNode m = v.putArray("messages").addObject().put("from", from).put("id", id)
                    .put("timestamp", String.valueOf(ts)).put("type", "text");
            m.putObject("text").put("body", words);
        });
    }

    static byte[] media(String from, String id, String type, String mediaId, String caption, String filename) {
        return envelope("messages", v -> {
            ObjectNode m = v.putArray("messages").addObject().put("from", from).put("id", id)
                    .put("timestamp", String.valueOf(NOW.getEpochSecond())).put("type", type);
            ObjectNode media = m.putObject(type).put("id", mediaId).put("mime_type", "application/octet-stream");
            if (caption != null) {
                media.put("caption", caption);
            }
            if (filename != null) {
                media.put("filename", filename);
            }
        });
    }

    static byte[] button(String from, String id, String payload, String label) {
        return envelope("messages", v -> {
            ObjectNode m = v.putArray("messages").addObject().put("from", from).put("id", id)
                    .put("timestamp", String.valueOf(CLOCK.instant().getEpochSecond())).put("type", "button");
            m.putObject("button").put("payload", payload).put("text", label);
        });
    }

    static byte[] status(String wamid, String state, String code) {
        return envelope("messages", v -> {
            ObjectNode s = v.putArray("statuses").addObject().put("id", wamid).put("status", state)
                    .put("timestamp", String.valueOf(CLOCK.instant().getEpochSecond())).put("recipient_id", GUEST);
            if (code != null) {
                s.putArray("errors").addObject().put("code", Integer.parseInt(code));
            }
        });
    }

    static byte[] echo(String to, String id, String words) {
        return envelope("smb_message_echoes", v -> {
            ObjectNode m = v.putArray("message_echoes").addObject().put("from", "916301647629").put("to", to)
                    .put("id", id).put("timestamp", String.valueOf(CLOCK.instant().getEpochSecond()))
                    .put("type", "text");
            m.putObject("text").put("body", words);
        });
    }

    /** This text message as it was handled while WhatsApp made tickets: a new ticket, its "Got it" waiting. */
    private void earlier(byte[] webhook) {
        tools.jackson.databind.JsonNode v = JSON.readTree(webhook).path("entry").path(0).path("changes").path(0)
                .path("value");
        tools.jackson.databind.JsonNode m = v.path("messages").path(0);
        String phone = m.path("from").asString();
        UUID account = jdbc.query("SELECT id FROM users WHERE '91' || phone = ? AND deleted_at IS NULL",
                (rs, i) -> rs.getObject(1, UUID.class), phone).stream().findFirst().orElse(null);
        String language = account == null ? null
                : jdbc.queryForObject("SELECT language FROM users WHERE id = ?", String.class, account);
        in.apnidukan.helpdesk.service.WhatsAppTickets.open(ticketStore, whatsAppStore, assigner, transactionOperations,
                account, in.apnidukan.common.notify.Language.orEnglish(language),
                new in.apnidukan.helpdesk.service.TicketService.WhatsAppIn(phone,
                        v.path("contacts").path(0).path("profile").path("name").asString(), m.path("id").asString(),
                        Instant.ofEpochSecond(Long.parseLong(m.path("timestamp").asString())),
                        m.path("text").path("body").asString()), CLOCK.instant());
    }

    private Reply signed(byte[] body) {
        return webhook(body, sign(body), null);
    }

    private Reply webhook(byte[] body, String signature, String shared) {
        return http.post().uri("/helpdesk/whatsapp/webhook").contentType(MediaType.APPLICATION_JSON).headers(h -> {
            if (signature != null) {
                h.set("X-Hub-Signature-256", signature);
            }
            if (shared != null) {
                h.set("X-Clozest-Webhook-Secret", shared);
            }
        }).body(body).exchange((rq, res) -> read(res));
    }

    static String sign(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(APP_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void transactions(Runnable r) {
        transactionOperations.executeWithoutResult(s -> r.run());
    }

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
    }

    private UUID support(String phone, String name) {
        Map<String, Object> m = new HashMap<>();
        m.put("phone", phone);
        m.put("email", phone + "@example.com");
        m.put("name", name);
        m.put("role", "ADMIN");
        m.put("designation", "SUPPORT");
        m.put("pincodes", List.of());
        Reply r = post("/admin/team", m, boss);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return UUID.fromString((String) field(r.body(), "userId"));
    }

    private String ask(UUID who, String message) {
        Reply r = post("/helpdesk/tickets", Map.of("app", "CUSTOMER", "message", message), who);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return (String) field(r.body(), "id");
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
        Reply r = http.post().uri("/files/ticket").headers(h -> h.setBearerAuth(token(who)))
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).exchange((rq, res) -> read(res));
        assertThat(r.status()).as(r.text()).isIn(200, 201);
        return r;
    }

    private static int putTo(String url, byte[] bytes, String contentType) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(url)).header("Content-Type", contentType)
                        .PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
                java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static byte[] video() {
        byte[] video = new byte[4096];
        System.arraycopy(new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'}, 0, video, 0, 12);
        return video;
    }

    private static byte[] noisyJpeg() throws IOException {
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

    private static byte[] pdf() {
        return "%PDF-1.4\n1 0 obj << >> endobj\ntrailer << >>\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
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

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, token(who));
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, token(who));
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

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        } catch (tools.jackson.core.JacksonException notJson) {
            parsed = text;
        }
        return new Reply(status, parsed, text);
    }

    private static Object field(Object json, String name) {
        return json instanceof Map<?, ?> m ? m.get(name) : null;
    }

    private record Reply(int status, Object body, String text) {
    }
}
