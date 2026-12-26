package in.apnidukan.common.context;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * The one list of pictures nobody may see any more (salon_card_locks; super admins see it under "Locked" and end a lock). The salon module
 * keeps it; the helpdesk adds files people sent to our support.
 */
public interface PictureLocks {

    /**
     * Locks a file of a ticket away: no link to it for anybody, nothing deletes it, and the super admins get an email. In the caller's
     * transaction. False: there is no such file any more.
     */
    boolean lockTicketFile(UUID fileId, long ticketNumber, UUID by);

    /** Those of these files that are locked away now. */
    Set<UUID> locked(Collection<UUID> fileIds);
}
