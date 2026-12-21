package in.apnidukan.helpdesk.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * MSG91's WhatsApp API (WHATSAPP_PROVIDER=msg91): templates only, through
 * {@code POST <WHATSAPP_MSG91_URL>} (MSG91's bulk template address; default {@value Msg91Settings#DEFAULT_URL}) with
 * the header {@code authkey}. One number per call, our own message id as MSG91's CRQID (it comes back in the delivery
 * reports), the template's values named body_1, body_2, ... in its components (as MSG91's send dialog shows them for
 * clozest_thank_you on 21 Dec 2026). A JSON body, never a query string: numbers never end up in web addresses or logs.
 *
 * <p>MSG91's answer: a 2xx with a {@code request_id} took the message (whether it went comes later, by webhook); a 2xx
 * with {@code hasError} is a clear refusal; no answer, 502, 504 or a 2xx without a request id may have gone, so it is
 * never sent again (UNKNOWN). 429 and other 5xx are clear and tried again later; other 4xx are refused for good. Free-form
 * texts, media and downloads aren't sent through MSG91 here (only the thank-you goes on WhatsApp): they fail at once,
 * clearly, without a call. Never logs MSG91's answers, numbers or the key.
 */
@Component
@ConditionalOnProperty(name = "app.whatsapp.provider", havingValue = "msg91")
public class Msg91WhatsApp implements WhatsAppProvider {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** MSG91's key for our own id of a message (case-sensitive, as its help writes it). */
    static final String CRQID = "CRQID";
    /** The longest request id kept (MSG91's are far shorter). */
    static final int ID_MAX = 100;

    private final Msg91Settings settings;
    private final HttpClient http;

    @Autowired
    public Msg91WhatsApp(Msg91Settings settings) {
        this.settings = settings;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(ProxySelector.getDefault()).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public String sendTemplate(String to, String name, String languageCode, List<String> bodyParams,
                               String quickReply) {
        return sendTemplate(to, name, languageCode, bodyParams, quickReply, UUID.randomUUID());
    }

    @Override
    public String sendTemplate(String to, String name, String languageCode, List<String> bodyParams, String quickReply,
                               UUID requestId) {
        String body = JSON.writeValueAsString(body(settings.integratedNumber(), to, name, languageCode, bodyParams,
                requestId));
        HttpRequest request = HttpRequest.newBuilder(settings.url()).timeout(Duration.ofSeconds(20))
                .header("authkey", settings.authValue())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<byte[]> res;
        try {
            res = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new ProviderException(0, null, false);   // no answer: it may have gone
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(0, null, false);
        }
        return requestId(res.statusCode(), res.body());
    }

    /**
     * MSG91's template request for one number. Package-private for the tests.
     * @param to the number with its country code (digits)
     */
    static ObjectNode body(String integratedNumber, String to, String name, String languageCode, List<String> values,
                           UUID requestId) {
        if (to == null || !to.matches("[1-9][0-9]{6,18}") || requestId == null) {
            throw new ProviderException(400, null, false, "BAD_NUMBER", Clarity.DID_NOT_GO);
        }
        ObjectNode root = JSON.createObjectNode();
        root.put("integrated_number", integratedNumber).put("content_type", "template").put(CRQID, requestId.toString());
        ObjectNode template = root.putObject("payload").put("messaging_product", "whatsapp").put("type", "template")
                .putObject("template").put("name", name);
        template.putObject("language").put("code", languageCode).put("policy", "deterministic");
        ObjectNode one = template.putArray("to_and_components").addObject();
        one.putArray("to").add(to);
        ObjectNode components = one.putObject("components");
        for (int i = 0; i < values.size(); i++) {
            components.putObject("body_" + (i + 1)).put("type", "text").put("value", values.get(i));
        }
        one.put(CRQID, requestId.toString());
        return root;
    }

    /** MSG91's request id from its answer, or the refusal (see the class comment). Package-private for the tests. */
    static String requestId(int status, byte[] answer) {
        if (status / 100 != 2) {
            boolean gateway = status == 502 || status == 504;
            boolean again = status == 429 || (status >= 500 && !gateway);
            throw new ProviderException(status, null, again, null,
                    gateway ? Clarity.MAY_HAVE_GONE : Clarity.DID_NOT_GO);
        }
        JsonNode body;
        try {
            body = answer == null || answer.length == 0 ? JSON.createObjectNode() : JSON.readTree(answer);
        } catch (JacksonException e) {
            body = JSON.createObjectNode();
        }
        JsonNode hasError = body.path("hasError");
        if (hasError.asBoolean(false) || "true".equalsIgnoreCase(hasError.asString(""))) {
            throw new ProviderException(status, null, false, "MSG91_REFUSED", Clarity.DID_NOT_GO);
        }
        String id = text(body.path("request_id"));
        if (id.isEmpty()) {
            id = text(body.path("data").path("request_id"));
        }
        if (id.isEmpty() || id.length() > ID_MAX) {
            throw new ProviderException(status, null, false, "MSG91_NO_REQUEST_ID", Clarity.MAY_HAVE_GONE);
        }
        return id;
    }

    private static String text(JsonNode n) {
        return n.isString() || n.isNumber() ? n.asString("").strip() : "";
    }

    @Override
    public String sendText(String to, String body) {
        throw notHere();
    }

    @Override
    public String sendMedia(String to, String type, String link, String caption, String filename) {
        throw notHere();
    }

    @Override
    public Media media(String mediaId) {
        throw notHere();
    }

    @Override
    public byte[] download(String url, long maxBytes, Duration deadline) {
        throw notHere();
    }

    /** Only templates go through MSG91 here: anything else fails clearly, without a call. */
    private static ProviderException notHere() {
        return new ProviderException(400, null, false, "NOT_WITH_MSG91", Clarity.DID_NOT_GO);
    }
}
