package in.apnidukan.helpdesk.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * WhatsApp tickets' settings, all from environment variables (see "Support tickets on WhatsApp" in the README). Off
 * (WHATSAPP_ENABLED=false, the default) until the owner has set the number up: then the webhook answers 404 and
 * nothing is sent. Provider-neutral: Meta's Cloud API directly, or a BSP (360dialog, Interakt, AiSensy...) that relays
 * Meta's webhook format unchanged and takes Meta's message format, by its base URL and its own auth header.
 *
 * <p>Switched on without what it needs (a provider address, an auth value, a verify token, and an app secret or a
 * shared secret for the webhook), the server refuses to start, rather than taking messages it can't answer or
 * accepting unsigned ones.
 */
@Component
public final class WhatsAppSettings {

    private final boolean enabled;
    private final String baseUrl;
    private final String authHeader;
    private final String authValue;
    private final String phoneNumberId;
    private final String verifyToken;
    private final String appSecret;
    private final String secretHeader;
    private final String sharedSecret;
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
                            @Value("${app.whatsapp.webhook-secret-header:X-Clozest-Webhook-Secret}") String secretHeader,
                            @Value("${app.whatsapp.webhook-secret:}") String sharedSecret,
                            @Value("${app.whatsapp.media-hosts:lookaside.fbsbx.com}") String mediaHosts,
                            @Value("${app.whatsapp.media-via-base:false}") boolean mediaViaBase,
                            @Value("${app.whatsapp.template.reply:}") String replyTemplate,
                            @Value("${app.whatsapp.template.languages:en=en,hi=hi,te=te,mr=mr,ta=ta,kn=kn}")
                            String templateLanguages,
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
        this.secretHeader = secretHeader.strip();
        this.sharedSecret = sharedSecret.strip();
        this.mediaHosts = Arrays.stream(mediaHosts.split(",")).map(String::strip).filter(s -> !s.isEmpty())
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
        if (base.getHost() == null) {
            throw new IllegalStateException("WHATSAPP_BASE_URL isn't a valid address");
        }
        if (authValue.isEmpty() || authHeader.isEmpty()) {
            throw new IllegalStateException("WHATSAPP_ENABLED needs WHATSAPP_AUTH_HEADER and WHATSAPP_AUTH_VALUE");
        }
        if (verifyToken.length() < 16) {
            throw new IllegalStateException("WHATSAPP_ENABLED needs WHATSAPP_VERIFY_TOKEN (at least 16 characters)");
        }
        if (appSecret.isEmpty() && sharedSecret.length() < 32) {
            throw new IllegalStateException("WHATSAPP_ENABLED needs WHATSAPP_APP_SECRET (Meta signs the webhook), or "
                    + "WHATSAPP_WEBHOOK_SECRET of at least 32 characters for a provider that doesn't sign");
        }
        if (!sharedSecret.isEmpty() && sharedSecret.length() < 32) {
            throw new IllegalStateException("WHATSAPP_WEBHOOK_SECRET must be at least 32 characters");
        }
        if (acksPerHour < 1 || perSecond < 1 || perSecond > 80) {
            throw new IllegalStateException("app.whatsapp.acks-per-hour must be at least 1, messages-per-second 1 to 80");
        }
    }

    /** "en=en,hi=hi,te=te_IN": our language code to the code the approved template has (missing: English's). */
    private static Map<String, String> parseLanguages(String spec) {
        return Arrays.stream(spec.split(",")).map(String::strip).filter(s -> s.contains("="))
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

    public String appSecret() {
        return appSecret;
    }

    public String secretHeader() {
        return secretHeader;
    }

    public String sharedSecret() {
        return sharedSecret;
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

    /** The approved template sent outside the 24-hour window; empty: none set (such a reply can't go on WhatsApp). */
    public String replyTemplate() {
        return replyTemplate;
    }

    /** The template's language code for our language; English's when it has none. */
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
