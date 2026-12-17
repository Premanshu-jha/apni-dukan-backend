package in.apnidukan.common.context;

import java.util.UUID;

/**
 * Implemented by the auth module, for support deleting an account on a verified request (M13: Google Play's "delete
 * your account without the app"): the same deletion as the person's own in the app (bookings ahead cancelled, every
 * device signed out, the details wiped into the locked copy), without their delete code. A shop they own is closed
 * first by the caller (OwnedShops).
 */
public interface AccountDeletions {

    /**
     * Throws (an ApiException, 409) when the account can't be deleted now: as in the app (a booking about to start,
     * say), or TEAM_MEMBER for someone on the Apni Dukan team (taken off the team first).
     */
    void checkCanDeleteForSupport(UUID userId);

    /**
     * Deletes the account, in the caller's transaction; every device is signed out right after the commit. The shop
     * they owned must be closed already in that transaction (409 SHOP_OWNER otherwise).
     */
    void deleteForSupport(UUID userId);

    /**
     * N1: a code by SMS to the account's own phone, which the person reads out to support (a request made by hand is
     * verified only so). The sign-in codes' limits apply (3 in 10 minutes, 10 a day, per support person's network; the
     * SMS budget). Returns the phone's last two digits, for "we sent a code to the number ending 45".
     */
    String sendSupportCode(UUID userId, String ip);

    /**
     * N1: the code the person read out. Wrong: 400 WRONG_CODE (attempts left), the 5th wrong one 429
     * TOO_MANY_ATTEMPTS (send a new one); 429 TRY_LATER, LOCKED_FOR_TODAY as the login code; expired or used: 400
     * CODE_EXPIRED. A right one works once.
     */
    void verifySupportCode(UUID userId, String code, String ip);
}
