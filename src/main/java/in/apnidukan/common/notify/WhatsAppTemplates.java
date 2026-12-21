package in.apnidukan.common.notify;

import java.util.List;

/**
 * Sends Clozest's approved WhatsApp templates to people without an account (walk-ins who said yes at a salon), from the
 * one Clozest number. Implemented by the helpdesk module, which owns the WhatsApp provider; used by the salon module's
 * send queue (WalkInWhatsApp), so neither depends on the other. Tests use a fake.
 *
 * <p>Not ready (the provider isn't set up, or no template is named for a message): nothing is sent, and the queue
 * records it as not sent. There is no switch: once the provider and the templates are set, messages go.
 */
public interface WhatsAppTemplates {

    /** Kinds of message, each an approved template per language (see application.properties). */
    enum Kind {
        /** T1: a kept time today. Values: salon, time, barber. */
        REMINDER,
        /** After a walk-in's services, once per person and salon. Values: salon, salon code. No first-message form. */
        THANK_YOU,
        /** T2: time to come back. Values: service, salon. */
        COME_BACK,
        /** T3: a birthday wish with a name. Values: name, salon. */
        BIRTHDAY,
        /** T3 without a name. Values: salon. */
        BIRTHDAY_NO_NAME,
        /** T4: the answer to START. No values. */
        STARTED,
        /**
         * T5 as a template, for a number whose saved yes is in another language than English (Deepak 9/10). No
         * values. Not named (or not approved in that language): the plain English reply, as before.
         */
        STOPPED
    }

    /**
     * Whether this kind can be sent now: the provider is set up and its template is named (with {@code first}: its
     * first-message form too, which ends with the notice line instead of "Reply STOP").
     */
    boolean ready(Kind kind, boolean first);

    /**
     * As {@link #ready(Kind, boolean)}, and approved in this language (send would otherwise fall back to English).
     */
    default boolean ready(Kind kind, boolean first, String language) {
        return ready(kind, first);
    }

    /**
     * Sends the template to an Indian mobile number (10 digits) in the reader's language (en, hi, te, ...; English
     * when that language has no template). Returns the provider's message id.
     * @param first the number's first message: the template's form with the notice line (Pooja's W4)
     * @throws Failed when the provider refused it or couldn't be reached
     */
    String send(String phone, Kind kind, boolean first, String language, List<String> values);

    /**
     * As {@link #send(String, Kind, boolean, String, List)}, with our own id for the message (the queue row's), which a
     * provider that takes one (MSG91) returns in its delivery reports.
     */
    default String send(String phone, Kind kind, boolean first, String language, List<String> values,
                        java.util.UUID messageId) {
        return send(phone, kind, first, language, values);
    }

    /**
     * Whether the provider reports each message's delivery to us by our own id (MSG91's webhook): then a thank-you
     * without any report for hours is an alert. Meta's format reports to the support number's webhook instead.
     */
    default boolean deliveryReports() {
        return false;
    }

    /** Whether a plain text (inside the 24 hours after the person wrote) can be sent now: the provider is set up. */
    default boolean textReady() {
        return false;
    }

    /**
     * Sends a plain text to an Indian mobile number (10 digits), as the answer to a message they just sent (the STOP
     * reply, A3: free-form, inside WhatsApp's 24-hour window). Returns the provider's message id.
     * @throws Failed as {@link #send}
     */
    default String sendText(String phone, String text) {
        throw new Failed("NOT_SET_UP", false);
    }

    /** The provider refused the message ({@code retryable}: try again later) or didn't answer. */
    final class Failed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final boolean retryable;
        private final String reason;
        private final boolean unknown;

        public Failed(String reason, boolean retryable) {
            this(reason, retryable, false);
        }

        /**
         * @param unknown the provider never gave a clear answer (no answer in time, or taken without an id): it may
         *                have gone, so it is never sent again (N4)
         */
        public Failed(String reason, boolean retryable, boolean unknown) {
            super("WhatsApp template not sent: " + reason);
            this.reason = reason;
            this.retryable = retryable;
            this.unknown = unknown;
        }

        public boolean unknown() {
            return unknown;
        }

        public boolean retryable() {
            return retryable;
        }

        /** What is saved with the message (never a text or a number). */
        public String reason() {
            return reason;
        }
    }
}
