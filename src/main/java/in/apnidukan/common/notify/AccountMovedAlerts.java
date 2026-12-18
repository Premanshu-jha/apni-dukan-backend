package in.apnidukan.common.notify;

import java.util.UUID;

/**
 * An account moved to a new phone number (account recovery, a phone change, the Clozest team's change): the person is
 * told in the app as well as by SMS and email, whatever those are set to (the coordinator's decision after Imran's
 * re-check 1: an account without a verified email must still hear of it).
 */
public interface AccountMovedAlerts {

    /** Message type and notices key of the alert (in all six languages: notices/*.properties). */
    String TYPE = "ACCOUNT_MOVED";

    /**
     * In the move's own transaction, <b>before</b> the account is signed out everywhere: one message row (Nikhil's F2)
     * that is the bell's message and a push to exactly the devices from before the move: the account's devices now
     * and those pushed off (90 days) or signed out (30 days) since (F1), never only the new phone. Sent by the send
     * job with its retries (a restart after the commit loses nothing), kept by the push services up to 28 days.
     *
     * @param last4      the last 4 digits of the new phone number
     * @param signedInAt when the sign-in moving it began (a phone change); null when no sign-in of the account moves
     *                   it (recovery, the team): every device registered before it gets the message (F1b), and at
     *                   most 20 registered since
     */
    void moved(UUID userId, String last4, java.time.Instant signedInAt);

    /** Message type and notices key of the email-added alert (Nikhil's final round). */
    String EMAIL_ADDED = "EMAIL_ADDED";

    /**
     * An email was added to the account or replaced (verified now): in that transaction, the same durable message as
     * {@link #moved} (one row for exactly the account's devices, as chosen there), "{email} was added to your Clozest
     * account…", so whoever holds the account's other devices hears of it at once (a SIM swap that adds its own
     * email, F4).
     *
     * @param masked     the email as shown, masked ("pr•••@gmail.com")
     * @param signedInAt when the sign-in adding it began; null if unknown (every device counts as before it)
     */
    void emailAdded(UUID userId, String masked, java.time.Instant signedInAt);
}
