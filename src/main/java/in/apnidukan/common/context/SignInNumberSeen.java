package in.apnidukan.common.context;

import java.util.UUID;

/**
 * Whether customers see the number a person signs in with: he owns a salon whose number for customers is that one (the salon module
 * knows). When it changes, everybody sees the new one at once, so whoever changes it tells him.
 */
public interface SignInNumberSeen {

    /** His salon's page shows customers the number he signs in with, whatever it is changed to. False for anybody without a salon. */
    boolean byCustomers(UUID userId);

    /**
     * He signs in with another number from now on. In the change's own transaction, once it is written: if customers see it, he gets one
     * message that says so. Never without the change, and a change never without it.
     * @return whether customers see it, for the email about the change
     */
    boolean changed(UUID userId);
}
