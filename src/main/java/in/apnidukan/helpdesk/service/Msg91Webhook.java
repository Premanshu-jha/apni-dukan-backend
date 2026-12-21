package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.helpdesk.repo.Msg91EventStore;
import in.apnidukan.helpdesk.repo.Msg91EventStore.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * MSG91's WhatsApp webhook (POST /api/v1/webhooks/msg91/whatsapp; api.md part 3): delivery reports of our messages and
 * the STOP and START people send. Read and kept here, handled afterwards by {@link Msg91Events}, so MSG91 gets its 200 at
 * once (it pauses a webhook that answers 4xx, and retries 5xx).
 * <ul>
 *   <li>The secret first: the header X-Clozest-Webhook-Secret against WHATSAPP_WEBHOOK_SECRET or, while it is being
 *       changed, WHATSAPP_WEBHOOK_SECRET_PREVIOUS, in constant time; none set: everything refused. Wrong or missing: 403
 *       and nothing read or kept; 10 in an hour alert the super admins.</li>
 *   <li>A body (one event, or a list of at most {@value #MAX_EVENTS}) over 64 KB never gets here
 *       (RequestSizeLimitFilter answers 413 before anything reads it).</li>
 *   <li>A delivery report (sent, delivered, read, failed) is kept only with our own message id (CRQID, a UUID) and a
 *       number or a user id; an incoming message only when its whole text is STOP or START (the support number's word
 *       lists, in six languages). Kept: our id, the phone or Meta's user id, the status or word, a failure's code, the
 *       event's own time. Nothing else of the message, ever.</li>
 *   <li>What is matched on: our id (CRQID) and the 10-digit mobile in customerNumber. Meta's business-scoped user id
 *       (BSUID, under whichever of {@link #USER_ID_FIELDS} MSG91 names it) is kept beside them: a report naming both
 *       teaches which phone the user id is; one naming only the user id is matched by our id alone; a STOP or START naming
 *       only the user id finds its phone from what was learned, or is dropped (logged) when nothing was.</li>
 *   <li>Ignored, with 200: another integrated number, an event older than 7 days, an unknown event, anything else.</li>
 * </ul>
 * The same event delivered twice is kept once: its key is MSG91's message id (uuid, the WAMID; else its request id) + the
 * status or word + the event's type (out or in). Never logs a number, a text or MSG91's payload.
 */
@Service
public class Msg91Webhook {

    private static final Logger log = LoggerFactory.getLogger(Msg91Webhook.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Events read from one body at most (MSG91 sends one, or a few). */
    static final int MAX_EVENTS = 100;
    /** An event older than this is ignored (MSG91 retries within hours; the words table keeps 8 days). */
    static final Duration TOO_OLD = Duration.ofDays(7);
    /** Wrong secrets in an hour that alert the super admins. */
    static final int BAD_SECRETS_ALERT = 10;
    /** Where MSG91 may put Meta's business-scoped user id (its name isn't in MSG91's sample yet). */
    static final List<String> USER_ID_FIELDS = List.of("bsuid", "businessScopedUserId", "business_scoped_user_id",
            "userId", "user_id");
    private static final Map<String, String> STATUSES = Map.of("sent", "SENT", "send", "SENT", "delivered", "DELIVERED",
            "read", "READ", "failed", "FAILED");
    /** MSG91's time without a zone ("2026-12-21 10:15:30"): India time. */
    private static final DateTimeFormatter PLAIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm[:ss]");
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final Msg91Settings settings;
    private final Msg91EventStore store;
    private final RateLimiter limits;
    private final SecurityAlerts alerts;
    private final Clock clock;

    public Msg91Webhook(Msg91Settings settings, Msg91EventStore store, RateLimiter limits, SecurityAlerts alerts,
                        Clock clock) {
        this.settings = settings;
        this.store = store;
        this.limits = limits;
        this.alerts = alerts;
        this.clock = clock;
    }

    /** 404 unless WHATSAPP_PROVIDER=msg91; 403 BAD_SECRET unless the header holds our secret (see the class comment). */
    public void check(String secretHeader) {
        if (!settings.on()) {
            throw ApiException.notFound("Page");
        }
        if (!settings.secretMatches(secretHeader)) {
            badSecret();
            throw new ApiException(HttpStatus.FORBIDDEN, "BAD_SECRET", "Not our webhook's secret.");
        }
    }

    private void badSecret() {
        log.warn("MSG91 WhatsApp webhook: a wrong or missing secret (refused)");
        long n;
        try {
            n = limits.hit("msg91-wa-bad-secret", Duration.ofHours(1));
        } catch (DataAccessException redisDown) {
            return;   // can't be counted: the log line stays
        }
        if (n == BAD_SECRETS_ALERT) {
            alerts.send(SecurityAlerts.Kind.WHATSAPP_WEBHOOK, "MSG91's WhatsApp webhook keeps getting a wrong secret",
                    BAD_SECRETS_ALERT + " calls to the WhatsApp webhook within an hour had a wrong or no "
                            + "X-Clozest-Webhook-Secret, the latest at " + alerts.now() + ". Nothing of them was read or "
                            + "kept.\n\nEither someone is guessing, or the secret was changed in Railway but not in MSG91's "
                            + "webhook (keep the old one as WHATSAPP_WEBHOOK_SECRET_PREVIOUS until both match). MSG91 pauses "
                            + "a webhook that keeps getting 403: switch it on again in MSG91 once the secrets match.");
        }
    }

    /**
     * Keeps what the (checked) body carries; returns how many events are new. A body that isn't JSON is kept as nothing
     * (200: MSG91 would only send it again).
     */
    @Transactional
    public int receive(byte[] body) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JacksonException e) {
            log.info("MSG91 WhatsApp webhook: a body that isn't JSON (ignored)");
            return 0;
        }
        Instant now = clock.instant();
        List<Event> events = parse(root, settings, now);
        return events.isEmpty() ? 0 : store.receive(events, now);
    }

    /** The events worth keeping in one body (see the class comment). Package-private for the tests. */
    static List<Event> parse(JsonNode root, Msg91Settings settings, Instant now) {
        List<JsonNode> items = new ArrayList<>();
        if (root.isArray()) {
            for (JsonNode n : root) {
                if (items.size() < MAX_EVENTS) {
                    items.add(n);
                }
            }
        } else if (root.path("data").isArray()) {
            for (JsonNode n : root.path("data")) {
                if (items.size() < MAX_EVENTS) {
                    items.add(n);
                }
            }
        } else {
            items.add(root);
        }
        List<Event> out = new ArrayList<>();
        for (JsonNode n : items) {
            Event e = event(n, settings, now);
            if (e != null) {
                out.add(e);
            }
        }
        return out;
    }

    private static Event event(JsonNode n, Msg91Settings settings, Instant now) {
        if (!n.isObject()) {
            return null;
        }
        String integrated = text(n, "integratedNumber");
        if (!integrated.isEmpty() && !settings.ours(integrated)) {
            return null;   // another number of the same MSG91 account
        }
        Instant read = readTime(n, now);
        Instant at = read == null ? now : read;
        if (at.isBefore(now.minus(TOO_OLD))) {
            return null;
        }
        String phone = TicketService.tenDigits(text(n, "customerNumber"));
        String bsuid = userId(n);
        if (phone == null && bsuid == null) {
            return null;   // nobody to match it to
        }
        String eventName = text(n, "eventName").toLowerCase(Locale.ROOT);
        String direction = text(n, "direction");
        String crqid = text(n, "crqid").isEmpty() ? text(n, "CRQID") : text(n, "crqid");
        String msgId = cut(text(n, "uuid").isEmpty() ? text(n, "requestId") : text(n, "uuid"), 128);
        boolean inbound = "0".equals(direction) || eventName.contains("inbound")
                || (direction.isEmpty() && crqid.isEmpty() && n.has("text"));
        if (!inbound) {
            String state = STATUSES.get(eventName.isEmpty() ? text(n, "status").toLowerCase(Locale.ROOT) : eventName);
            UUID ours = uuid(crqid);
            if (state == null || ours == null) {
                return null;   // not a report of a message of ours
            }
            String code = "FAILED".equals(state) ? code(text(n, "reason")) : null;
            String key = "out:" + (msgId.isEmpty() ? ours.toString() : msgId) + ":" + state;
            return new Event(key, "STATUS", ours, phone, bsuid, state, code, at);
        }
        String said = text(n, "text");
        String word = TicketService.isStop(said) ? "STOP" : TicketService.isStart(said) ? "START" : null;
        if (word == null) {
            return null;   // anything else they write is not kept
        }
        String id = msgId.isEmpty() ? sha256((phone == null ? "" : phone) + "|" + (bsuid == null ? "" : bsuid) + "|"
                + word + "|" + at.toEpochMilli()) : msgId;
        // A START whose time can't be read counts as the oldest possible, so it never undoes a STOP (Siddharth's L7); a
        // STOP without one takes now, the safe side
        Instant wordAt = read == null && "START".equals(word) ? Instant.EPOCH : at;
        return new Event("in:" + id + ":" + word, "WORD", null, phone, bsuid, word, null, wordAt);
    }

    /** Meta's business-scoped user id, under the first of {@link #USER_ID_FIELDS} that holds one (or in capitals). */
    static String userId(JsonNode n) {
        for (String name : USER_ID_FIELDS) {
            for (String f : List.of(name, name.toUpperCase(Locale.ROOT))) {
                String v = text(n, f);
                if (!v.isEmpty() && v.length() <= 128 && v.matches("[A-Za-z0-9._:-]+")) {
                    return v;
                }
            }
        }
        return null;
    }

    /** The event's own time (ts, else requestedAt): ISO with a zone, India time without one, or epoch seconds or ms. */
    static Instant time(JsonNode n, Instant now) {
        Instant at = readTime(n, now);
        return at == null ? now : at;
    }

    /** The event's own time as {@link #time}, or null when it has none that can be read. */
    static Instant readTime(JsonNode n, Instant now) {
        String t = text(n, "ts").isEmpty() ? text(n, "requestedAt") : text(n, "ts");
        Instant at = null;
        if (t.matches("[0-9]{10,13}")) {
            long v = Long.parseLong(t);
            at = t.length() == 13 ? Instant.ofEpochMilli(v) : Instant.ofEpochSecond(v);
        } else if (!t.isEmpty()) {
            try {
                at = OffsetDateTime.parse(t).toInstant();
            } catch (DateTimeParseException e) {
                try {
                    at = LocalDateTime.parse(t.replace('T', ' ').replaceAll("\\.[0-9]+$", ""), PLAIN).atZone(INDIA)
                            .toInstant();
                } catch (DateTimeParseException e2) {
                    at = null;
                }
            }
        }
        return at == null ? null : at.isAfter(now) ? now : at;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isString() || v.isNumber() ? v.asString("").strip() : "";
    }

    private static UUID uuid(String s) {
        if (!s.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            return null;
        }
        return UUID.fromString(s);
    }

    /** Meta's code in a failure's reason (its first run of digits, 3 to 6 of them), else nothing we keep. */
    private static String code(String reason) {
        // 3 to 6 digits standing alone at the start (Meta's codes): never a longer run, which could be a number
        String d = reason.replaceAll("^\\D*?(\\d{3,6})(?!\\d).*$", "$1");
        return d.matches("\\d{3,6}") ? d : null;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in Java", e);
        }
    }
}
