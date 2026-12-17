package in.apnidukan.common.context;

/**
 * Whether salons can pay their subscription on this server (the shops module answers: Razorpay's keys and any of the
 * three plans' Razorpay plans are set), for the salon module too, so neither module depends on the other. Not a switch
 * (nothing to turn on or off by hand): a safety guard, so an unpaid salon is hidden from customers, refused new online
 * bookings, left out of come-back reminders and told it is hidden only where it could have paid.
 */
public interface PaymentsReady {

    boolean ready();
}
