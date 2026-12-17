package in.apnidukan.common.context;

import java.time.Instant;

/**
 * STOP and START sent to the Clozest WhatsApp number. The helpdesk module receives them and keeps the one opt-out
 * list (WhatsAppOptOuts); the salon module is told, so its walk-in side follows. Neither depends on the other.
 */
public interface WhatsAppReplies {

    /**
     * This number (10 digits) replied STOP: its waiting walk-in messages are cancelled and its walk-in birthdays at
     * every salon deleted (M4). In the caller's transaction; safe to call twice.
     */
    void stopped(String phone, Instant at);

    /** This number sent START and its opt-out was removed: the answer (T4) is queued. In the caller's transaction. */
    void started(String phone, Instant at);
}
