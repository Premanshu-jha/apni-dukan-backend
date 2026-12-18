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
     * In the move's own transaction, <b>before</b> the account is signed out everywhere (which forgets its devices):
     * queues the in-app message (the bell, and a push to whatever devices the account has when it goes out), and
     * reads the devices registered now, before the move. Returns the push to those devices, to run once the move is
     * saved (off the request thread); it never goes only to the new phone.
     *
     * @param last4 the last 4 digits of the new phone number
     */
    Runnable moved(UUID userId, String last4);
}
