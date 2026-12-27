package in.apnidukan.common.context;

import java.util.UUID;

/** Whether a salon's number may stand on its page for everybody (the auth module knows what its owner agreed to). */
public interface PublicNumberConsent {

    /** The owner it has now agreed to a version of the partner app's privacy policy that says every customer sees the number. */
    boolean numberShown(UUID shopId);
}
