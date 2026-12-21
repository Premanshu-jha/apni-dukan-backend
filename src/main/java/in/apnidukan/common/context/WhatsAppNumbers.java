package in.apnidukan.common.context;

import java.util.Collection;

/**
 * What the helpdesk module keeps about a WhatsApp number from MSG91's webhook: the newest STOP or START it sent
 * (whatsapp_words) and Meta's user id learned for it (whatsapp_user_ids). The salon module tells it when a number is
 * gone (support's "delete number", a salon closed, the 12-month retention), the helpdesk module's own account deletion
 * clears its account's number. The opt-out list itself stays: a STOP is the person's own choice.
 */
public interface WhatsAppNumbers {

    /** Forgets this 10-digit number's words and user ids. In the caller's transaction. */
    void forget(String phone);

    /** As {@link #forget}, for each of these numbers no salon holds any more (no walk-in row anywhere). */
    void forgetIfHeldNowhere(Collection<String> phones);

    /**
     * Up to {@code limit} user ids and words (a day old or more) of numbers no salon holds: the retention job's safety
     * net behind the deletes above. Returns how many went.
     */
    int forgetOrphans(int limit);
}
