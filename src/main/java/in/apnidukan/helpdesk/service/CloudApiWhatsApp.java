package in.apnidukan.helpdesk.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Meta's WhatsApp Cloud API message format, at a configurable address with a configurable auth header: Meta itself
 * (https://graph.facebook.com/v23.0, "Authorization: Bearer ...", the phone-number id in the path) or a BSP that
 * takes the same format (360dialog: https://waba-v2.360dialog.io, "D360-API-KEY: ...", no phone-number id). Sends to
 * {@code base/<phone-number id>/messages} (or {@code base/messages}), reads media at {@code base/<media id>}.
 *
 * <p>Media are downloaded only from https on the hosts allowed in WHATSAPP_MEDIA_HOSTS or the provider's own host, and
 * only up to the limit asked for, read as they arrive (a URL from a forged answer can't make us fetch anything else).
 * A download answered with a redirect (360dialog answers 308) is followed once, by hand, only to https on the same host
 * and the standard port (see {@link #redirectTarget}); the auth header goes only there, within the same deadline and
 * size limit. Never logs texts, numbers or the auth value. The provider while WHATSAPP_PROVIDER is cloud (the default);
 * {@link Msg91WhatsApp} with msg91.
 */
@Component
@ConditionalOnProperty(name = "app.whatsapp.provider", havingValue = "cloud", matchIfMissing = true)
public class CloudApiWhatsApp implements WhatsAppProvider {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Meta's error codes worth trying again: rate limits and a service hiccup. */
    private static final Set<String> RETRY_CODES = Set.of("4", "80007", "130429", "131016", "131048", "131056",
            "133004", "1", "2");

    /** The redirects a media download follows (once, by hand: the client itself never follows one). */
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 307, 308);

    private final WhatsAppSettings settings;
    private final HttpClient http;
    private final Transport transport;

    @Autowired
    public CloudApiWhatsApp(WhatsAppSettings settings) {
        this(settings, null);
    }

    /** With {@code transport} null, media are fetched with this class's own client (tests pass a fake one). */
    CloudApiWhatsApp(WhatsAppSettings settings, Transport transport) {
        this.settings = settings;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(ProxySelector.getDefault()).followRedirects(HttpClient.Redirect.NEVER).build();
        this.transport = transport != null ? transport
                : request -> http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** How a media download's requests are sent (one request, its answer with the body still to read). */
    @FunctionalInterface
    interface Transport {
        HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException;
    }

    @Override
    public String sendText(String to, String body) {
        ObjectNode m = message(to, "text");
        m.putObject("text").put("preview_url", false).put("body", body);
        return send(m);
    }

    @Override
    public String sendTemplate(String to, String name, String languageCode, List<String> bodyParams,
                               String quickReply) {
        ObjectNode m = message(to, "template");
        ObjectNode template = m.putObject("template").put("name", name);
        template.putObject("language").put("code", languageCode);
        ArrayNode components = template.putArray("components");
        if (!bodyParams.isEmpty()) {
            ArrayNode params = components.addObject().put("type", "body").putArray("parameters");
            bodyParams.forEach(p -> params.addObject().put("type", "text").put("text", p));
        }
        if (quickReply != null) {
            // The "Show reply" button: its payload comes back on the tap, so the tap is told from a message
            components.addObject().put("type", "button").put("sub_type", "quick_reply").put("index", "0")
                    .putArray("parameters").addObject().put("type", "payload").put("payload", quickReply);
        }
        return send(m);
    }

    @Override
    public String sendMedia(String to, String type, String link, String caption, String filename) {
        if (!Set.of("image", "video", "document").contains(type)) {
            throw new IllegalArgumentException("type must be image, video or document");
        }
        ObjectNode m = message(to, type);
        ObjectNode media = m.putObject(type).put("link", link);
        if (caption != null && !caption.isBlank()) {
            media.put("caption", caption);
        }
        if (filename != null && "document".equals(type)) {
            media.put("filename", filename);
        }
        return send(m);
    }

    @Override
    public Media media(String mediaId) {
        if (!mediaId.matches("[A-Za-z0-9_.-]{1,128}")) {
            throw new ProviderException(400, null, false);
        }
        String query = settings.phoneNumberId().isEmpty() ? "" : "?phone_number_id=" + settings.phoneNumberId();
        HttpRequest request = authorised(URI.create(settings.baseUrl() + "/" + mediaId + query))
                .timeout(Duration.ofSeconds(15)).GET().build();
        JsonNode answer = answer(request);
        String url = answer.path("url").asString("");
        if (url.isEmpty()) {
            throw new ProviderException(200, null, true);
        }
        return new Media(url, answer.path("mime_type").asString(""), answer.path("file_size").asLong(0));
    }

    @Override
    public byte[] download(String url, long maxBytes, Duration deadline) {
        URI uri = allowed(url);
        long until = System.nanoTime() + deadline.toNanos();
        HttpResponse<InputStream> res = fetch(uri, deadline);
        if (REDIRECTS.contains(res.statusCode())) {
            // 360dialog answers a media download with a 308 to the file: followed once, by hand, only to https on the
            // same host (the only place the auth header may go), within what is left of the same deadline
            int status = res.statusCode();
            URI next = redirectTarget(uri, res.headers().firstValue("Location").orElse(null));
            closeQuietly(res.body());
            if (next == null) {
                throw new ProviderException(status, null, false);
            }
            long left = until - System.nanoTime();
            if (left <= 0) {
                throw new ProviderException(0, null, true);
            }
            res = fetch(next, Duration.ofNanos(left));
            if (REDIRECTS.contains(res.statusCode())) {
                closeQuietly(res.body());
                throw new ProviderException(res.statusCode(), null, false);   // never a second hop
            }
        }
        try (InputStream in = res.body()) {
            if (res.statusCode() != 200) {
                throw new ProviderException(res.statusCode(), null, retryable(res.statusCode(), null));
            }
            long declared = res.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (declared > maxBytes) {
                throw new ProviderException(413, null, false);
            }
            // The whole body within the deadline: a watchdog closes the stream when it passes, so a trickle that
            // keeps the read alive can't hold a worker past its claim
            long left = until - System.nanoTime();
            if (left <= 0) {
                throw new ProviderException(0, null, true);
            }
            java.util.concurrent.CompletableFuture<Void> watchdog = java.util.concurrent.CompletableFuture.runAsync(
                    () -> closeQuietly(in), java.util.concurrent.CompletableFuture.delayedExecutor(left,
                            java.util.concurrent.TimeUnit.NANOSECONDS));
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[64 * 1024];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    out.write(chunk, 0, n);
                    if (out.size() > maxBytes) {
                        throw new ProviderException(413, null, false);
                    }
                    if (System.nanoTime() > until) {
                        throw new ProviderException(0, null, true);
                    }
                }
                if (System.nanoTime() > until) {
                    throw new ProviderException(0, null, true);   // closed by the watchdog: cut short, not the end
                }
                return out.toByteArray();
            } finally {
                watchdog.cancel(false);
            }
        } catch (IOException e) {
            throw new ProviderException(0, null, true);
        }
    }

    /**
     * The media URL, if it may be fetched: https (or the provider's own scheme and host, for a BSP that serves media
     * itself or a test server), on an allowed host. With WHATSAPP_MEDIA_VIA_BASE the host is swapped for the
     * provider's (360dialog serves Meta's media URLs through its own address).
     */
    URI allowed(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new ProviderException(400, null, false);
        }
        URI base = URI.create(settings.baseUrl());
        if (uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw new ProviderException(400, null, false);
        }
        if (settings.mediaViaBase()) {
            String rest = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            return URI.create(base.getScheme() + "://" + base.getRawAuthority() + rest);
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        boolean providers = host.equals(base.getHost().toLowerCase(Locale.ROOT))
                && uri.getScheme().equalsIgnoreCase(base.getScheme()) && uri.getPort() == base.getPort();
        if (providers || ("https".equalsIgnoreCase(uri.getScheme()) && settings.mediaHostAllowed(host)
                && uri.getPort() == -1)) {
            return uri;
        }
        throw new ProviderException(400, null, false);
    }

    /**
     * Where a media download's redirect may go, or null: {@code location} resolved against the URL that answered it,
     * only when it is https, has no user info, is on that same host (the provider's own or an allowed media host, as
     * {@link #allowed} checked) and on the standard port (none, or 443). Anything else is refused, so the auth header
     * is never sent to another host, over plain http or to another port.
     */
    static URI redirectTarget(URI from, String location) {
        if (location == null || location.isBlank() || from.getHost() == null) {
            return null;
        }
        URI to;
        try {
            to = from.resolve(location.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
        boolean ok = "https".equalsIgnoreCase(to.getScheme()) && to.getRawUserInfo() == null && to.getHost() != null
                && to.getHost().equalsIgnoreCase(from.getHost()) && (to.getPort() == -1 || to.getPort() == 443);
        return ok ? to : null;
    }

    /** Sends one GET with the auth header (the caller checked the host), its body still to read. */
    private HttpResponse<InputStream> fetch(URI uri, Duration timeout) {
        try {
            return transport.send(authorised(uri).timeout(timeout).GET().build());
        } catch (IOException e) {
            throw new ProviderException(0, null, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(0, null, true);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // the read fails and is tried again later
        }
    }

    private ObjectNode message(String to, String type) {
        if (!to.matches("[1-9][0-9]{6,18}")) {
            throw new ProviderException(400, null, false);
        }
        ObjectNode m = JSON.createObjectNode();
        m.put("messaging_product", "whatsapp").put("recipient_type", "individual").put("to", to).put("type", type);
        return m;
    }

    private String send(ObjectNode message) {
        String path = settings.phoneNumberId().isEmpty() ? "/messages" : "/" + settings.phoneNumberId() + "/messages";
        HttpRequest request = authorised(URI.create(settings.baseUrl() + path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(message), StandardCharsets.UTF_8))
                .build();
        String id = answer(request).path("messages").path(0).path("id").asString("");
        if (id.isEmpty()) {
            throw new ProviderException(200, null, true);   // taken but no id: unclear, so tried again
        }
        return id;
    }

    private HttpRequest.Builder authorised(URI uri) {
        return HttpRequest.newBuilder(uri).header(settings.authHeader(), settings.authValue());
    }

    /** The JSON answer of a 2xx; ProviderException (with Meta's error code when it gave one) otherwise. */
    private JsonNode answer(HttpRequest request) {
        HttpResponse<byte[]> res;
        try {
            res = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new ProviderException(0, null, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(0, null, true);
        }
        JsonNode body;
        try {
            body = res.body().length == 0 ? JSON.createObjectNode() : JSON.readTree(res.body());
        } catch (JacksonException e) {
            body = JSON.createObjectNode();
        }
        if (res.statusCode() / 100 != 2) {
            JsonNode code = body.path("error").path("code");
            String c = code.isMissingNode() || code.isNull() ? null : code.asString();
            throw new ProviderException(res.statusCode(), c, retryable(res.statusCode(), c));
        }
        return body;
    }

    private static boolean retryable(int status, String code) {
        return status == 429 || status >= 500 || status == 0 || (code != null && RETRY_CODES.contains(code));
    }
}
