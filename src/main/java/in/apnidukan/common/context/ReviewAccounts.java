package in.apnidukan.common.context;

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
}
