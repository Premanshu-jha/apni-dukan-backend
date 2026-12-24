package in.apnidukan.notifications.domain;

import in.apnidukan.common.context.MessageCards.MessageCard;

import java.time.Instant;
import java.util.UUID;

/**
 * One message in a person's in-app list.
 *
 * @param url    the app screen it is about (for example /bookings/{id}), or null
 * @param sentAt when it was (or was due to be) sent
 * @param read   whether the person has opened it in the app
 * @param card   the salon's own card that went with it, or null (MessageCards)
 */
public record InboxItem(UUID id, String type, String title, String body, String url, Instant sentAt, boolean read,
                        MessageCard card) {

    public InboxItem withCard(MessageCard c) {
        return new InboxItem(id, type, title, body, url, sentAt, read, c);
    }
}
