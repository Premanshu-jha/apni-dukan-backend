package in.apnidukan.common.context;

import java.util.UUID;

/** Whether customers can find and book this salon now, whatever it paid: for what its owner is told. Implemented by the salon module. */
public interface OnlineBookings {

    enum State {
        ON,
        /** Our team hasn't approved it, or suspended it. */
        NOT_LIVE,
        /** It has no number customers can call (NumberNeeded): its owner chooses one. */
        NO_NUMBER,
        /** The same, and he did: a landline that our team calls first. */
        OUR_CALL,
        /** Its owner paused online bookings. */
        PAUSED
    }

    /** What stops them first, its subscription left out. Read now, also within the caller's transaction. */
    State of(UUID shopId);

    /** It takes new online bookings now, its subscription counted too: what a booking itself is refused by. */
    boolean open(UUID shopId);
}
