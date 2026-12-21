package in.apnidukan.helpdesk.service;

import in.apnidukan.common.privacy.PrivacyVault;
import java.util.LinkedHashMap;
import java.util.Map;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.helpdesk.repo.SupportChatStore;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Someone deleted their account: their tickets stay (support's history) but forget the address and name they gave
 * (also on tickets they emailed from their verified address), the emails waiting to go to them are cancelled, and
 * no email to them keeps its address or text. The same for WhatsApp: the number on their tickets (and on the tickets
 * that number wrote before it was matched to the account) is forgotten, the WhatsApp messages waiting to go to them are
 * cancelled and none keeps its number or text, and what their number sent that isn't handled yet is dropped. The
 * photos, videos and PDFs they sent with tickets are deleted ("removed" shows in their place).
 */
@Component
public class HelpdeskAccountDeletion implements AccountDeletionListener {

    private final TicketStore store;
    private final SupportChatStore chat;
    private final UserDirectory users;
    private final FileRefs files;
    private final PrivacyVault vault;
    private final WhatsAppStore whatsapp;
    private final WhatsAppSettings whatsappSettings;

    /** MSG91's STOP/START words and Meta's user ids of the account's number. */
    private final in.apnidukan.helpdesk.repo.Msg91EventStore msg91;

    public HelpdeskAccountDeletion(TicketStore store, UserDirectory users, FileRefs files, PrivacyVault vault,
                                   WhatsAppStore whatsapp, WhatsAppSettings whatsappSettings,
                                   SupportChatStore chat, in.apnidukan.helpdesk.repo.Msg91EventStore msg91) {
        this.msg91 = msg91;
        this.chat = chat;
        this.whatsapp = whatsapp;
        this.whatsappSettings = whatsappSettings;
        this.vault = vault;
        this.store = store;
        this.users = users;
        this.files = files;
    }

    /** Called before the account's email and phone are wiped, so the tickets they wrote from them are found too. */
    @Override
    public void accountDeleted(UUID userId, Instant now) {
        // What they are writing right now (support chat, My requests, Need help) is saved first, and forgotten with the
        // rest; one that comes later finds the account gone
        store.lockPerson(userId);
        chat.forgetRead(userId);
        UserDirectory.Person person = users.find(List.of(userId)).get(userId);
        String wa = person == null || person.phone() == null ? null : "91" + person.phone();
        if (wa != null) {
            whatsapp.dropPendingFrom(whatsappSettings.senderKey(wa), now);
            whatsapp.clearOptOut(wa);
            msg91.forgetPhone(person.phone());   // MSG91's STOP/START words and Meta's user id of the number
        }
        List<UUID> theirs = store.forgetRequester(userId, users.verifiedEmail(userId).orElse(null), wa, now,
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
