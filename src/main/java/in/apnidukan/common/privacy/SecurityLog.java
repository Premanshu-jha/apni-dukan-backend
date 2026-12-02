package in.apnidukan.common.privacy;

import java.util.Map;
import java.util.UUID;

/**
 * The security log (implemented by the privacy module): one line per thing worth tracing later (a sign-in, a code
 * sent, an account change, a consent, a deletion, a change on the admin website), kept {@link Retention#KEEP} and then
 * erased. The caller's network address and app are read from the request being served, if any.
 */
public interface SecurityLog {

    /** What happened. */
    enum Kind {
        CODE_SENT, SIGNED_IN, ACCOUNT_RECOVERED, PHONE_CHANGED, EMAIL_VERIFIED, NAME_CHANGED, SIGNED_OUT_EVERYWHERE,
        ADMIN_ACCESS, ACCOUNT_DELETED, CONSENT_GIVEN, ADMIN_REQUEST
    }

    /**
     * Writes the line in the caller's transaction if there is one (so it is kept exactly when what it describes
     * commits), else on its own.
     *
     * @param userId who did it; null if nobody is signed in (a code sent to a number)
     * @param detail what to keep with it (strings, numbers, booleans); may be empty
     */
    void record(Kind kind, UUID userId, Map<String, ?> detail);

    /**
     * A phone number as the log keeps it: its last 4 digits only ("******2345"). The log is plain text for a year,
     * also after the account is deleted, so it never holds a whole number, email or name: enough to tell lines apart
     * and to match what the person tells us, nothing that identifies them alone (the full values are in the locked
     * copy when the law needs them).
     */
    static String phone(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }
        String p = phone.strip();
        return p.length() <= 4 ? "****" : "*".repeat(p.length() - 4) + p.substring(p.length() - 4);
    }

    /** An email as the log keeps it: the first letter and the domain ("r***@gmail.com"). */
    static String email(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        String e = email.strip();
        int at = e.indexOf('@');
        return at <= 0 ? "***" : e.charAt(0) + "***" + e.substring(at);
    }
}
