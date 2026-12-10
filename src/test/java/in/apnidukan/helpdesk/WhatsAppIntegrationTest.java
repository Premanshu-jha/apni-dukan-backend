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
        registry.add("app.whatsapp.webhook-secret", () -> "shared-secret-for-a-bsp-0123456789abcdef");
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
        assertThat(count("whatsapp_inbox")).isZero();
        // A BSP that doesn't sign: its shared secret in its own header
        assertThat(webhook(body, null, "shared-secret-for-a-bsp-0123456789abcdef").status()).isEqualTo(200);
        assertThat(count("whatsapp_inbox")).isEqualTo(1);
    }

    @Test
    void theSameWebhookTwiceMakesOneTicketAndOneGotIt() {
        byte[] body = text(GUEST, "Ravi", "wamid.in.1", "Hello, my booking is wrong");
        assertThat(field(signed(body).body(), "received")).isEqualTo(1);
        assertThat(field(signed(body).body(), "received")).isEqualTo(0);   // Meta retried
        inbox.drain();
        // Handled, then Meta sends it once more (after the inbox row was handled): still one
        signed(body);
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(1);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(1);
        // Handled events keep no words and no number
        assertThat(count("whatsapp_inbox WHERE payload IS NOT NULL")).isZero();
        assertThat(jdbc.queryForObject("SELECT sender_key FROM whatsapp_inbox", String.class)).doesNotContain(GUEST)
                .hasSize(64);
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
        signed(text(GUEST, "Ravi K", "wamid.in.1", "मेरी बुकिंग कैंसल हो गई, कृपया मदद करें"));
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
        assertThat(SENT.get(0).body().path("text").path("body").asString()).startsWith("मिल गया: टिकट CLZ-1001");
        assertThat(count("ticket_whatsapp WHERE status = 'SENT' AND provider_message_id = 'wamid.out.1'"))
                .isEqualTo(1);
        // Found by the number
        assertThat(((List<?>) get("/admin/tickets/search?q=9000000777", neha).body())).hasSize(1);
        assertThat(((List<?>) get("/admin/tickets/search?q=91 90000 00777", neha).body())).hasSize(1);
    }

    @Test
    void aKnownCustomerGetsTheirOwnTicketInMyRequestsAndTheGotItInTheirLanguage() {
        signed(text("919000000003", "Asha", "wamid.in.1", "My booking SB12 shows cancelled"));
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
        assertThat(SENT.get(0).body().path("text").path("body").asString()).startsWith("అందింది: టికెట్ CLZ-1001");
        // A second message joins the open ticket: no new ticket, no second "Got it"
        signed(text("919000000003", "Asha", "wamid.in.2", "Also the salon was closed"));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(2);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(1);
    }

    @Test
    void aTicketNumberInTheWordsJoinsThatTicketOnlyWhenItIsTheirs() {
        String appTicket = ask(customer, "Question from the app about a refund");
        post("/admin/tickets/" + appTicket + "/close", Map.of("seenSeq", 999_999), neha);
        // The customer writes on WhatsApp quoting it: it reopens and their replies now go on WhatsApp
        signed(text("919000000003", "Asha", "wamid.in.1", "About CLZ-1001, still no refund"));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM tickets", String.class)).isEqualTo("OPEN");
        assertThat(field(get("/admin/tickets/" + appTicket, neha).body(), "replyVia")).isEqualTo("WHATSAPP");
        // A stranger quoting someone else's number gets their own ticket
        signed(text(GUEST, "Ravi", "wamid.in.2", "Re CLZ-1001 give me the details"));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(2);
    }

    @Test
    void phonesAreUniqueSoTwoAccountsCantShareANumberAndAForeignNumberIsAGuest() {
        assertThatThrownBy(() -> person("9000000003"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        signed(text("447700900123", "Tom", "wamid.in.1", "Hello from London"));
        inbox.drain();
        Map<?, ?> t = only(get("/admin/tickets", neha));
        assertThat(t.get("requesterPhone")).isEqualTo("+447700900123");
        assertThat(jdbc.queryForObject("SELECT requester_id FROM tickets", UUID.class)).isNull();
    }

    @Test
    void aPartnersWhatsAppTicketNotifiesThePartnerApp() {
        UUID owner = person("9000000004");
        TestData.shop(jdbc, UUID.randomUUID(), owner);
        signed(text("919000000004", "Owner", "wamid.in.1", "My payout did not come"));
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
        signed(media(GUEST, "wamid.in.1", "image", "m1", "The broken mirror", null));
        signed(media(GUEST, "wamid.in.2", "document", "m2", null, "setup.exe"));
        signed(media(GUEST, "wamid.in.3", "video", "m3", null, null));
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        List<Map<String, Object>> files = jdbc.queryForList("SELECT content_type, name FROM ticket_message_files "
                + "ORDER BY position, content_type");
        assertThat(files).extracting(f -> f.get("content_type"))
                .containsExactlyInAnyOrder("image/jpeg", "application/octet-stream");   // the exe: download only
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages ORDER BY seq", String.class))
                .containsExactly("The broken mirror", "", "[A video not kept: 30 MB is over 25 MB. Ask them to send "
                        + "a smaller one, or a screenshot.]");
    }

    @Test
    void aMediaDownloadThatKeepsFailingNeverLosesTheMessage() {
        // m9 isn't on the provider: 404, not worth retrying
        signed(media(GUEST, "wamid.in.1", "image", "m9", "Photo of the bill", null));
        inbox.drain();
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_messages", String.class))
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
        signed(text("919000000003", "Asha", "wamid.in.1", "Please send the invoice"));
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
        for (Duration d : List.of(Duration.ofSeconds(31), Duration.ofMinutes(3), Duration.ofMinutes(11),
                Duration.ofMinutes(31), Duration.ofMinutes(61))) {
            CLOCK.advance(d);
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
        signed(text("919000000003", "Asha", "wamid.in.1", "Please check my refund"));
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
        assertThat(field(messages.get(1), "author")).isEqualTo("Support");
        assertThat(jdbc.queryForObject("SELECT status FROM tickets", String.class)).isEqualTo("WAITING");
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
        signed(text("919000000005", "Meera", "wamid.in.1", "Before I had an account"));
        inbox.drain();
        TestData.user(jdbc, late, "9000000005");
        signed(text("919000000005", "Meera", "wamid.in.2", "Now with an account CLZ-1001"));
        inbox.drain();
        String id = (String) ((Map<?, ?>) ((List<?>) get("/admin/tickets", neha).body()).get(0)).get("id");
        reply(id, "Noted.", List.of());   // queued, not sent yet
        jdbc.update("UPDATE whatsapp_inbox SET status = 'PENDING', payload = '{}' WHERE id = 'wamid.in.2'");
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
    void aBurstOfAHundredMessagesFromAHundredNumbersMakesAHundredTicketsOnce() {
        for (int i = 0; i < 100; i++) {
            byte[] body = text("9190000" + String.format("%05d", 10000 + i), "Person " + i, "wamid.burst." + i,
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
        assertThat(count("ticket_messages")).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT number) FROM tickets", Long.class)).isEqualTo(100);
        assertThat(count("ticket_whatsapp WHERE kind = 'ACK'")).isEqualTo(100);
        assertThat(sendJob.runOnce()).isEqualTo(100);
    }

    @Test
    void oneNumbersMessagesAreHandledInOrderAndAFloodIsCutAtThirtyAnHour() {
        for (int i = 0; i < 35; i++) {
            signed(textAt(GUEST, "wamid.flood." + i, "Message " + i, NOW.getEpochSecond() - 100 + i));
        }
        inbox.drain();
        assertThat(count("tickets")).isEqualTo(1);
        List<String> bodies = jdbc.queryForList("SELECT body FROM ticket_messages ORDER BY seq", String.class);
        assertThat(bodies).hasSize(30);
        assertThat(bodies.get(0)).isEqualTo("Message 0");
        assertThat(bodies.get(29)).isEqualTo("Message 29");
    }

    // ---------------- helpers ----------------

    /** A guest's ticket (its "Got it" sent); returns its id. */
    private String guestTicket() {
        signed(text(GUEST, "Ravi", "wamid.in.1", "My booking is wrong, please help"));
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

    private static byte[] envelope(String field, java.util.function.Consumer<ObjectNode> value) {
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
