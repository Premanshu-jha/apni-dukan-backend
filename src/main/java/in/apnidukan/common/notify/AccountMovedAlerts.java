package in.apnidukan.common.notify;

import java.util.UUID;

/**
 * An account moved to a new phone number (account recovery, a phone change, the Clozest team's change): the person is
 * told in the app as well as by SMS and email, whatever those are set to (the coordinator's decision after Imran's
 * re-check 1: an account without a verified email must still hear of it).
 */
public interface AccountMovedAlerts {

    /** Message type and notices key of the alert (English only for now: NoticeTextsTest's WAITING_FOR_TRANSLATION). */
    String TYPE = "ACCOUNT_MOVED";

    /**
     * In the move's own transaction, <b>before</b> the account is signed out everywhere: one message row (Nikhil's F2)
     * that is the bell's message and a push to exactly the devices from before the move: the account's devices now
     * and those trimmed off or signed out in the last 30 days (F1), never only the new phone. Sent by the send job
     * with its retries (a restart after the commit loses nothing), kept by the push services up to 28 days.
     *
     * @param last4 the last 4 digits of the new phone number
     */
    void moved(UUID userId, String last4);
}
