package in.apnidukan.helpdesk.service;

import in.apnidukan.helpdesk.domain.TicketSource;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;

/**
 * Tickets that came by email. An email to support made one until the round of December 2026; they stay in the database,
 * are answered as before, and a reply to our email about one still goes into it. This makes one as it was made then.
 */
public final class EmailTickets {

    private EmailTickets() {
    }

    /** Its id. {@code proven}: Cloudflare had checked the sender's address. */
    public static String open(TicketService tickets, TicketAssigner assigner, TransactionOperations transactions,
                              String from, String name, String subject, String text, boolean proven, Instant now) {
        return transactions.execute(status -> {
            assigner.lock();
            return tickets.open(TicketSource.EMAIL, subject, null, from, name, text, 0, null, proven, null, now).id()
                    .toString();
        });
    }
}
