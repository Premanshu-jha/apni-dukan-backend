package in.apnidukan.common.privacy;

import java.time.Instant;
import java.util.Map;

/**
 * The locked copy (implemented by the privacy module): personal data taken out of use is handed here before it is
 * wiped, kept encrypted for {@link Retention#KEEP} and then erased. Nothing in the apps reads it back; only a lawful
 * request does, outside the app (docs/tools/vault_read.py).
 */
public interface PrivacyVault {

    /** Whose data it is (WHATSAPP: a WhatsApp number with no account, by its sender key). */
    enum Subject { USER, SHOP, LEAD, WHATSAPP }

    /**
     * Keeps {@code data} (turned into JSON; values may be strings, numbers, booleans, lists and maps) in the caller's
     * transaction, so it is kept exactly when the wipe it comes with commits. An empty map keeps nothing.
     *
     * @param reason why it was taken out of use, e.g. ACCOUNT_DELETED (and ACCOUNT_DELETED_PLACES, _RATINGS, _HELPDESK),
     *               SHOP_CLOSED, LEAD_FORGOTTEN_ASKED, LEAD_FORGOTTEN_INACTIVE, WHATSAPP_FORGOTTEN_ASKED
     */
    void keep(Subject subject, String subjectId, String reason, Map<String, ?> data, Instant now);

    /**
     * A mark by which the same value is known again and nothing else: a keyed hash (HMAC-SHA256, hex) under the vault's key. A number can't be
     * read or worked out from it without that key. Another {@code purpose} gives another mark. A new vault key: no old mark fits any more.
     */
    String mark(String purpose, String value);
}
