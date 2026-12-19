package in.apnidukan.common.context;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The visits people name when they write to support ("Problem with a salon"). Implemented by the salon module, used by
 * the helpdesk, so neither depends on the other.
 */
public interface SupportVisits {

    /** This person's own booking; empty for anyone else's, and for one that doesn't exist. */
    Optional<Visit> ofCustomer(UUID customerId, UUID bookingId);

    /** Bookings named on messages, by id (unknown ones are left out): one read for the bookings, one for the salons. */
    Map<UUID, Visit> find(Collection<UUID> bookingIds);

    /** A booking as support and the person who made it see it. */
    record Visit(UUID bookingId, String bookingNo, UUID salonId, String salonName, Instant startsAt) {
    }
}
