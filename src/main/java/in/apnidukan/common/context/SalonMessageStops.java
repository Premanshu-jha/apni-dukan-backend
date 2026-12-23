package in.apnidukan.common.context;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * Implemented by the salon module, for the message sender: asked once more just before messages go out, so one that was
 * waiting (or being tried again) doesn't reach a person who stopped that salon's messages meanwhile.
 */
public interface SalonMessageStops {

    /**
     * A message about to go.
     * @param type  its type (BOOKING_OFFER, ...)
     * @param refId what it is about; may be null
     */
    record Waiting(UUID id, UUID userId, String type, UUID refId) {
    }

    /**
     * The ids of those that must not go. Messages about a booking are never among them, and a batch with nothing a
     * person can stop costs no database read.
     */
    Set<UUID> stopped(Collection<Waiting> messages);
}
