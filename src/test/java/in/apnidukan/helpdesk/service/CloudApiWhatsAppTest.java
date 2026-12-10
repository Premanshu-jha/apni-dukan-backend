package in.apnidukan.helpdesk.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The exact requests a provider in Meta's format receives, against a fake one, and how its refusals are read. */
class CloudApiWhatsAppTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<JsonNode> body = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answer = "{\"messages\":[{\"id\":\"wamid.1\"}]}";
    private HttpServer server;

    private CloudApiWhatsApp client(String header, String phoneNumberId, boolean viaBase) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().toString());
            auth.set(exchange.getRequestHeaders().getFirst(header));
            byte[] in = exchange.getRequestBody().readAllBytes();
            body.set(in.length == 0 ? null : JSON.readTree(in));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        WhatsAppSettings s = new WhatsAppSettings(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                header, "key-1", phoneNumberId, "verify-token-0123456789", "secret", "X", "", "lookaside.fbsbx.com",
                viaBase, "ticket_reply", "en=en_US", "SHOW_REPLY", 300, 20);
        return new CloudApiWhatsApp(s);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void metaDirectlySendsToThePhoneNumbersMessagesWithTheBearerToken() throws Exception {
        CloudApiWhatsApp wa = client("Authorization", "PNID", false);
        assertThat(wa.sendText("919848012345", "Hello")).isEqualTo("wamid.1");
        assertThat(path.get()).isEqualTo("/PNID/messages");
        assertThat(auth.get()).isEqualTo("key-1");
        assertThat(body.get().toString()).isEqualTo("{\"messaging_product\":\"whatsapp\",\"recipient_type\":"
                + "\"individual\",\"to\":\"919848012345\",\"type\":\"text\",\"text\":{\"preview_url\":false,"
                + "\"body\":\"Hello\"}}");
        wa.sendTemplate("919848012345", "ticket_reply", "en_US", List.of("CLZ-1043"));
        assertThat(body.get().path("template").toString()).isEqualTo("{\"name\":\"ticket_reply\",\"language\":"
                + "{\"code\":\"en_US\"},\"components\":[{\"type\":\"body\",\"parameters\":[{\"type\":\"text\","
                + "\"text\":\"CLZ-1043\"}]}]}");
        wa.sendMedia("919848012345", "document", "https://r2/x", "Your bill", "bill.pdf");
        assertThat(body.get().path("document").toString())
                .isEqualTo("{\"link\":\"https://r2/x\",\"caption\":\"Your bill\",\"filename\":\"bill.pdf\"}");
        wa.sendMedia("919848012345", "image", "https://r2/y", null, "ignored.jpg");
        assertThat(body.get().path("image").toString()).isEqualTo("{\"link\":\"https://r2/y\"}");
    }

    @Test
    void aBspWithoutAPhoneNumberIdSendsToItsOwnMessagesWithItsOwnHeader() throws Exception {
        CloudApiWhatsApp wa = client("D360-API-KEY", "", true);
        wa.sendText("919848012345", "Hello");
        assertThat(path.get()).isEqualTo("/messages");
        assertThat(auth.get()).isEqualTo("key-1");
        // Media is fetched through the BSP's own address, whatever host Meta's URL names
        assertThat(wa.allowed("https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=1").toString())
                .startsWith("http://127.0.0.1:").endsWith("/whatsapp_business/attachments/?mid=1");
    }

    @Test
    void refusalsSayWhetherToTryAgainAndWhenTheWindowClosed() throws Exception {
        CloudApiWhatsApp wa = client("Authorization", "PNID", false);
        status = 429;
        answer = "{\"error\":{\"code\":130429}}";
        assertThatThrownBy(() -> wa.sendText("919848012345", "x")).isInstanceOfSatisfying(
                WhatsAppProvider.ProviderException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.reason()).isEqualTo("META_130429");
                });
        status = 400;
        answer = "{\"error\":{\"code\":131047}}";
        assertThatThrownBy(() -> wa.sendText("919848012345", "x")).isInstanceOfSatisfying(
                WhatsAppProvider.ProviderException.class, e -> {
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.windowClosed()).isTrue();
                });
        status = 503;
        answer = "<html>down</html>";
        assertThatThrownBy(() -> wa.sendText("919848012345", "x")).isInstanceOfSatisfying(
                WhatsAppProvider.ProviderException.class, e -> assertThat(e.reason()).isEqualTo("HTTP_503"));
        assertThatThrownBy(() -> wa.sendText("not-a-number", "x"))
                .isInstanceOf(WhatsAppProvider.ProviderException.class);
    }

    @Test
    void mediaIsDownloadedOnlyFromAllowedHostsOverHttps() throws Exception {
        CloudApiWhatsApp wa = client("Authorization", "PNID", false);
        assertThat(wa.allowed("https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=1")).isNotNull();
        int port = server.getAddress().getPort();
        assertThat(wa.allowed("http://127.0.0.1:" + port + "/bytes/1")).isNotNull();   // the provider's own host
        for (String bad : new String[] {"http://lookaside.fbsbx.com/x", "https://evil.example/x",
                "https://lookaside.fbsbx.com.evil.example/x", "https://user@lookaside.fbsbx.com/x",
                "https://lookaside.fbsbx.com:8443/x", "http://169.254.169.254/latest", "file:///etc/passwd",
                "http://127.0.0.1:1/x"}) {
            assertThatThrownBy(() -> wa.allowed(bad)).as(bad).isInstanceOf(WhatsAppProvider.ProviderException.class);
        }
    }

    @Test
    void aDownloadOverTheLimitIsRefusedWhileItIsRead() throws Exception {
        CloudApiWhatsApp wa = client("Authorization", "PNID", false);
        answer = "x".repeat(2000);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/bytes/1";
        assertThat(wa.download(url, 5000)).hasSize(2000);
        assertThatThrownBy(() -> wa.download(url, 1000)).isInstanceOfSatisfying(
                WhatsAppProvider.ProviderException.class, e -> assertThat(e.status()).isEqualTo(413));
    }
}
