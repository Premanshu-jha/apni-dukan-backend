package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.helpdesk.domain.Ticket;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * The texts of the emails a ticket sends, in the language of the requester's account (users.language; English when
 * they chose none or have no account): the fixed words are the email.ticket.* texts of notices/*.properties. Every
 * subject carries "[CLZ-1042]" exactly so in every language: a reply to it comes back to the same ticket
 * (InboundEmail.ticketNumber). The support person's own reply and the messages quoted back stay as they were written.
 */
final class TicketEmails {

    /**
     * How much of their last message our reply quotes. An acknowledgement gives back the whole complaint (the
     * Consumer Protection (E-Commerce) Rules: with a copy of it).
     */
    static final int QUOTE = 1000;

    private static final String KEY = "email.ticket.";
    /** Every text an email may use: a language that lacks one of them gets the whole email in English. */
    private static final List<String> KEYS = List.of("ackSubject", "hi", "hiName", "ack", "yourMessage", "addMore",
            "signature", "signedBy", "resolved", "replyMore", "youWrote", "yourRequest", "files.one", "files.other",
            "manualAck", "manualAckCall", "addedSubject", "added", "movedSubject", "moved", "reopenedSubject",
            "reopened", "repliesApp", "repliesEmail", "appCustomer", "appPartner",
            "wroteDown", "autoAck", "manualAckUnproven");

    private TicketEmails() {
    }

    /**
     * The acknowledgement support sends by hand to someone no reply reaches from here (BY_HAND): the ticket number and
     * the day it will be resolved by ({@code dueBy}, in India's time, with the language's month name), and all of what
     * they wrote.
     */
    static String manualAck(Ticket t, Instant dueBy, String message, Language language) {
        Language l = usable(language);
        String due = DateTimeFormatter.ofPattern("d MMMM yyyy", l.locale()).withZone(ZoneId.of("Asia/Kolkata"))
                .format(dueBy);
        return text(l, "manualAck", Map.of("ticket", t.label(), "due", due))
                + copy(text(l, "yourMessage", Map.of()), message);
    }

    /**
     * The same to an address that isn't proven: whoever has it may never have written to us. So the number and the day, and "Did you write to
     * us?", but not a word of what came: else anybody could have us send his words, with our name under them, to a stranger. The copy goes
     * once they said yes.
     */
    static String manualAckUnproven(Ticket t, Instant dueBy, Language language) {
        Language l = usable(language);
        return text(l, "manualAckUnproven", Map.of("ticket", t.label(), "due", day(dueBy, l)));
    }

    /**
     * The same acknowledgement for a call or a letter: the ticket number and the day, without "reply to this email", and
     * what support wrote down.
     */
    static String manualAckCall(Ticket t, Instant dueBy, String message, Language language) {
        Language l = usable(language);
        String due = DateTimeFormatter.ofPattern("d MMMM yyyy", l.locale()).withZone(ZoneId.of("Asia/Kolkata"))
                .format(dueBy);
        return text(l, "manualAckCall", Map.of("ticket", t.label(), "due", due))
                + copy(text(l, "wroteDown", Map.of()), message);
    }

    private static String copy(String heading, String message) {
        return message == null || message.isBlank() ? "" : "\n\n" + heading + "\n" + quoted(message);
    }

    static String ackSubject(Ticket t) {
        return ackSubject(t, Language.EN);
    }

    static String ackSubject(Ticket t, Language language) {
        return "[" + t.label() + "] " + text(language, "ackSubject", Map.of());
    }

    static String ackBody(Ticket t, String name, String message) {
        return ackBody(t, name, message, Language.EN);
    }

    /**
     * "We've got it": sent once the ticket is made and given to someone.
     * @param message their message, quoted back whole; null for an email whose sender couldn't be proven (the address may
     *                not be theirs, so nothing they wrote is sent to it)
     */
    static String ackBody(Ticket t, String name, String message, Language language) {
        Language l = usable(language);
        String quote = message == null ? ""
                : text(l, "yourMessage", Map.of()) + "\n" + quoted(message) + "\n\n";
        return greeting(l, name)
                + text(l, "ack", Map.of("ticket", t.label())) + "\n\n"
                + quote
                + text(l, "addMore", Map.of("ticket", t.label())) + "\n\n"
                + text(l, "signature", Map.of());
    }

    /**
     * The automatic reply to a new email: the ticket's number and the day, and a copy of all we keep of what they wrote (the E-Commerce Rules ask for one).
     * The copy only when the address is proven to be the sender's: anybody can put any address in an email, and would have us send their words
     * to a stranger. Never the subject or the name they gave, and no link in it can be tapped.
     * @param message what they wrote; null when the address isn't proven: then a reply to this email doesn't go into the ticket either
     */
    static String autoBody(Ticket t, Instant dueBy, String message, Language language) {
        Language l = usable(language);
        return text(l, "hi", Map.of()) + "\n\n" + text(l, "autoAck", Map.of("ticket", t.label(), "due", day(dueBy, l))) + "\n\n"
                + (message == null ? "" : text(l, "addMore", Map.of("ticket", t.label())) + "\n\n")
                + text(l, "signature", Map.of())
                + (message == null ? "" : "\n\n" + text(l, "yourMessage", Map.of()) + "\n" + quoted(unlinked(shortened(message, COPY))));
    }

    /**
     * How much of a new email its automatic reply gives back: all that a ticket keeps of one. With the quote marks and the broken links the
     * whole email stays under 50,000 letters, far below what the mail services take.
     */
    static final int COPY = InboundEmail.MAX_TEXT;
    private static final java.util.regex.Pattern DOT_IN_NAME = java.util.regex.Pattern.compile("(?<=[\\p{L}\\p{M}\\p{N}_-])\\.(?=[\\p{L}\\p{N}])");

    /** Mail programs make a link of anything that looks like an address: "www[.]x[.]com", "https[:]//x". Numbers like 3.5 stay. */
    static String unlinked(String text) {
        String t = text.replace("://", "[:]//").replaceAll("(?i)\\b(mailto|tel|sms):(?=\\S)", "$1[:]").replace("@", "[at]");
        return DOT_IN_NAME.matcher(t).replaceAll(m -> Character.isDigit(t.charAt(m.start() - 1)) && Character.isDigit(t.charAt(m.end()))
                && !partOfAddress(t, m.start()) ? "." : "[.]");
    }

    /** "3.5" is a number; "1.2.3.4" may be opened: a digit group with another dot beside it. Looks no further than that dot: a text may be all dots. */
    private static boolean partOfAddress(String t, int dot) {
        int from = dot - 1;
        while (from >= 0 && Character.isDigit(t.charAt(from))) {
            from--;
        }
        if (from >= 0 && t.charAt(from) == '.') {
            return true;
        }
        int to = dot + 1;
        while (to < t.length() && Character.isDigit(t.charAt(to))) {
            to++;
        }
        return to + 1 < t.length() && t.charAt(to) == '.' && Character.isLetterOrDigit(t.charAt(to + 1));
    }

    /** All of a message, each line quoted. */
    private static String quoted(String message) {
        return message.replaceAll("(?m)^", "> ");
    }

    /** Its first QUOTE letters, never half of one that takes two. */
    static String shortened(String message) {
        return shortened(message, QUOTE);
    }

    private static String shortened(String message, int most) {
        if (message.length() <= most) {
            return message;
        }
        int end = Character.isHighSurrogate(message.charAt(most - 1)) ? most - 1 : most;
        return message.substring(0, end) + "…";
    }

    static String addedSubject(Ticket t, Language language) {
        return "[" + t.label() + "] " + text(usable(language), "addedSubject", Map.of());
    }

    /** A day as their language writes it ("15 December 2026"), in India's time: the "resolve it by" day. */
    static String day(Instant at, Language language) {
        Language l = usable(language);
        return DateTimeFormatter.ofPattern("d MMMM yyyy", l.locale()).withZone(ZoneId.of("Asia/Kolkata")).format(at);
    }

    /**
     * Where our reply will be: "We'll reply by email and in the Clozest app" (the Partner app for a partner's ticket),
     * or "We'll reply by email" for someone without the app.
     * @param app null: no app (an email ticket from an address with no account); else "CUSTOMER" or "PARTNER"
     */
    private static String replies(Language l, String app) {
        if (app == null) {
            return text(l, "repliesEmail", Map.of());
        }
        String name = text(l, "PARTNER".equals(app) ? "appPartner" : "appCustomer", Map.of());
        return text(l, "repliesApp", Map.of("app", name));
    }

    /**
     * "We've added your message to ticket CLZ-1001 ... we'll resolve it by {due}": the copy of a message added from the
     * app to a request already open, as the acknowledgement is for a new one.
     * @param message their words, quoted back only to their account's own verified address; null: not quoted
     * @param app     where our reply also shows (see {@link #replies}); null for none
     */
    static String addedBody(Ticket t, String name, String message, Instant dueBy, String app, Language language) {
        Language l = usable(language);
        String quote = message == null || message.isBlank() ? ""
                : text(l, "yourMessage", Map.of()) + "\n" + quoted(message) + "\n\n";
        return greeting(l, name)
                + text(l, "added", Map.of("ticket", t.label(), "due", day(dueBy, l))) + " "
                + replies(l, app) + "\n\n"
                + quote
                + text(l, "addMore", Map.of("ticket", t.label())) + "\n\n"
                + text(l, "signature", Map.of());
    }

    static String reopenedSubject(Ticket t, Language language) {
        return "[" + t.label() + "] " + text(usable(language), "reopenedSubject", Map.of());
    }

    /** Their message opened a resolved request again (by email or from the app): the new resolve-by day. */
    static String reopenedBody(Ticket t, String name, Instant dueBy, String app, Language language) {
        Language l = usable(language);
        return greeting(l, name)
                + text(l, "reopened", Map.of("ticket", t.label(), "due", day(dueBy, l))) + " "
                + replies(l, app) + "\n\n"
                + text(l, "addMore", Map.of("ticket", t.label())) + "\n\n"
                + text(l, "signature", Map.of());
    }

    static String movedSubject(Ticket moved, Language language) {
        Language l = usable(language);
        return "[" + moved.label() + "] " + text(l, "movedSubject", Map.of("ticket", moved.label()));
    }

    /**
     * Support moved one of their messages to a new ticket: which (its day and its words), the new number, the new
     * resolve-by day, and how to add to it.
     */
    static String movedBody(Ticket from, Ticket moved, String name, String message, Instant sentAt, Instant dueBy,
                            Language language) {
        Language l = usable(language);
        String quote = message == null || message.isBlank() ? ""
                : text(l, "yourMessage", Map.of()) + "\n" + quoted(message) + "\n\n";
        return greeting(l, name)
                + text(l, "moved", Map.of("from", from.label(), "ticket", moved.label(), "date", day(sentAt, l),
                "due", day(dueBy, l))) + "\n\n"
                + quote
                + text(l, "addMore", Map.of("ticket", moved.label())) + "\n\n"
                + text(l, "signature", Map.of());
    }

    static String replySubject(Ticket t) {
        return replySubject(t, Language.EN);
    }

    /** "Re: [CLZ-1042] " and their own subject, or "Your request" in their language when there is none. */
    static String replySubject(Ticket t, Language language) {
        String subject = t.subject().replaceAll("^(?i)((re|fwd?)\\s*:\\s*)+", "")
                .replace("[" + t.label() + "]", "").strip();
        return "Re: [" + t.label() + "] " + (subject.isEmpty() || subject.equals("(no subject)")
                ? text(usable(language), "yourRequest", Map.of()) : subject);
    }

    static String replyBody(Ticket t, String name, String reply, boolean resolved, String agentName,
                            String theirLast) {
        return replyBody(t, name, reply, resolved, agentName, theirLast, Language.EN);
    }

    /**
     * A support person's answer (as they typed it); when it resolves the ticket, how to open it again; their last
     * message quoted below.
     * @param agentName the support person's name (null: none; never their phone)
     */
    static String replyBody(Ticket t, String name, String reply, boolean resolved, String agentName,
                            String theirLast, Language language) {
        Language l = usable(language);
        return greeting(l, name)
                + reply + "\n\n"
                + (resolved ? text(l, "resolved", Map.of("ticket", t.label())) : text(l, "replyMore", Map.of()))
                + "\n\n"
                + (agentName == null || agentName.isBlank() ? text(l, "signature", Map.of())
                : text(l, "signedBy", Map.of("name", firstName(agentName))))
                + (theirLast == null ? "" : "\n\n" + text(l, "youWrote", Map.of()) + "\n" + quoted(shortened(theirLast)));
    }

    /** "(We sent 2 files with this reply. See them in the Clozest app: ...)": under a reply that came with files. */
    static String filesNote(int count, Language language) {
        return text(usable(language), count == 1 ? "files.one" : "files.other", Map.of("count", count));
    }

    private static String greeting(Language l, String name) {
        return (name == null || name.isBlank() ? text(l, "hi", Map.of())
                : text(l, "hiName", Map.of("name", firstName(name)))) + "\n\n";
    }

    private static String firstName(String name) {
        String n = name.strip();
        int space = n.indexOf(' ');
        return space > 0 ? n.substring(0, space) : n;
    }

    /** The language, if it has every text of the emails; English otherwise (never half one, half the other). */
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

    /** The text in the language (usable() checked it has it), or in English for a value it can't fill. */
    private static String text(Language language, String key, Map<String, ?> values) {
        return NoticeTexts.render(language, KEY + key, values)
                .or(() -> NoticeTexts.render(Language.EN, KEY + key, values))
                .orElseThrow(() -> new IllegalStateException("notices/en.properties lacks " + KEY + key));
    }
}
