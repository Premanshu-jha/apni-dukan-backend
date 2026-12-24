package in.apnidukan.common.context;

import java.util.UUID;

/** Whether a person may be shown salons' ads (the auth module knows what they agreed to). */
public interface AdsConsent {

    /** They agreed to a version of the customer app's privacy policy that says how ads are chosen. */
    boolean given(UUID userId);
}
