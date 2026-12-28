package in.apnidukan.helpdesk.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A ticket's row (tickets, V46).
 * @param number         shown as CLZ-1001 ({@link #label})
 * @param requesterId    their account, when known; null for an email from an unknown address
 * @param requesterEmail where replies go; null once they deleted their account
 * @param requesterName  an unknown sender's display name from the email (null for an account: its name is current)
 * @param assigneeId     the support person handling it; null = Unassigned
 * @param senderVerified false when the first email's From couldn't be proven (it may be forged)
 * @param requesterPhone the WhatsApp number (wa_id: country code and number, digits) they wrote from; null for a ticket
 *                       nobody wrote on from WhatsApp, and once they deleted their account
 * @param notAcknowledged the "we've got it" was skipped, cancelled or not delivered
 * @param phoneConfirmed  a ticket made by hand (EMAIL_MANUAL): support confirmed the phone typed in is the
 *                        sender's own (then linked to its account and answered on WhatsApp); false for every other
 * @param reopenedAt      when it was last opened again after a resolve (null: never); its "Due by" counts from here
 * @param pro             it came from someone of a salon on Pro when it was made (priority support)
 * @param callbackAt      a "Call me back" (the owner of a Pro salon): when they asked; null for any other ticket
 * @param callbackDoneAt  when support marked it called (or it was resolved); null while it waits
 * @param callbackDueAt   by when to call: the next 10 AM India time after it was asked; null for other tickets
 * @param topic          the quick choice last tapped in the support chat; null for none
 * @param tellMe         "Tell me when one opens": it waits for a salon near her, not for us, once we answered ({@link #noDay})
 */
public record Ticket(UUID id, long number, TicketSource source, TicketStatus status, String subject,
                     UUID requesterId, String requesterEmail, String requesterName, UUID assigneeId,
                     Instant createdAt, Instant lastMessageAt, Instant resolvedAt, long version,
                     boolean senderVerified, String requesterPhone,
                     boolean notAcknowledged, boolean phoneConfirmed, Instant reopenedAt, boolean pro,
                     Instant callbackAt, Instant callbackDoneAt, Instant callbackDueAt, SupportTopic topic,
                     boolean tellMe) {

    /** Without a topic. */
    public Ticket(UUID id, long number, TicketSource source, TicketStatus status, String subject,
                  UUID requesterId, String requesterEmail, String requesterName, UUID assigneeId,
                  Instant createdAt, Instant lastMessageAt, Instant resolvedAt, long version,
                  boolean senderVerified, String requesterPhone,
                  boolean notAcknowledged, boolean phoneConfirmed, Instant reopenedAt, boolean pro,
                  Instant callbackAt, Instant callbackDoneAt, Instant callbackDueAt) {
        this(id, number, source, status, subject, requesterId, requesterEmail, requesterName, assigneeId, createdAt,
                lastMessageAt, resolvedAt, version, senderVerified, requesterPhone, notAcknowledged, phoneConfirmed,
                reopenedAt, pro, callbackAt, callbackDoneAt, callbackDueAt, null, false);
    }

    /** The prefix of every ticket number, in the apps and in email subjects. */
    public static final String PREFIX = "CLZ-";

    /** A call-back not called yet. */
    public boolean callbackWaiting() {
        return callbackAt != null && callbackDoneAt == null;
    }

    /** When the grievance promise counts from: the last reopen (a new complaint then), else when it came in. */
    public Instant dueFrom() {
        return reopenedAt != null ? reopenedAt : createdAt;
    }

    /**
     * No day to be done by: "Tell me when one opens", answered. Nobody knows when a salon opens near her, so it is never late; it stays
     * open on its own list until we have told her. While she waits for our answer it has its day as any ticket.
     */
    public boolean noDay() {
        return tellMe && status == TicketStatus.WAITING;
    }

    /** The same ticket, tagged as from a Pro salon. */
    public Ticket withPro() {
        return new Ticket(id, number, source, status, subject, requesterId, requesterEmail, requesterName, assigneeId,
                createdAt, lastMessageAt, resolvedAt, version, senderVerified, requesterPhone, notAcknowledged,
                phoneConfirmed, reopenedAt, true, callbackAt, callbackDoneAt, callbackDueAt, topic, tellMe);
    }

    public String label() {
        return label(number);
    }

    public static String label(long number) {
        return PREFIX + number;
    }
}
