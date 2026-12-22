package in.apnidukan.helpdesk.service;

import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.notify.WhatsAppTemplates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The exact request MSG91 receives for the thank-you, against a fake MSG91, and how each of its answers is read. */
class Msg91WhatsAppTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> authkey = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private final AtomicReference<JsonNode> body = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int status = 200;
    private volatile String answer = "{\"status\":\"success\",\"hasError\":false,\"errors\":null,"
            + "\"request_id\":\"req-1\",\"data\":\"Your request is in process\"}";
    private HttpServer server;

    private Msg91WhatsApp client() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            path.set(exchange.getRequestURI().toString());
            authkey.set(exchange.getRequestHeaders().getFirst("authkey"));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            byte[] in = exchange.getRequestBody().readAllBytes();
            body.set(in.length == 0 ? null : JSON.readTree(in));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        server.start();
        return new Msg91WhatsApp(settings("http://127.0.0.1:" + server.getAddress().getPort()
                + "/api/v5/whatsapp/whatsapp-outbound-message/bulk/"));
    }

    static Msg91Settings settings(String url) {
        return new Msg91Settings("msg91", false, "91 90000 00001", "key-1", url, "s".repeat(32), "");
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void theThankYouGoesAsOneNumberWithOurIdAndNamedValuesInAJsonBody() throws Exception {
        Msg91WhatsApp wa = client();
        UUID ours = UUID.fromString("11111111-2222-3333-4444-555555555555");
        String id = wa.sendTemplate("919848012345", "clozest_thank_you", "en", List.of("Sharma Hair", "1043"), null,
                ours);
        assertThat(id).isEqualTo("req-1");
        assertThat(path.get()).as("no query string: the number never goes in an address")
                .isEqualTo("/api/v5/whatsapp/whatsapp-outbound-message/bulk/");
        assertThat(authkey.get()).isEqualTo("key-1");
        assertThat(contentType.get()).isEqualTo("application/json");
        assertThat(body.get().toString()).isEqualTo("{\"integrated_number\":\"919000000001\",\"content_type\":"
                + "\"template\",\"CRQID\":\"" + ours + "\",\"payload\":{\"messaging_product\":\"whatsapp\",\"type\":"
                + "\"template\",\"template\":{\"name\":\"clozest_thank_you\",\"language\":{\"code\":\"en\",\"policy\":"
                + "\"deterministic\"},\"to_and_components\":[{\"to\":[\"919848012345\"],\"components\":{\"body_1\":"
                + "{\"type\":\"text\",\"value\":\"Sharma Hair\"},\"body_2\":{\"type\":\"text\",\"value\":\"1043\"}},"
                + "\"CRQID\":\"" + ours + "\"}]}}}");
    }

    @Test
    void hasErrorIsAClearRefusalAndNoRequestIdMayHaveGone() throws Exception {
        Msg91WhatsApp wa = client();
        answer = "{\"status\":\"fail\",\"hasError\":true,\"errors\":\"Template not approved\"}";
        WhatsAppTemplates.Failed refused = failed(wa);
        assertThat(refused.unknown()).isFalse();
        assertThat(refused.retryable()).isFalse();
        assertThat(refused.reason()).isEqualTo("MSG91_REFUSED");
        for (String noId : List.of("{\"status\":\"success\",\"hasError\":false}", "", "not json", "{\"request_id\":\"\"}")) {
            answer = noId;
            WhatsAppTemplates.Failed f = failed(wa);
            assertThat(f.unknown()).as(noId).isTrue();
            assertThat(f.reason()).isEqualTo("MSG91_NO_REQUEST_ID");
        }
        answer = "{\"hasError\":false,\"data\":{\"request_id\":\"req-2\"}}";
        assertThat(wa.sendTemplate("919848012345", "t", "en", List.of(), null, UUID.randomUUID())).isEqualTo("req-2");
    }

    @Test
    void gatewaysAndNoAnswerMayHaveGoneWhileOtherStatusesAreClear() throws Exception {
        Msg91WhatsApp wa = client();
        answer = "{}";
        for (int s : new int[] {502, 504}) {
            status = s;
            assertThat(failed(wa).unknown()).as("HTTP " + s).isTrue();
        }
        for (int s : new int[] {429, 500, 503}) {
            status = s;
            WhatsAppTemplates.Failed f = failed(wa);
            assertThat(f.unknown()).as("HTTP " + s).isFalse();
            assertThat(f.retryable()).as("HTTP " + s).isTrue();
        }
        for (int s : new int[] {400, 401, 403}) {
            status = s;
            WhatsAppTemplates.Failed f = failed(wa);
            assertThat(f.unknown()).isFalse();
            assertThat(f.retryable()).isFalse();
        }
        server.stop(0);   // nobody answers
        server = null;
        assertThat(failed(wa).unknown()).isTrue();
    }

    @Test
    void onlyTemplatesGoThroughMsg91AndABadNumberIsNeverSent() throws Exception {
        Msg91WhatsApp wa = client();
        assertThatThrownBy(() -> wa.sendText("919848012345", "Hi"))
                .isInstanceOfSatisfying(WhatsAppProvider.ProviderException.class,
                        e -> assertThat(e.reason()).isEqualTo("NOT_WITH_MSG91"));
        assertThatThrownBy(() -> wa.sendMedia("919848012345", "image", "https://x", null, null))
                .isInstanceOf(WhatsAppProvider.ProviderException.class);
        assertThatThrownBy(() -> wa.sendTemplate("98480 12345", "t", "en", List.of(), null, UUID.randomUUID()))
                .isInstanceOf(WhatsAppProvider.ProviderException.class);
        assertThat(calls.get()).isZero();
    }

    private static WhatsAppTemplates.Failed failed(Msg91WhatsApp wa) {
        try {
            wa.sendTemplate("919848012345", "clozest_thank_you", "en", List.of("A", "1"), null, UUID.randomUUID());
        } catch (WhatsAppProvider.ProviderException e) {
            return ClozestTemplates.failed(e);
        }
        throw new AssertionError("it was taken");
    }
}
