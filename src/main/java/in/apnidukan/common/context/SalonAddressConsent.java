package in.apnidukan.common.context;

import java.util.UUID;

/** Whether a salon's street address may stand where anybody can read it (the auth module knows what its owner agreed to). */
public interface SalonAddressConsent {

    /** Its owner agreed to a version of the partner app's privacy policy that says so. */
    boolean salonAddress(UUID shopId);
}
