package in.apnidukan.common.context;

import java.time.Instant;

/**
 * STOP and START sent to the Clozest WhatsApp number. The helpdesk module receives the messages; the salon module keeps
 * the opt-outs (one list for every salon) and answers START. Neither depends on the other.
 */
public interface WhatsAppReplies {

    /**
     * This number (10 digits) replied STOP: nothing more goes to it on WhatsApp from any salon, its waiting messages
     * are cancelled and its walk-in birthdays are deleted. In the caller's transaction; safe to call twice.
     */
    void stopped(String phone, Instant at);

    /** This number sent START: its opt-out is removed (every salon's yes from before counts again). Safe twice. */
    void started(String phone, Instant at);
}
