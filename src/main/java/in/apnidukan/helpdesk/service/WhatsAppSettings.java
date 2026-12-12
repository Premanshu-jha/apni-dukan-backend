package in.apnidukan.helpdesk.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * WhatsApp tickets' settings, all from environment variables (see "Support tickets on WhatsApp" in the README). Off
 * (WHATSAPP_ENABLED=false, the default) until the owner has set the number up: then the webhook answers 404 and
 * nothing is sent. Provider-neutral: Meta's Cloud API directly, or a BSP that relays Meta's webhook format unchanged
 * and takes Meta's message format (360dialog), by its base URL and its own auth header.
 *
 * <p>How the webhook proves it comes from the provider: exactly one of Meta's app secret (X-Hub-Signature-256),
 * 360dialog's webhook secret (x-360dialog-signature: hex HMAC-SHA256 of the body), or a shared secret in a header of
 * the BSP's choice (for one that doesn't sign). Switched on without what it needs (a provider address over https, an
 * auth value, a verify token, exactly one webhook secret, the inbox's sender-key secret; Meta's phone-number id when it
 * is Meta directly), the server refuses to start, rather than taking messages it can't answer or accepting unsigned
 * ones.
 */
@Component
public final class WhatsAppSettings {

    /** Meta's own API host: then the phone-number id is required (its messages go to /{id}/messages). */
    static final String META_HOST = "graph.facebook.com";
    /** The header 360dialog signs its webhooks in. */
    public static final String DIALOG_SIGNATURE_HEADER = "x-360dialog-signature";

    private final boolean enabled;
    private final String baseUrl;
    private final String authHeader;
    private final String authValue;
    private final String phoneNumberId;
    private final String verifyToken;
    private final String appSecret;
    private final String dialogSecret;
    private final String secretHeader;
    private final String sharedSecret;
    private final byte[] senderKeySecret;
    private final Set<String> mediaHosts;
    private final boolean mediaViaBase;
    private final String replyTemplate;
    private final Map<String, String> templateLanguages;
    private final String showReplyPayload;
    private final int acksPerHour;
    private final int perSecond;

    public WhatsAppSettings(@Value("${app.whatsapp.enabled:false}") boolean enabled,
                            @Value("${app.whatsapp.base-url:https://graph.facebook.com/v23.0}") String baseUrl,
                            @Value("${app.whatsapp.auth-header:Authorization}") String authHeader,
                            @Value("${app.whatsapp.auth-value:}") String authValue,
                            @Value("${app.whatsapp.phone-number-id:}") String phoneNumberId,
                            @Value("${app.whatsapp.verify-token:}") String verifyToken,
                            @Value("${app.whatsapp.app-secret:}") String appSecret,
                            @Value("${app.whatsapp.dialog-secret:}") String dialogSecret,
                            @Value("${app.whatsapp.webhook-secret-header:X-Clozest-Webhook-Secret}") String secretHeader,
                            @Value("${app.whatsapp.webhook-secret:}") String sharedSecret,
                            @Value("${app.whatsapp.sender-key-secret:}") String senderKeySecret,
                            @Value("${app.whatsapp.media-hosts:lookaside.fbsbx.com}") String mediaHosts,
                            @Value("${app.whatsapp.media-via-base:false}") boolean mediaViaBase,
                            @Value("${app.whatsapp.template.reply:}") String replyTemplate,
                            @Value("${app.whatsapp.template.languages:en=en}") String templateLanguages,
                            @Value("${app.whatsapp.template.show-reply-payload:SHOW_REPLY}") String showReplyPayload,
                            @Value("${app.whatsapp.acks-per-hour:300}") int acksPerHour,
                            @Value("${app.whatsapp.messages-per-second:20}") int perSecond) {
        this.enabled = enabled;
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "");
        this.authHeader = authHeader.strip();
        this.authValue = authValue.strip();
        this.phoneNumberId = phoneNumberId.strip();
        this.verifyToken = verifyToken.strip();
        this.appSecret = appSecret.strip();
        this.dialogSecret = dialogSecret.strip();
        this.secretHeader = secretHeader.strip();
        this.sharedSecret = sharedSecret.strip();
        this.senderKeySecret = senderKeySecret.strip().getBytes(StandardCharsets.UTF_8);
        this.mediaHosts = Arrays.stream(mediaHosts.split(",", -1)).map(String::strip).filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        this.mediaViaBase = mediaViaBase;
        this.replyTemplate = replyTemplate.strip();
        this.templateLanguages = parseLanguages(templateLanguages);
        this.showReplyPayload = showReplyPayload.strip();
        this.acksPerHour = acksPerHour;
        this.perSecond = perSecond;
        if (enabled) {
            check();
        }
    }

    private void check() {
        URI base;
        try {
            base = URI.create(baseUrl);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("WHATSAPP_BASE_URL isn't a valid address");
        }
        if (base.getHost() == null || base.getScheme() == null) {
            throw new IllegalStateException("WHATSAPP_BASE_URL isn't a valid address");
        }
        // Over https only (the auth value goes with every request); plain http only to this machine (tests)
        boolean local = base.getHost().equals("127.0.0.1") || base.getHost().equals("localhost");
        if (!"https".equalsIgnoreCase(base.getScheme()) && !local) {
            throw new IllegalStateException("WHATSAPP_BASE_URL must start with https://");
        }
        if (base.getHost().equalsIgnoreCase(META_HOST) && phoneNumberId.isEmpty()) {
            throw new IllegalStateException("WHATSAPP_PHONE_NUMBER_ID is needed with Meta's own API (WhatsApp Manager)");
        }
        if (authValue.isEmpty() || authHeader.isEmpty()) {
            throw new IllegalStateException("WHATSAPP_ENABLED needs WHATSAPP_AUTH_HEADER and WHATSAPP_AUTH_VALUE");
        }
        if (verifyToken.length() < 16) {
            throw new IllegalStateException("WHATSAPP_ENABLED needs WHATSAPP_VERIFY_TOKEN (at least 16 characters)");
        }
        long secrets = Stream.of(appSecret, dialogSecret, sharedSecret).filter(s -> !s.isEmpty()).count();
        if (secrets != 1) {
            throw new IllegalStateException("Set exactly one of WHATSAPP_APP_SECRET (Meta signs the webhook), "
                    + "WHATSAPP_DIALOG_SECRET (360dialog signs it) or WHATSAPP_WEBHOOK_SECRET (a provider that "
                    + "doesn't sign)");
        }
        if (!sharedSecret.isEmpty() && sharedSecret.length() < 32) {
            throw new IllegalStateException("WHATSAPP_WEBHOOK_SECRET must be at least 32 characters");
        }
        if (senderKeySecret.length < 32) {
            throw new IllegalStateException("WHATSAPP_ENABLED needs WHATSAPP_SENDER_KEY_SECRET (at least 32 random "
                    + "characters; Railway's generator)");
        }
        if (acksPerHour < 1 || perSecond < 1 || perSecond > 80) {
            throw new IllegalStateException("app.whatsapp.acks-per-hour must be at least 1, messages-per-second 1 to 80");
        }
    }

    /** "en=en,hi=hi,te=te_IN": our language code to the code of the template approved in it. */
    private static Map<String, String> parseLanguages(String spec) {
        return Arrays.stream(spec.split(",", -1)).map(String::strip).filter(s -> s.contains("="))
                .map(s -> s.split("=", 2)).filter(p -> !p[0].isBlank() && !p[1].isBlank())
                .collect(Collectors.toUnmodifiableMap(p -> p[0].strip(), p -> p[1].strip(), (a, b) -> a));
    }

    public boolean enabled() {
        return enabled;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String authHeader() {
        return authHeader;
    }

    public String authValue() {
        return authValue;
    }

    /** Meta's id of the support number; empty for a BSP whose address is already the number's (360dialog). */
    public String phoneNumberId() {
        return phoneNumberId;
    }

    public String verifyToken() {
        return verifyToken;
    }

    /** Meta's app secret (X-Hub-Signature-256); empty when the webhook is proved another way. */
    public String appSecret() {
        return appSecret;
    }

    /** 360dialog's webhook secret (x-360dialog-signature); empty when the webhook is proved another way. */
    public String dialogSecret() {
        return dialogSecret;
    }

    public String secretHeader() {
        return secretHeader;
    }

    /** A shared secret for a provider that doesn't sign; empty when the webhook is signed. */
    public String sharedSecret() {
        return sharedSecret;
    }

    /**
     * The inbox's key for one number: HMAC-SHA256 of it under WHATSAPP_SENDER_KEY_SECRET (hex), not reversible by
     * trying every Indian mobile number as a plain hash would be. With no secret (switched off, when nothing reaches
     * the inbox) a fixed key of the same shape.
     */
    public String senderKey(String phone) {
        byte[] key = senderKeySecret.length == 0 ? "off".getBytes(StandardCharsets.UTF_8) : senderKeySecret;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("whatsapp:" + phone).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Whether media may be downloaded from this host (lower case; besides the provider's own), so a forged URL can't
     * make us fetch anything else.
     */
    public boolean mediaHostAllowed(String host) {
        return mediaHosts.contains(host);
    }

    /** A BSP that serves Meta's media through its own address (360dialog): the media URL's host is swapped for it. */
    public boolean mediaViaBase() {
        return mediaViaBase;
    }

    /** The approved template sent outside the 24-hour window; empty: none set (such a reply waits for them). */
    public String replyTemplate() {
        return replyTemplate;
    }

    /**
     * The code of the template approved in our language; English's when that language has none approved.
     * WHATSAPP_TEMPLATE_LANGUAGES lists only approved ones (the default is English alone), so a language that isn't
     * approved is never sent (Meta would refuse it: 132001).
     */
    public String templateLanguage(String ours) {
        return templateLanguages.getOrDefault(ours, templateLanguages.getOrDefault("en", "en"));
    }

    /** The quick-reply button's payload on the template ("Show reply"): a tap releases what was held, not a message. */
    public String showReplyPayload() {
        return showReplyPayload;
    }

    public int acksPerHour() {
        return acksPerHour;
    }

    /** Meta's limit per number is about 20 a second under coexistence: we stay at or below it. */
    public int perSecond() {
        return perSecond;
    }
}
