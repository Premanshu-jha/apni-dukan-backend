package in.apnidukan.common.context;

import java.time.Instant;
import java.util.UUID;

/**
 * Delivery reports of the walk-ins' WhatsApp messages (MSG91's webhook). The helpdesk module receives them; the salon
 * module keeps the messages (whatsapp_messages) and records each report on its own message. Neither depends on the other.
 */
public interface WhatsAppDeliveries {

    /** What became of one report. */
    enum Outcome {
        /** Recorded on our message (or an older report than what is recorded: nothing to change). */
        RECORDED,
        /** Our message is being sent at this moment and isn't recorded as sent yet: try again shortly. */
        NOT_YET,
        /** Not a message of ours to this number: ignored. */
        NOT_OURS
    }

    /**
     * A report about our message {@code ourId} (the id we sent as MSG91's CRQID). Forward only: SENT, then DELIVERED, then
     * READ; FAILED only before DELIVERED. In the caller's transaction.
     * @param phone  the 10-digit mobile the report names, which must be the message's; null when it named only Meta's
     *               user id (then our id alone decides)
     * @param status SENT, DELIVERED, READ or FAILED
     * @param code   Meta's code on a failure (at most 20 characters), or null
     * @param at     the report's own time
     */
    Outcome delivery(UUID ourId, String phone, String status, String code, Instant at);

    /** The 10-digit mobile our message {@code ourId} went to, if it is ours and was sent (or may have been). */
    java.util.Optional<String> phoneOf(UUID ourId);
}
