package in.apnidukan.salon.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * "I can't find the salon", sent for a booking at one of its times, and what the rules make of it. The plan's numbers are here.
 *
 * @param sentAt      the first time; {@code lastSentAt}: again
 * @param seenAt      since it was last sent; null: not yet
 * @param answeredBy  null: nobody
 * @param notCounted  missed or cancelled late, and it didn't count
 * @param movedLater  this booking was already moved once although it was too late for that
 * @param movedAt     it was moved from this time then, although it was too late for that; null: not from this one
 * @param freeUsedFor when the booking started that last didn't count for this customer; null: none
 */
public record CantFindMessage(UUID appointmentId, Instant startsAt, UUID shopId, UUID customerId, Instant sentAt, Instant lastSentAt, int times,
                              Instant seenAt, Answer answer, Instant answeredAt, UUID answeredBy, boolean notCounted, boolean movedLater,
                              Instant movedAt, Instant freeUsedFor) {

    public enum Answer { COMING_OUT, WILL_CALL }

    /** It can be sent from so long before the start... */
    public static final Duration FROM = Duration.ofMinutes(30);
    /** ...until the kept time ends (SalonDayService.LATE_ALLOWANCE). */
    public static final Duration KEPT = Duration.ofMinutes(10);
    /** So long the salon has to answer. */
    public static final Duration ANSWER_WITHIN = Duration.ofMinutes(3);
    /** A miss that doesn't count: once in so long. */
    public static final Duration FREE_AGAIN = Duration.ofDays(90);
    static final int TIMES = 2;

    public Instant keptUntil() {
        return startsAt.plus(KEPT);
    }

    public Instant noAnswerAt() {
        return lastSentAt.plus(ANSWER_WITHIN);
    }

    public boolean noAnswer(Instant now) {
        return answer == null && !now.isBefore(noAnswerAt());
    }

    /**
     * Missing it won't count (or didn't): nobody answered, it was sent at least 3 minutes before the kept time ended, and no other booking
     * of this customer was let off in the 90 days before.
     */
    public boolean wontCount() {
        return notCounted || answer == null && !sentAt.plus(ANSWER_WITHIN).isAfter(keptUntil()) && free();
    }

    /** No other booking of this customer was let off in the 90 days before. */
    private boolean free() {
        return freeUsedFor == null || !freeUsedFor.isAfter(startsAt.minus(FREE_AGAIN));
    }

    /**
     * Cancelled at its new time after a late move from this one: the salon didn't answer then, so it is let off as a cancel would have been,
     * once in 90 days. Otherwise it counts as late, however far ahead it is now: moving first would dodge the strike.
     */
    public boolean cancelAfterMoveWontCount() {
        return movedAt != null && (notCounted || answer == null && free());
    }

    /** The same for a late cancel, once the salon had its 3 minutes: else sending and cancelling at once would always be free. */
    public boolean cancelWontCount(Instant now) {
        return wontCount() && waitedInVain(now);
    }

    public boolean canMoveLater(Instant now) {
        return !movedLater && waitedInVain(now) && now.isBefore(keptUntil());
    }

    public boolean canSendAgain(Instant now) {
        return times < TIMES && noAnswer(now) && now.isBefore(keptUntil());
    }

    private boolean waitedInVain(Instant now) {
        return answer == null && !now.isBefore(sentAt.plus(ANSWER_WITHIN));
    }
}
