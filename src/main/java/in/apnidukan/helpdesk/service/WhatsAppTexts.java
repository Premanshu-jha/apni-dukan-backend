package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;

import java.util.List;
import java.util.Map;

/**
 * The words of the WhatsApp messages a ticket sends, in the person's language: their account's (users.language), or
 * for a number with no account the script they wrote in (Devanagari: Hindi, Telugu, Tamil, Kannada); English
 * otherwise. The fixed words are the whatsapp.ticket.* texts of notices/*.properties (the "files in the app" note is
 * the emails' email.ticket.files.*); support's own words are sent as they typed them.
 */
final class WhatsAppTexts {

    private static final String KEY = "whatsapp.ticket.";
    private static final List<String> KEYS = List.of("ack", "signedBy", "signature", "resolved", "fileInApp",
            "fileLink");
    /** A media message's caption is at most 1,024 characters (Meta). */
    static final int CAPTION_MAX = 1024;
    /** A text message is at most 4,096 characters (Meta). */
    static final int TEXT_MAX = 4096;

    private WhatsAppTexts() {
    }

    /** "Got it: ticket CLZ-1043 ..." for a new ticket. */
    static String ack(String ticket, Language language) {
        return text(usable(language), "ack", Map.of("ticket", ticket));
    }

    /**
     * Support's reply as it goes on WhatsApp: their words, then (resolved) how to open it again, signed with their
     * first name and the ticket number. Cut to WhatsApp's 4,096 characters (the whole reply is in the app and on the
     * admin website).
     */
    static String reply(String ticket, String words, boolean resolved, String agentName, Language language) {
        Language l = usable(language);
        String signed = agentName == null || agentName.isBlank()
                ? text(l, "signature", Map.of("ticket", ticket))
                : text(l, "signedBy", Map.of("name", firstName(agentName), "ticket", ticket));
        String tail = (resolved ? "\n\n" + text(l, "resolved", Map.of("ticket", ticket)) : "") + "\n\n— " + signed;
        String body = words.isBlank() ? tail.strip() : words + tail;
        if (body.length() <= TEXT_MAX) {
            return body;
        }
        return words.substring(0, Math.max(0, TEXT_MAX - tail.length() - 1)) + "…" + tail;
    }

    /** A file too big for WhatsApp, for someone with the app: "open it in the app". */
    static String fileInApp(String name, Language language) {
        return text(usable(language), "fileInApp", Map.of("name", name));
    }

    /** A file too big for WhatsApp, for a number with no account: a link that works for an hour. */
    static String fileLink(String name, String link, Language language) {
        return text(usable(language), "fileLink", Map.of("name", name, "link", link));
    }

    /**
     * The language of a number with no account, from the script of what they wrote: the script with the most
     * letters among Devanagari (Hindi; Marathi shares it and gets Hindi), Telugu, Tamil and Kannada; English when
     * none (or Latin letters only).
     */
    static Language fromScript(String text) {
        if (text == null) {
            return Language.EN;
        }
        int hi = 0;
        int te = 0;
        int ta = 0;
        int kn = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 'ऀ' && c <= 'ॿ') {
                hi++;
            } else if (c >= 'ఀ' && c <= '౿') {
                te++;
            } else if (c >= '஀' && c <= '௿') {
                ta++;
            } else if (c >= 'ಀ' && c <= '೿') {
                kn++;
            }
        }
        int max = Math.max(Math.max(hi, te), Math.max(ta, kn));
        if (max == 0) {
            return Language.EN;
        }
        return max == hi ? Language.HI : max == te ? Language.TE : max == ta ? Language.TA : Language.KN;
    }

    /** The language, if it has every WhatsApp text; English otherwise (never half one, half the other). */
    static Language usable(Language language) {
        if (language == null) {
            return Language.EN;
        }
        for (String k : KEYS) {
            if (NoticeTexts.template(language, KEY + k).isEmpty()) {
                return Language.EN;
            }
        }
        return language;
    }

    private static String firstName(String name) {
        String n = name.strip();
        int space = n.indexOf(' ');
        return space > 0 ? n.substring(0, space) : n;
    }

    private static String text(Language language, String key, Map<String, ?> values) {
        return NoticeTexts.render(language, KEY + key, values)
                .or(() -> NoticeTexts.render(Language.EN, KEY + key, values))
                .orElseThrow(() -> new IllegalStateException("notices/en.properties lacks " + KEY + key));
    }
}
