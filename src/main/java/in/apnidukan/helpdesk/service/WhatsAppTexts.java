package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;

import java.time.Instant;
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
    private static final List<String> KEYS = List.of("ack", "ackQuote", "ackMore", "signedBy", "signature",
            "resolved", "fileInApp", "fileLink", "added", "moved", "reopened", "appCustomer", "appPartner");
    /** The public privacy policy the "Got it" links to (people without an account never saw it in an app). */
    static final String PRIVACY = "https://clozest.in/privacy";
    /** A media message's caption is at most 1,024 characters (Meta). */
    static final int CAPTION_MAX = 1024;
    /** A text message's body is at most 4,096 characters (Meta's Cloud API docs, "Text messages", read Dec 2026). */
    static final int TEXT_MAX = 4096;

    private WhatsAppTexts() {
    }

    /**
     * "Clozest Support: we've got your message and opened ticket CLZ-1043. We'll reply here on WhatsApp...", their
     * message quoted back (their copy of what they asked; left out for a photo without words), how to add more, and the
     * privacy policy's address. The quote is whole, as by email, unless all of it together would be longer than one
     * WhatsApp message: then as much as fits, ending in "…".
     */
    static String ack(String ticket, String theirWords, Language language) {
        Language l = usable(language);
        String words = theirWords == null ? "" : theirWords.replaceAll("\\s+", " ").strip();
        if (words.startsWith("[")) {
            words = "";   // only our note about a file: nothing of theirs to quote
        }
        String start = text(l, "ack", Map.of("ticket", ticket));
        String end = "\n\n" + text(l, "ackMore", Map.of("privacy", PRIVACY));
        if (words.isEmpty()) {
            return start + end;
        }
        int room = TEXT_MAX - start.length() - end.length() - 2 - text(l, "ackQuote", Map.of("quote", "")).length();
        return start + "\n\n" + text(l, "ackQuote", Map.of("quote", upTo(words, room))) + end;
    }

    /** The words, or as many of them as fit with a "…", never half of a character written with two (an emoji). */
    private static String upTo(String words, int max) {
        if (words.length() <= max) {
            return words;
        }
        int end = Character.isHighSurrogate(words.charAt(max - 2)) ? max - 2 : max - 1;
        return words.substring(0, end) + "…";
    }

    /**
     * Support's reply as it goes on WhatsApp: their words, then (resolved) how to open it again, signed with their
     * first name and the ticket number. Longer than WhatsApp's 4,096 characters, it is split into several messages
     * (at a line break or space where there is one), sent in order; the signature ends the last.
     */
    static List<String> reply(String ticket, String words, boolean resolved, String agentName, Language language) {
        Language l = usable(language);
        String signed = agentName == null || agentName.isBlank()
                ? text(l, "signature", Map.of("ticket", ticket))
                : text(l, "signedBy", Map.of("name", firstName(agentName), "ticket", ticket));
        String tail = (resolved ? "\n\n" + text(l, "resolved", Map.of("ticket", ticket)) : "") + "\n\n— " + signed;
        if (words.isBlank()) {
            return List.of(tail.strip());
        }
        List<String> parts = new java.util.ArrayList<>();
        String rest = words;
        while (rest.length() + tail.length() > TEXT_MAX) {
            int cut = cutAt(rest, TEXT_MAX);
            parts.add(rest.substring(0, cut).strip());
            rest = rest.substring(cut).strip();
        }
        parts.add(rest.isEmpty() ? tail.strip() : rest + tail);
        return List.copyOf(parts);
    }

    /** Where to end a part of at most {@code max} characters: the last line break, else space, in its second half. */
    private static int cutAt(String text, int max) {
        int end = Math.min(max, text.length());
        int at = text.lastIndexOf('\n', end - 1);
        if (at < end / 2) {
            at = text.lastIndexOf(' ', end - 1);
        }
        if (at < end / 2) {
            at = end;
            // never between the two halves of a character written with two (an emoji)
            if (Character.isHighSurrogate(text.charAt(at - 1))) {
                at--;
            }
        }
        return at;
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

    /** "Clozest Support: we've added your message to ticket CLZ-1043..." (a message added from the app). */
    static String added(String ticket, Instant dueBy, String app, Language language) {
        Language l = usable(language);
        String name = text(l, "PARTNER".equals(app) ? "appPartner" : "appCustomer", Map.of());
        return text(l, "added", Map.of("ticket", ticket, "due", TicketEmails.day(dueBy, l), "app", name));
    }

    /** "Clozest Support: your message has opened ticket CLZ-1043 again. We'll resolve it by …" (never their words). */
    static String reopened(String ticket, Instant dueBy, Language language) {
        Language l = usable(language);
        return text(l, "reopened", Map.of("ticket", ticket, "due", TicketEmails.day(dueBy, l)));
    }

    /**
     * "...we've moved your message of 12 December 2026 ("the first words…") from ticket CLZ-1043 to a new ticket,
     * CLZ-1050 ... we'll resolve it by …"
     */
    static String moved(String from, String ticket, String theirWords, Instant sentAt, Instant dueBy,
                        Language language) {
        Language l = usable(language);
        String words = theirWords == null ? "" : theirWords.replaceAll("\\s+", " ").strip();
        // 80 characters at most with the "…", counted in code points: an emoji is never cut in half
        String quote = words.codePointCount(0, words.length()) <= 80 ? words
                : words.substring(0, words.offsetByCodePoints(0, 79)) + "…";
        return text(l, "moved", Map.of("from", from, "ticket", ticket, "quote", quote,
                "date", TicketEmails.day(sentAt, l), "due", TicketEmails.day(dueBy, l)));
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
