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

    /**
     * As {@link #find}, each with its salon's phone (the owner's, to call): for the team's ticket screen only, never for
     * the customer's own messages. One more read for all the salons.
     */
    Map<UUID, Visit> findForTeam(Collection<UUID> bookingIds);

    /**
     * A booking as support and the person who made it see it.
     * @param status     CONFIRMED, IN_SERVICE, COMPLETED, CANCELLED_..., NO_SHOW: as the booking has it
     * @param barberName who it is (or was) with
     * @param bookedAt   when they booked it
     * @param startedAt  when the salon started it; null until then
     * @param finishedAt when it was finished; null unless it was completed
     * @param salonPhone the salon owner's phone: only in {@link #findForTeam}, else null
     * @param cancelReasonCode a missed booking the salon took back: NO_SHOW_UNDONE, or CAME_LATE (she came late and was added
     *                   as a walk-in); null for anything else
     * @param cantFind  what became of "I can't find the salon", for our team only ({@link #findForTeam}); null: a walk-in, or too early for it
     */
    record Visit(UUID bookingId, String bookingNo, UUID salonId, String salonName, Instant startsAt, String status,
                 String barberName, Instant bookedAt, Instant startedAt, Instant finishedAt, String salonPhone,
                 String cancelReasonCode, NotFound cantFind) {
    }

    /**
     * "I can't find the salon" for this visit, and whether it counts against the customer now.
     * @param sentAt         null: it wasn't sent
     * @param seenAt         when the salon had it on a screen
     * @param answer         COMING_OUT or WILL_CALL; null: none
     * @param answeredBy     a name; may be null
     * @param nobodyAnswered it was sent, and nobody answered within 3 minutes
     * @param counted        a strike stands for this booking
     * @param tappedFor      the booking's time when they sent it; null: they didn't. Another one than now: they moved it since
     * @param movedAt        when they moved it to a later time from there; null: they didn't
     */
    record NotFound(Instant sentAt, Instant seenAt, String answer, Instant answeredAt, String answeredBy, boolean nobodyAnswered,
                    boolean counted, Instant tappedFor, Instant movedAt) {
    }
}
