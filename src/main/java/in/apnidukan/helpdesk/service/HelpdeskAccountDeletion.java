package in.apnidukan.helpdesk.service;

import in.apnidukan.common.privacy.PrivacyVault;
import java.util.LinkedHashMap;
import java.util.Map;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.helpdesk.repo.TicketStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Someone deleted their account: their tickets stay (support's history) but forget the address and name they gave
 * (also on tickets they emailed from their verified address), the emails waiting to go to them are cancelled, and
 * no email to them keeps its address or text. The photos, videos and PDFs they sent with tickets are deleted ("removed"
 * shows in their place).
 */
@Component
public class HelpdeskAccountDeletion implements AccountDeletionListener {

    private final TicketStore store;
    private final UserDirectory users;
    private final FileRefs files;
    private final PrivacyVault vault;

    public HelpdeskAccountDeletion(TicketStore store, UserDirectory users, FileRefs files, PrivacyVault vault) {
        this.vault = vault;
        this.store = store;
        this.users = users;
        this.files = files;
    }

    /** Called before the account's email is wiped, so the tickets they emailed from it are found too. */
    @Override
    public void accountDeleted(UUID userId, Instant now) {
        List<UUID> theirs = store.forgetRequester(userId, users.verifiedEmail(userId).orElse(null), now,
                (tickets, emails) -> {
                    Map<String, Object> data = new LinkedHashMap<>();
                    if (!tickets.isEmpty()) {
                        data.put("tickets", tickets);
                    }
                    if (!emails.isEmpty()) {
                        data.put("emails", emails);
                    }
                    // The locked copy (a year, then erased: DPDP rule 8(3)); empty: nothing kept
                    vault.keep(PrivacyVault.Subject.USER, userId.toString(), "ACCOUNT_DELETED_HELPDESK", data, now);
                });
        // What they sent anywhere, and what came in on their tickets (also emailed unproven, or before the account)
        Set<UUID> sent = new LinkedHashSet<>(store.filesSentBy(userId));
        sent.addAll(store.incomingFiles(theirs));
        for (UUID fileId : sent) {
            files.release(fileId);   // the row now; the bytes kept a year out of reach, then deleted
            store.fileRemoved(fileId, now);
        }
    }
}
