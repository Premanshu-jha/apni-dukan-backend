package in.apnidukan.common.context;

import java.util.UUID;

/**
 * "Tell us" about something in the customer app: it becomes the person's own message in their chat with Clozest support,
 * where our team answers. Implemented by the helpdesk module.
 */
public interface SupportReports {

    /**
     * Joins the caller's transaction; the caller holds none of the helpdesk's locks. The same {@code id} again writes
     * nothing. 429 TOO_MANY_MESSAGES by the chat's own limits.
     * @param id    the report's own
     * @param text  at most 5,000 characters
     * @param about the app's screen, a key such as "salon-card"
     */
    void fromCustomer(UUID userId, UUID id, String text, String about);
}
