package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore.InboxEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Meta's webhook for the support number, in Meta's Cloud API format (which 360dialog and most BSPs relay unchanged).
 * <ul>
 *   <li>Subscribing: Meta's GET with hub.verify_token is answered with hub.challenge only for our verify token.</li>
 *   <li>Each POST is checked first, by the one way configured: Meta's X-Hub-Signature-256 ("sha256=" and the hex
 *       HMAC-SHA256 of the raw body under the app secret), 360dialog's x-360dialog-signature (the hex HMAC-SHA256 of
 *       the body under its webhook secret, no prefix), or, for a provider that doesn't sign, the shared secret in its
 *       own header. Compared in constant time. Not valid: 403 BAD_SIGNATURE, nothing read.</li>
 *   <li>Then every message, echo (a message the owner typed in the WhatsApp Business app on the phone, under
 *       coexistence), status (sent, delivered, read, failed) and account update (the number disconnected) is saved in
 *       the inbox, once each by its id, in one short transaction, and the webhook answers 200 at once;
 *       {@link WhatsAppInbox} handles them afterwards. Changes for another number of the same account, and every
 *       other kind of update, are ignored.</li>
 * </ul>
 * Never logs a message, a number or a secret.
 */
@Service
public class WhatsAppWebhook {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppWebhook.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** The longest text kept from one message (WhatsApp allows 4,096 characters). */
    static final int TEXT_MAX = 4096;

    private final WhatsAppSettings settings;
    private final WhatsAppStore store;
    private final Clock clock;

    public WhatsAppWebhook(WhatsAppSettings settings, WhatsAppStore store, Clock clock) {
        this.settings = settings;
        this.store = store;
        this.clock = clock;
    }

    /** Meta's subscription check: the challenge back for our token; 403 otherwise; 404 while switched off. */
    public String verify(String mode, String token, String challenge) {
        requireOn();
        if (!"subscribe".equals(mode) || token == null || challenge == null || challenge.length() > 200
                || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                settings.verifyToken().getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "BAD_VERIFY_TOKEN", "Not our verify token.");
        }
        return challenge;
    }

    /**
     * 403 BAD_SIGNATURE unless the body is proved the one way configured (only one may be: WhatsAppSettings):
     * @param metaSignature   X-Hub-Signature-256, checked when WHATSAPP_APP_SECRET is set
     * @param dialogSignature x-360dialog-signature, checked when WHATSAPP_DIALOG_SECRET is set
     * @param sharedSecret    the shared secret's header, checked when WHATSAPP_WEBHOOK_SECRET is set
     */
    public void checkSignature(String metaSignature, String dialogSignature, String sharedSecret, byte[] body) {
        requireOn();
        boolean ok;
        if (!settings.appSecret().isEmpty()) {
            String s = metaSignature == null ? "" : metaSignature.strip();
            ok = s.toLowerCase(Locale.ROOT).startsWith("sha256=") && sameHmac(settings.appSecret(), body,
                    s.substring(7));
        } else if (!settings.dialogSecret().isEmpty()) {
            ok = dialogSignature != null && sameHmac(settings.dialogSecret(), body, dialogSignature.strip());
        } else {
            ok = !settings.sharedSecret().isEmpty() && sharedSecret != null
                    && MessageDigest.isEqual(sharedSecret.strip().getBytes(StandardCharsets.UTF_8),
                    settings.sharedSecret().getBytes(StandardCharsets.UTF_8));
        }
        if (!ok) {
            throw new ApiException(HttpStatus.FORBIDDEN, "BAD_SIGNATURE", "Not signed by WhatsApp.");
        }
    }

    /** Whether {@code hex} is the HMAC-SHA256 of the body under the secret (any case; constant time). */
    private static boolean sameHmac(String secret, byte[] body, String hex) {
        return validHex(hex) && MessageDigest.isEqual(hmac(secret, body),
                HexFormat.of().parseHex(hex.toLowerCase(Locale.ROOT)));
    }

    /**
     * Saves what the (already checked) webhook carries; returns how many new events. 400 NOT_JSON for a body that
     * isn't Meta's JSON.
     */
    @Transactional
    public int receive(byte[] body) {
        requireOn();
        List<InboxEvent> events;
        try {
            events = parse(JSON.readTree(body), settings.phoneNumberId(), settings::senderKey);
        } catch (JacksonException e) {
            throw ApiException.badRequest("NOT_JSON", "That isn't WhatsApp's webhook format.");
        }
        int added = store.receive(events, clock.instant());
        if (added < events.size()) {
            log.info("WhatsApp webhook: {} of {} events seen before (Meta retried)", events.size() - added,
                    events.size());
        }
        return added;
    }

    private void requireOn() {
        if (!settings.enabled()) {
            throw ApiException.notFound("Page");
        }
    }

    /**
     * Every message, echo and status in a webhook body, as the inbox keeps them: our own small JSON per event, with
     * only what is used later.
     * @param phoneNumberId only changes for this number (empty: any)
     * @param keyOf         the inbox's key for a number (WhatsAppSettings.senderKey)
     */
    static List<InboxEvent> parse(JsonNode root, String phoneNumberId,
                                  java.util.function.Function<String, String> keyOf) {
        List<InboxEvent> out = new ArrayList<>();
        if (!"whatsapp_business_account".equals(root.path("object").asString(""))) {
            return out;
        }
        for (JsonNode entry : root.path("entry")) {
            for (JsonNode change : entry.path("changes")) {
                JsonNode value = change.path("value");
                String number = value.path("metadata").path("phone_number_id").asString("");
                if (!phoneNumberId.isEmpty() && !number.isEmpty() && !phoneNumberId.equals(number)) {
                    continue;   // another number of the same WhatsApp account
                }
                String field = change.path("field").asString("");
                if ("messages".equals(field)) {
                    for (JsonNode m : value.path("messages")) {
                        String from = digits(m.path("from").asString(""));
                        String name = profileName(value, from);
                        message(m, from, name, "MESSAGE", keyOf).ifPresentAdd(out);
                    }
                    for (JsonNode s : value.path("statuses")) {
                        status(s, keyOf).ifPresentAdd(out);
                    }
                } else if ("smb_message_echoes".equals(field)) {
                    for (JsonNode m : value.path("message_echoes")) {
                        message(m, digits(m.path("to").asString("")), null, "ECHO", keyOf).ifPresentAdd(out);
                    }
                } else if ("account_update".equals(field)) {
                    account(entry, value, keyOf).ifPresentAdd(out);
                }
            }
        }
        return out;
    }

    /** One incoming message (or echo), as {from|to, name, id, ts, type, text, mediaId, mime, filename, button}. */
    private static Maybe message(JsonNode m, String party, String name, String kind,
                                 java.util.function.Function<String, String> keyOf) {
        String id = m.path("id").asString("");
        if (id.isEmpty() || id.length() > 128 || party.length() < 7 || party.length() > 19) {
            return Maybe.NONE;
        }
        String type = m.path("type").asString("unknown");
        ObjectNode p = JSON.createObjectNode();
        p.put("phone", party).put("id", id).put("type", type);
        if (name != null && !name.isBlank()) {
            p.put("name", cut(name.strip(), 100));
        }
        JsonNode media = m.path(type);
        switch (type) {
            case "text" -> p.put("text", cut(m.path("text").path("body").asString(""), TEXT_MAX));
            case "image", "video", "document", "audio", "sticker" -> {
                p.put("mediaId", media.path("id").asString(""));
                p.put("mime", cut(media.path("mime_type").asString(""), 100));
                p.put("text", cut(media.path("caption").asString(""), TEXT_MAX));
                if (media.hasNonNull("filename")) {
                    p.put("filename", cut(media.path("filename").asString(""), 200));
                }
            }
            case "button" -> {
                p.put("button", cut(m.path("button").path("payload").asString(""), 200));
                p.put("text", cut(m.path("button").path("text").asString(""), 200));
            }
            case "interactive" -> {
                JsonNode reply = m.path("interactive").path("button_reply");
                if (reply.isMissingNode()) {
                    reply = m.path("interactive").path("list_reply");
                }
                p.put("button", cut(reply.path("id").asString(""), 200));
                p.put("text", cut(reply.path("title").asString(""), 200));
            }
            case "location" -> p.put("text", "[A location: " + m.path("location").path("latitude").asString("")
                    + ", " + m.path("location").path("longitude").asString("") + "]");
            default -> p.put("text", "");
        }
        JsonNode error = m.path("errors").path(0).path("code");
        if (!error.isMissingNode() && !error.isNull()) {
            p.put("error", cut(error.asString(), 20));   // unsupported (131051), or 131060 and the like
        }
        Instant at = timestamp(m);
        return new Maybe(new InboxEvent(id, kind, keyOf.apply(party), at, p.toString()));
    }

    /**
     * Meta's account_update: only what disconnects the number (PARTNER_REMOVED, ACCOUNT_OFFBOARDED, and the
     * reconnection PARTNER_ADDED) is kept; other account news isn't ours to act on.
     */
    private static Maybe account(JsonNode entry, JsonNode value, java.util.function.Function<String, String> keyOf) {
        String event = value.path("event").asString("");
        if (!List.of("PARTNER_REMOVED", "ACCOUNT_OFFBOARDED", "PARTNER_ADDED").contains(event)) {
            return Maybe.NONE;
        }
        long time = entry.path("time").asLong(0);
        ObjectNode p = JSON.createObjectNode();
        p.put("event", event);
        Instant at = time > 1_000_000_000L && time < 10_000_000_000L ? Instant.ofEpochSecond(time) : Instant.now();
        return new Maybe(new InboxEvent("account:" + event + ":" + at.getEpochSecond(), "ACCOUNT",
                keyOf.apply("account"), at, p.toString()));
    }

    /** A status of a message we sent: sent, delivered, read or failed (with Meta's error code). */
    private static Maybe status(JsonNode s, java.util.function.Function<String, String> keyOf) {
        String id = s.path("id").asString("");
        String state = s.path("status").asString("").toUpperCase(Locale.ROOT);
        if (id.isEmpty() || id.length() > 128 || !List.of("SENT", "DELIVERED", "READ", "FAILED").contains(state)) {
            return Maybe.NONE;
        }
        ObjectNode p = JSON.createObjectNode();
        p.put("id", id).put("status", state);
        JsonNode code = s.path("errors").path(0).path("code");
        if (!code.isMissingNode() && !code.isNull()) {
            p.put("code", cut(code.asString(), 20));
        }
        String recipient = digits(s.path("recipient_id").asString(""));
        return new Maybe(new InboxEvent("status:" + id + ":" + state, "STATUS",
                keyOf.apply(recipient.isEmpty() ? id : recipient), timestamp(s), p.toString()));
    }

    private static String profileName(JsonNode value, String from) {
        for (JsonNode c : value.path("contacts")) {
            if (from.equals(digits(c.path("wa_id").asString("")))) {
                return c.path("profile").path("name").asString(null);
            }
        }
        return null;
    }

    /** Meta's timestamp (seconds); now when it is missing or nonsense. */
    private static Instant timestamp(JsonNode n) {
        long seconds = n.path("timestamp").asLong(0);
        return seconds > 1_000_000_000L && seconds < 10_000_000_000L ? Instant.ofEpochSecond(seconds) : Instant.now();
    }

    /** A wa_id or number as digits only. */
    static String digits(String s) {
        return s == null ? "" : s.replaceAll("\\D", "");
    }

    static byte[] hmac(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean validHex(String s) {
        return s.length() == 64 && s.chars().allMatch(c -> Character.digit(c, 16) >= 0);
    }

    private static String cut(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : s.substring(0, max);
    }

    /** An event, or none (something unusable in the webhook). */
    private record Maybe(InboxEvent event) {
        static final Maybe NONE = new Maybe(null);

        void ifPresentAdd(List<InboxEvent> out) {
            if (event != null) {
                out.add(event);
            }
        }
    }
}
