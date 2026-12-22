package in.apnidukan.helpdesk.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One message of a ticket's conversation.
 * @param seq         the order they came in (a reply checks the support person saw up to here)
 * @param direction   IN (from the person) or OUT (our reply)
 * @param authorId    the support person for OUT; the person's account for IN, when known
 * @param attachments the email's attachments, kept only in the Gmail copy
 * @param senderVerified false for an email whose From couldn't be proven
 * @param whatsapp       it came by WhatsApp (IN), or was typed in the WhatsApp Business app on the phone (OUT)
 * @param about          the app screen it was written from (a key such as "bookings"); null otherwise
 * @param aboutApp       the app that screen is in, or a chat message was written in (CUSTOMER or PARTNER); null for
 *                       older messages and without either
 * @param topic          the quick choice tapped in the support chat; null for none
 * @param bookingId      the visit picked with it; null for none
 */
public record TicketMessage(UUID id, long seq, String direction, UUID authorId, String body, int attachments,
                            boolean senderVerified, Instant createdAt, boolean whatsapp,
                            String about, String aboutApp, SupportTopic topic, UUID bookingId) {
}
