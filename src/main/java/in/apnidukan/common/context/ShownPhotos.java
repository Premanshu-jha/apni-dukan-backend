package in.apnidukan.common.context;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A salon's own photos, outside and inside, as customers see them, for our team when one must go at once (the shops module has them). */
public interface ShownPhotos {

    /** Why one went, among the reasons the owner's app has words for (PhotoReason, by the same names). */
    enum Why {
        /** Nude, faked, or somebody under 18. */
        NOT_ALLOWED,
        SHOWS_A_FACE,
        NOT_THIS_SALON
    }

    /** @param front the outside one; else one of the inside */
    record Shown(UUID fileId, boolean front) {
    }

    /** The outside one first, then the inside ones in order. */
    List<Shown> of(UUID shopId);

    /** Those the salon has and customers don't see: they wait for our team, or were sent back or taken off. */
    List<Shown> notShown(UUID shopId);

    /** As {@link #takeOff}, also for one of {@link #notShown}: nobody may see it any more. False: it isn't one of the salon's any more. */
    boolean lockedAway(UUID shopId, UUID fileId, UUID by, String note, Instant now);

    /** Its file goes for good: the salon has it no more, and is asked for another if it had none since. In the caller's transaction. */
    void forget(UUID shopId, UUID fileId, Instant now);

    /**
     * Customers don't see it from now on, and the owner is asked for another; the salon stays as it is. In the caller's transaction, the shop's
     * row held. False: customers don't see it (any more).
     */
    boolean takeOff(UUID shopId, UUID fileId, Why why, UUID by, String note, Instant now);
}
