package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.util.UUID;

/**
 * Tickets that came by WhatsApp. A message to our number made one until the round of December 2026; they stay in the
 * database and are answered as before, and what that number writes still goes into them. This makes one as it was made
 * then, its "Got it" waiting to be sent.
 */
public final class WhatsAppTickets {

    private WhatsAppTickets() {
    }

    /** @param account whose number it is, or null: a guest, shown with their WhatsApp name */
    public static void open(TicketStore store, WhatsAppStore whatsapp, TicketAssigner assigner,
                            TransactionOperations transactions, UUID account, Language accountLanguage,
                            TicketService.WhatsAppIn m, Instant now) {
        transactions.executeWithoutResult(status -> {
            assigner.lock();
            UUID to = assigner.next(account);
            Ticket t = store.insert(TicketSource.WHATSAPP, MessageText.subjectFrom(m.text(), TicketService.SUBJECT_MAX),
                    account, null, account == null ? m.name() : null, m.phone(), to, true, now);
            store.addWhatsAppMessage(t.id(), "IN", account, m.text(), m.id(), now);
            store.addEvent(t.id(), null, "CREATED", "By WhatsApp", now);
            store.addEvent(t.id(), null, to == null ? "UNASSIGNED" : "ASSIGNED", "Given to support", now);
            Language language = account == null ? WhatsAppTexts.fromScript(m.text()) : accountLanguage;
            whatsapp.queue(t.id(), null, m.phone(), "ACK", WhatsAppTexts.ack(t.label(), m.text(), language), null,
                    language.code(), t.label(), "PENDING", now);
            store.whatsAppIn(t.id(), m.phone(), m.at());
        });
    }
}
