package in.apnidukan.helpdesk.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSession;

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
                header, "key-1", phoneNumberId, "verify-token-0123456789", "secret", "", "X", "",
                "sender-key-secret-0123456789-abcdefghij", "lookaside.fbsbx.com", viaBase, "ticket_reply", "en=en_US",
                "SHOW_REPLY", 300, 20);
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
        wa.sendTemplate("919848012345", "ticket_reply", "en_US", List.of("CLZ-1043"), "SHOW_REPLY");
        assertThat(body.get().path("template").toString()).isEqualTo("{\"name\":\"ticket_reply\",\"language\":"
                + "{\"code\":\"en_US\"},\"components\":[{\"type\":\"body\",\"parameters\":[{\"type\":\"text\","
                + "\"text\":\"CLZ-1043\"}]},{\"type\":\"button\",\"sub_type\":\"quick_reply\",\"index\":\"0\","
                + "\"parameters\":[{\"type\":\"payload\",\"payload\":\"SHOW_REPLY\"}]}]}");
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
        assertThat(wa.download(url, 5000, Duration.ofSeconds(10))).hasSize(2000);
        assertThatThrownBy(() -> wa.download(url, 1000, Duration.ofSeconds(10))).isInstanceOfSatisfying(
                WhatsAppProvider.ProviderException.class, e -> assertThat(e.status()).isEqualTo(413));
    }

    @Test
    void aDownloadThatTricklesPastItsDeadlineIsCutOffToTryAgainLater() throws Exception {
        CloudApiWhatsApp wa = client("Authorization", "PNID", false);
        server.removeContext("/");
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);   // chunked: a byte every 100 ms, for ever
            try {
                for (int i = 0; i < 100; i++) {
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    Thread.sleep(100);
                }
            } catch (InterruptedException | IOException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/bytes/1";
        long started = System.nanoTime();
        assertThatThrownBy(() -> wa.download(url, 5000, Duration.ofMillis(700))).isInstanceOfSatisfying(
                WhatsAppProvider.ProviderException.class, e -> assertThat(e.retryable()).isTrue());
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    }

    // ---------- a media download answered with a redirect (360dialog: 308) ----------

    private static final String DIALOG = "https://waba-v2.360dialog.io";

    /** 360dialog's settings (media through its own address), with a fake transport answering from {@code answers}. */
    private CloudApiWhatsApp dialog(List<HttpRequest> sent, Deque<HttpResponse<InputStream>> answers) {
        WhatsAppSettings s = new WhatsAppSettings(true, DIALOG, "D360-API-KEY", "key-1", "", "verify-token-0123456789",
                "secret", "", "X", "", "sender-key-secret-0123456789-abcdefghij", "lookaside.fbsbx.com", true,
                "ticket_reply", "en=en_US", "SHOW_REPLY", 300, 20);
        return new CloudApiWhatsApp(s, request -> {
            sent.add(request);
            return answers.removeFirst();
        });
    }

    private static HttpResponse<InputStream> answer(int status, String location, String body) {
        Map<String, List<String>> headers = location == null ? Map.of() : Map.of("Location", List.of(location));
        return new Answer(status, HttpHeaders.of(headers, (k, v) -> true), body.getBytes(StandardCharsets.UTF_8));
    }

    private record Answer(int statusCode, HttpHeaders headers, byte[] bytes) implements HttpResponse<InputStream> {
        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public InputStream body() {
            return new ByteArrayInputStream(bytes);
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return URI.create(DIALOG);
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    @Test
    void aSameHost308IsFollowedOnceWithTheKeyWithinTheDeadline() {
        List<HttpRequest> sent = new ArrayList<>();
        Deque<HttpResponse<InputStream>> answers = new ArrayDeque<>(List.of(
                answer(308, "/whatsapp_business/attachments/file?sig=abc", "use --location to follow redirects"),
                answer(200, null, "photo-bytes")));
        CloudApiWhatsApp wa = dialog(sent, answers);
        byte[] got = wa.download("https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=1", 5000,
                Duration.ofSeconds(10));
        assertThat(new String(got, StandardCharsets.UTF_8)).isEqualTo("photo-bytes");
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).uri().toString()).isEqualTo(DIALOG + "/whatsapp_business/attachments/?mid=1");
        assertThat(sent.get(1).uri().toString()).isEqualTo(DIALOG + "/whatsapp_business/attachments/file?sig=abc");
        assertThat(sent.get(1).headers().firstValue("D360-API-KEY")).contains("key-1");
        // What is left of the same deadline, never a fresh one
        assertThat(sent.get(1).timeout()).hasValueSatisfying(t -> assertThat(t).isLessThanOrEqualTo(
                Duration.ofSeconds(10)));
        // The size limit holds after the redirect too
        Deque<HttpResponse<InputStream>> big = new ArrayDeque<>(List.of(answer(308, DIALOG + "/f", ""),
                answer(200, null, "x".repeat(2000))));
        assertThatThrownBy(() -> dialog(new ArrayList<>(), big).download(DIALOG + "/m", 1000, Duration.ofSeconds(10)))
                .isInstanceOfSatisfying(WhatsAppProvider.ProviderException.class,
                        e -> assertThat(e.status()).isEqualTo(413));
    }

    @Test
    void aRedirectToAnotherHostIsRefusedAndTheKeyNeverGoesThere() {
        for (String elsewhere : new String[] {"https://cdn.example.com/f", "https://waba-v2.360dialog.io.evil.example/f",
                "//cdn.example.com/f", "https://user:pw@waba-v2.360dialog.io/f", "https://waba-v2.360dialog.io:8443/f",
                "https://lookaside.fbsbx.com/f"}) {
            List<HttpRequest> sent = new ArrayList<>();
            Deque<HttpResponse<InputStream>> answers = new ArrayDeque<>(List.of(answer(302, elsewhere, ""),
                    answer(200, null, "never read")));
            assertThatThrownBy(() -> dialog(sent, answers).download(DIALOG + "/m", 5000, Duration.ofSeconds(10)))
                    .as(elsewhere).isInstanceOfSatisfying(WhatsAppProvider.ProviderException.class, e -> {
                        assertThat(e.status()).isEqualTo(302);
                        assertThat(e.retryable()).isFalse();
                    });
            assertThat(sent).as(elsewhere).hasSize(1);
        }
    }

    @Test
    void aRedirectToPlainHttpIsRefused() {
        List<HttpRequest> sent = new ArrayList<>();
        Deque<HttpResponse<InputStream>> answers = new ArrayDeque<>(List.of(
                answer(307, "http://waba-v2.360dialog.io/f", ""), answer(200, null, "never read")));
        assertThatThrownBy(() -> dialog(sent, answers).download(DIALOG + "/m", 5000, Duration.ofSeconds(10)))
                .isInstanceOfSatisfying(WhatsAppProvider.ProviderException.class,
                        e -> assertThat(e.retryable()).isFalse());
        assertThat(sent).hasSize(1);
        // A redirect with no Location is refused the same way
        List<HttpRequest> none = new ArrayList<>();
        assertThatThrownBy(() -> dialog(none, new ArrayDeque<>(List.of(answer(301, null, ""))))
                .download(DIALOG + "/m", 5000, Duration.ofSeconds(10)))
                .isInstanceOf(WhatsAppProvider.ProviderException.class);
        assertThat(none).hasSize(1);
    }

    @Test
    void aSecondRedirectIsRefused() {
        List<HttpRequest> sent = new ArrayList<>();
        Deque<HttpResponse<InputStream>> answers = new ArrayDeque<>(List.of(answer(308, DIALOG + "/a", ""),
                answer(308, DIALOG + "/b", ""), answer(200, null, "never read")));
        assertThatThrownBy(() -> dialog(sent, answers).download(DIALOG + "/m", 5000, Duration.ofSeconds(10)))
                .isInstanceOfSatisfying(WhatsAppProvider.ProviderException.class, e -> {
                    assertThat(e.status()).isEqualTo(308);
                    assertThat(e.retryable()).isFalse();
                });
        assertThat(sent).hasSize(2);
    }

    @Test
    void redirectTargetsAreHttpsOnTheSameHostAndStandardPortOnly() {
        URI from = URI.create(DIALOG + "/whatsapp_business/attachments/?mid=1");
        assertThat(CloudApiWhatsApp.redirectTarget(from, "/f?x=1")).hasToString(DIALOG + "/f?x=1");
        assertThat(CloudApiWhatsApp.redirectTarget(from, "https://WABA-v2.360dialog.io:443/f")).isNotNull();
        assertThat(CloudApiWhatsApp.redirectTarget(from, "f")).hasToString(DIALOG + "/whatsapp_business/attachments/f");
        for (String bad : new String[] {"", " ", "http://waba-v2.360dialog.io/f", "https://other.example/f",
                "https://a@waba-v2.360dialog.io/f", "https://waba-v2.360dialog.io:444/f", "ftp://waba-v2.360dialog.io/f",
                "https://waba-v2.360dialog.io/a b"}) {
            assertThat(CloudApiWhatsApp.redirectTarget(from, bad)).as(bad).isNull();
        }
        assertThat(CloudApiWhatsApp.redirectTarget(from, null)).isNull();
    }
}
