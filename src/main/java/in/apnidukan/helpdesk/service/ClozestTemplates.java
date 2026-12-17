package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.WhatsAppTemplates;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The walk-ins' WhatsApp templates (T1 to T4 of the Grow features), sent through the same provider and number as
 * support's WhatsApp ({@link WhatsAppProvider}, {@link WhatsAppSettings}). Ready only when WhatsApp is set up and the
 * kind's template is named in app.whatsapp.walk-in.templates (KIND=name, and KIND_FIRST=name for the form the first
 * message to a number takes, with the notice line). Nothing named: nothing is sent. Never logs a number or a text.
 */
@Component
public class ClozestTemplates implements WhatsAppTemplates {

    private final WhatsAppProvider provider;
    private final WhatsAppSettings settings;
    private final Map<String, String> names;
    private final Map<String, String> languages;

    public ClozestTemplates(WhatsAppProvider provider, WhatsAppSettings settings,
                            @Value("${app.whatsapp.walk-in.templates:}") String templates,
                            @Value("${app.whatsapp.walk-in.languages:en=en}") String languages) {
        this.provider = provider;
        this.settings = settings;
        this.names = pairs(templates, true);
        this.languages = pairs(languages, false);
    }

    /** "A=x,B=y" (upper-cased keys when {@code upperKeys}), blanks left out. */
    static Map<String, String> pairs(String spec, boolean upperKeys) {
        return Arrays.stream(spec.split(",", -1)).map(String::strip).filter(s -> s.contains("="))
                .map(s -> s.split("=", 2)).filter(p -> !p[0].isBlank() && !p[1].isBlank())
                .collect(Collectors.toUnmodifiableMap(
                        p -> upperKeys ? p[0].strip().toUpperCase(Locale.ROOT) : p[0].strip(), p -> p[1].strip(),
                        (a, b) -> a));
    }

    private String name(Kind kind, boolean first) {
        return names.get(first ? kind.name() + "_FIRST" : kind.name());
    }

    @Override
    public boolean ready(Kind kind, boolean first) {
        return settings.enabled() && name(kind, first) != null;
    }

    @Override
    public boolean ready(Kind kind, boolean first, String language) {
        return ready(kind, first) && language != null && languages.containsKey(language);
    }

    @Override
    public String send(String phone, Kind kind, boolean first, String language, List<String> values) {
        String name = name(kind, first);
        if (!settings.enabled() || name == null) {
            throw new Failed("NOT_SET_UP", false);
        }
        String code = languages.getOrDefault(language, languages.getOrDefault("en", "en"));
        try {
            return provider.sendTemplate("91" + phone, name, code, values, null);
        } catch (WhatsAppProvider.ProviderException e) {
            throw failed(e);
        }
    }

    @Override
    public boolean textReady() {
        return settings.enabled();
    }

    @Override
    public String sendText(String phone, String text) {
        if (!settings.enabled()) {
            throw new Failed("NOT_SET_UP", false);
        }
        try {
            return provider.sendText("91" + phone, text);
        } catch (WhatsAppProvider.ProviderException e) {
            throw failed(e);
        }
    }

    /**
     * No answer (status 0), taken without an id (200), or a gateway's 502 / 504 in front of 360dialog (it may have
     * passed the message on before its answer was lost; Neha's L4): unknown whether it went, so never sent again (N4).
     * Anything else is a clear answer.
     */
    static Failed failed(WhatsAppProvider.ProviderException e) {
        int s = e.status();
        return new Failed(e.reason(), e.retryable(), s == 0 || s == 200 || s == 502 || s == 504);
    }
}
