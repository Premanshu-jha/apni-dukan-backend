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
}
