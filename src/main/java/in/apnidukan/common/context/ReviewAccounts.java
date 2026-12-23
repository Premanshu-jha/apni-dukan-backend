package in.apnidukan.common.context;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * Implemented by the sign-in module (the Play review number, G1), for the salon bookings: Google's reviewer must never
 * book at a real salon, only at a test salon (one whose owner is a test account).
 */
public interface ReviewAccounts {

    /**
     * False only when this customer is the Play review number's account and the salon's owner is not a test account.
     * Every other customer: true, with no database read while the review number is off.
     */
    boolean mayBookAt(UUID customerId, UUID salonId);

    /**
     * Deepak 7: whether this customer may see test salons (one whose owner is a test account, as the Play review
     * salon): only test accounts (the review account's included). Real customers never find one.
     */
    default boolean seesTestSalons(UUID customerId) {
        return false;
    }

    /**
     * Deepak 7: this salon is a test salon and this customer is no test account: to them it isn't there (404 as an
     * unknown salon, in search, on its page, by its code, and when booking).
     */
    default boolean hiddenFrom(UUID customerId, UUID salonId) {
        return false;
    }

    /** Which of these salons are hidden from this customer (as hiddenFrom), for a list: one read for all of them. */
    default Set<UUID> hiddenAmong(UUID customerId, Collection<UUID> salonIds) {
        return Set.of();
    }
}
