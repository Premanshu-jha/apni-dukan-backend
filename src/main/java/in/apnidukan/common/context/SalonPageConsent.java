package in.apnidukan.common.context;

import java.util.UUID;

/** What more of a salon may stand on its web page, where anybody can read it (the auth module knows what its owner agreed to). */
public interface SalonPageConsent {

    /**
     * Its owner agreed to a version of the partner app's privacy policy that names its address, closed days, level, brand and
     * praise. Its free times don't wait for this.
     */
    boolean wholeSalonPage(UUID shopId);
}
