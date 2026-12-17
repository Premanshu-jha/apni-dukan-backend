package in.apnidukan.common.context;

import in.apnidukan.common.error.ApiException;
import org.springframework.http.HttpStatus;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Facts about people, for modules other than sign-in. Implemented by the auth module. Always read from the
 * database (never from the sign-in token, which can be up to 15 minutes old).
 */
public interface UserDirectory {

    /** The account with this phone, if any (support looking a customer up, an invitation's message). 400 if the phone isn't valid. */
    Optional<UUID> findByPhone(String phone);

    /**
     * The phone as accounts store it (10 digits; "+91" and a leading 0 dropped, spaces and dashes ignored). 400
     * INVALID_PHONE if it isn't an Indian mobile number.
     */
    String normalizePhone(String phone);

    /** Name (null if not set) and phone of each person found; unknown ids are left out. */
    Map<UUID, Person> find(Collection<UUID> userIds);

    /**
     * The language each person chose (users.language: "hi", "te", ...), for those who chose one; the others read
     * English. One query for any number of people.
     */
    Map<UUID, String> languages(Collection<UUID> userIds);

    /** The person's chosen language code, or null (English). */
    default String language(UUID userId) {
        return userId == null ? null : languages(List.of(userId)).get(userId);
    }

    /** False once the person deleted their account (or for an unknown id). */
    boolean isActive(UUID userId);

    /**
     * Like isActive, and holds the person's row until the transaction ends, so deleting the account waits for it
     * (and a deletion in progress is waited for first). Must run inside a transaction.
     */
    boolean lockIfActive(UUID userId);

    /**
     * What the person still has to add before booking or registering a shop: "email" (verified) and/or "name", in
     * the order the app asks for them. Empty when the profile is complete.
     */
    List<String> missingProfile(UUID userId);

    /** 403 PROFILE_INCOMPLETE, details.missing listing what to add, unless the profile is complete. */
    default void requireCompleteProfile(UUID userId) {
        List<String> missing = missingProfile(userId);
        if (!missing.isEmpty()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PROFILE_INCOMPLETE",
                    "Verify your email and tell us your name first.", Map.of("missing", missing));
        }
    }

    /** The live account whose verified email this is (any case), if any: a support email's sender. */
    Optional<UUID> findByVerifiedEmail(String email);

    /** The person's verified email, if they have one (a support ticket's replies go there). */
    Optional<String> verifiedEmail(UUID userId);

    /** The support people (ADMIN with the SUPPORT designation, live accounts), oldest first. */
    List<UUID> supportStaff();

    /** True only for the Apni Dukan team (users.admin): field agents, support people and super admins. */
    boolean isAdmin(UUID userId);

    /** What this person may do on the admin website (NONE for an unknown or deleted account). */
    TeamRole teamRole(UUID userId);

    /**
     * N3: a (normalised) phone that only testers or Google's reviewer use: the Play review number, a test phone
     * (OTP test mode), or a test account's. A shop is never handed over to one.
     */
    default boolean testOrReviewPhone(String phone) {
        return false;
    }

    /** N3: a test account (users.test_account, the Play reviewer's included). */
    default boolean isTestAccount(UUID userId) {
        return false;
    }

    record Person(UUID id, String name, String phone) {
    }
}
