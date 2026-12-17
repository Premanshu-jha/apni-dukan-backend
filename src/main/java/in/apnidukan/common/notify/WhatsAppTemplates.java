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
        /** T2: time to come back. Values: service, salon. */
        COME_BACK,
        /** T3: a birthday wish with a name. Values: name, salon. */
        BIRTHDAY,
        /** T3 without a name. Values: salon. */
        BIRTHDAY_NO_NAME,
        /** T4: the answer to START. No values. */
        STARTED
    }

    /**
     * Whether this kind can be sent now: the provider is set up and its template is named (with {@code first}: its
     * first-message form too, which ends with the notice line instead of "Reply STOP").
     */
    boolean ready(Kind kind, boolean first);

    /**
     * Sends the template to an Indian mobile number (10 digits) in the reader's language (en, hi, te, ...; English
     * when that language has no template). Returns the provider's message id.
     * @param first the number's first message: the template's form with the notice line (Pooja's W4)
     * @throws Failed when the provider refused it or couldn't be reached
     */
    String send(String phone, Kind kind, boolean first, String language, List<String> values);

    /** The provider refused the message ({@code retryable}: try again later) or didn't answer. */
    final class Failed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final boolean retryable;
        private final String reason;

        public Failed(String reason, boolean retryable) {
            super("WhatsApp template not sent: " + reason);
            this.reason = reason;
            this.retryable = retryable;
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
