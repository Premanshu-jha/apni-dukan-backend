package in.apnidukan.helpdesk.service;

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
 * Never logs texts, numbers or the auth value.
 */
@Component
public class CloudApiWhatsApp implements WhatsAppProvider {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Meta's error codes worth trying again: rate limits and a service hiccup. */
    private static final Set<String> RETRY_CODES = Set.of("4", "80007", "130429", "131016", "131048", "131056",
            "133004", "1", "2");

    private final WhatsAppSettings settings;
    private final HttpClient http;

    public CloudApiWhatsApp(WhatsAppSettings settings) {
        this.settings = settings;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(ProxySelector.getDefault()).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public String sendText(String to, String body) {
        ObjectNode m = message(to, "text");
        m.putObject("text").put("preview_url", false).put("body", body);
        return send(m);
    }

    @Override
    public String sendTemplate(String to, String name, String languageCode, List<String> bodyParams) {
        ObjectNode m = message(to, "template");
        ObjectNode template = m.putObject("template").put("name", name);
        template.putObject("language").put("code", languageCode);
        if (!bodyParams.isEmpty()) {
            ArrayNode params = template.putArray("components").addObject().put("type", "body").putArray("parameters");
            bodyParams.forEach(p -> params.addObject().put("type", "text").put("text", p));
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
    public byte[] download(String url, long maxBytes) {
        URI uri = allowed(url);
        HttpRequest request = authorised(uri).timeout(Duration.ofSeconds(60)).GET().build();
        HttpResponse<InputStream> res;
        try {
            res = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new ProviderException(0, null, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(0, null, true);
        }
        try (InputStream in = res.body()) {
            if (res.statusCode() != 200) {
                throw new ProviderException(res.statusCode(), null, retryable(res.statusCode(), null));
            }
            long declared = res.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (declared > maxBytes) {
                throw new ProviderException(413, null, false);
            }
            byte[] bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBytes + 1));
            if (bytes.length > maxBytes) {
                throw new ProviderException(413, null, false);
            }
            return bytes;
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
        if (providers || ("https".equalsIgnoreCase(uri.getScheme()) && settings.mediaHosts().contains(host)
                && uri.getPort() == -1)) {
            return uri;
        }
        throw new ProviderException(400, null, false);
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
