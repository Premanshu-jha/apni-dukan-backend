package in.apnidukan.helpdesk.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * WhatsApp through MSG91 (round 2026-12, docs/round-2026-12/api.md part 3), all from environment variables (see
 * "WhatsApp through MSG91" in the README). On when WHATSAPP_PROVIDER=msg91: then {@link Msg91WhatsApp} is the provider,
 * only the walk-ins' thank-you is sent, and MSG91's delivery reports and STOP/START come to
 * POST /api/v1/webhooks/msg91/whatsapp. Today's provider (Meta's format) stays the default, WHATSAPP_PROVIDER=cloud.
 *
 * <p>Switched on without what it needs (the integrated number, the auth value, an https address) the server refuses to
 * start. The support number's own webhook (WHATSAPP_ENABLED, Meta's format) must stay off beside it: MSG91 sends nothing in
 * that format, and the helpdesk would otherwise wait for messages that never come. The webhook secret may be left empty:
 * then the webhook refuses everything (403), as it does a wrong one.
 */
@Component
public final class Msg91Settings {

    /** MSG91's address for templates, as its help shows it (api.md first said control.msg91.com). */
    public static final String DEFAULT_URL = "https://api.msg91.com/api/v5/whatsapp/whatsapp-outbound-message/bulk/";
    /** The header MSG91's webhook brings our secret in (set in MSG91's webhook as a custom header). */
    public static final String SECRET_HEADER = "X-Clozest-Webhook-Secret";

    private final boolean on;
    private final String integratedNumber;
    private final String authValue;
    private final URI url;
    private final byte[] secret;
    private final byte[] previousSecret;

    public Msg91Settings(@Value("${app.whatsapp.provider:cloud}") String provider,
                         @Value("${app.whatsapp.enabled:false}") boolean supportNumberOn,
                         @Value("${app.whatsapp.integrated-number:}") String integratedNumber,
                         @Value("${app.whatsapp.auth-value:}") String authValue,
                         @Value("${app.whatsapp.msg91.url:" + DEFAULT_URL + "}") String url,
                         @Value("${app.whatsapp.webhook-secret:}") String secret,
                         @Value("${app.whatsapp.webhook-secret-previous:}") String previousSecret) {
        String p = provider.strip().toLowerCase(Locale.ROOT);
        if (!"cloud".equals(p) && !"msg91".equals(p)) {
            throw new IllegalStateException("WHATSAPP_PROVIDER must be cloud or msg91");
        }
        boolean msg91 = "msg91".equals(p);
        String number = integratedNumber.replaceAll("\\D", "");
        URI address = parse(url.strip());
        String s = secret.strip();
        String prev = previousSecret.strip();
        if (msg91) {
            if (supportNumberOn) {
                throw new IllegalStateException("WHATSAPP_PROVIDER=msg91 sends only the walk-ins' thank-you: leave "
                        + "WHATSAPP_ENABLED off (the support number's webhook is in Meta's format, which MSG91 doesn't send)");
            }
            if (number.length() < 10 || number.length() > 15) {
                throw new IllegalStateException("WHATSAPP_PROVIDER=msg91 needs WHATSAPP_INTEGRATED_NUMBER (the number "
                        + "with its country code, as MSG91 shows it)");
            }
            if (authValue.isBlank()) {
                throw new IllegalStateException("WHATSAPP_PROVIDER=msg91 needs WHATSAPP_AUTH_VALUE (MSG91's auth key)");
            }
            boolean local = "127.0.0.1".equals(address.getHost()) || "localhost".equals(address.getHost());
            if (!"https".equalsIgnoreCase(address.getScheme()) && !local) {
                throw new IllegalStateException("WHATSAPP_MSG91_URL must start with https://");
            }
            if ((!s.isEmpty() && s.length() < 32) || (!prev.isEmpty() && prev.length() < 32)) {
                throw new IllegalStateException("WHATSAPP_WEBHOOK_SECRET and WHATSAPP_WEBHOOK_SECRET_PREVIOUS must be at "
                        + "least 32 characters");
            }
        }
        this.on = msg91;
        this.integratedNumber = number;
        this.authValue = authValue.strip();
        this.url = address;
        this.secret = s.getBytes(StandardCharsets.UTF_8);
        this.previousSecret = prev.getBytes(StandardCharsets.UTF_8);
    }

    private static URI parse(String url) {
        try {
            URI u = URI.create(url);
            if (u.getHost() == null || u.getScheme() == null) {
                throw new IllegalStateException("WHATSAPP_MSG91_URL isn't a valid address");
            }
            return u;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("WHATSAPP_MSG91_URL isn't a valid address", e);
        }
    }

    /** Whether WHATSAPP_WEBHOOK_SECRET is set (the production check refuses msg91 without it). */
    public boolean hasSecret() {
        return secret.length > 0;
    }

    /** WHATSAPP_PROVIDER=msg91. */
    public boolean on() {
        return on;
    }

    /** Our WhatsApp number in MSG91 (digits, with the country code). */
    public String integratedNumber() {
        return integratedNumber;
    }

    /** Whether the number a webhook names is ours (digits compared, with or without India's 91). */
    public boolean ours(String number) {
        String d = number == null ? "" : number.replaceAll("\\D", "");
        return d.equals(integratedNumber) || ("91" + d).equals(integratedNumber) || d.equals("91" + integratedNumber);
    }

    public String authValue() {
        return authValue;
    }

    public URI url() {
        return url;
    }

    /**
     * Whether the header holds our webhook secret, or the one before it while it is being changed. Compared in constant
     * time, both always; with no secret set, never.
     */
    public boolean secretMatches(String header) {
        if (header == null) {
            return false;
        }
        byte[] given = header.strip().getBytes(StandardCharsets.UTF_8);
        boolean current = secret.length > 0 && MessageDigest.isEqual(given, secret);
        boolean previous = previousSecret.length > 0 && MessageDigest.isEqual(given, previousSecret);
        return current | previous;
    }
}
