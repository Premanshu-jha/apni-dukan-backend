package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.Language;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore.Outgoing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Sends the tickets' WhatsApp messages (the "Got it" reply, support's replies and their files), queued with the change
 * that made them, every 3 seconds, on one copy of the backend at a time, at most app.whatsapp.messages-per-second
 * (Meta's limit per number is about 20 a second under coexistence). Each number's messages go in the order queued.
 * <ul>
 *   <li>Inside Meta's 24-hour window (the person wrote in the last 24 hours, less 5 minutes' margin): as a normal
 *       message. A file goes as a photo (JPEG/PNG up to 5 MB), a video (MP4 up to 16 MB) or a document (anything
 *       else up to 100 MB) by a signed link the provider fetches at once; bigger, a text instead: "open it in the
 *       app" for someone with an account, a link that works for an hour for a number without one.</li>
 *   <li>Outside it: the approved template (WHATSAPP_TEMPLATE_REPLY: "We replied to CLZ-1043", with a "Show reply"
 *       button) goes once, and this message and everything after it for that number is HELD until they write or
 *       tap; then it all goes, in order. With no template set, it is held all the same (the ticket says so), and
 *       goes if they write again.</li>
 *   <li>A refusal worth retrying (429, 5xx, no answer, Meta's rate codes) is tried again after 30 s, 2, 10, 30 and 60
 *       minutes, then FAILED, which the ticket shows as not delivered, with Try again. Anything else fails at once.
 *       The reply itself is never lost: it stays on the ticket and, for an account, in the app.</li>
 *   <li>An acknowledgement more than 23 hours late (the server was off) is dropped rather than sent out of the
 *       blue.</li>
 * </ul>
 * Each message is claimed for 2 minutes before it is sent, so a copy that dies mid-round leaves it to the next round.
 * Never logs numbers, texts or links.
 */
@Component
public class WhatsAppSendJob {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppSendJob.class);
    static final Duration CLAIM = Duration.ofMinutes(2);
    /** Messages claimed at a time: one, right before it is sent (paced to the per-second limit). */
    static final int PER_CLAIM = 1;
    static final Duration ROUND = Duration.ofMinutes(3);
    /** Messages sent only this long before the window closes (a send takes seconds; Meta's clock may differ). */
    static final Duration MARGIN = Duration.ofMinutes(5);
    static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2),
            Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofMinutes(60));
    /**
     * Claims at most this many times: the 6 tries above, one more after Meta's 131047 (sent again once as the
     * template, its tries kept), and 2 more for a send cut off without an outcome (the copy stopped mid-send). Past it,
     * a message that kept stopping the sender is FAILED (NO_OUTCOME), shown not delivered with Try again, as one Meta
     * kept refusing, not claimed again every 2 minutes for ever. Try again, and a held message going once they write,
     * start its count again.
     */
    public static final int MAX_ATTEMPTS = BACKOFF.size() + 4;
    /** Meta's limits per type, for media sent by link. */
    static final long IMAGE_MAX = 5L * 1024 * 1024;
    static final long VIDEO_MAX = 16L * 1024 * 1024;
    static final long DOCUMENT_MAX = 100L * 1024 * 1024;
    private static final Set<String> IMAGES = Set.of("image/jpeg", "image/png");
    private static final Set<String> VIDEOS = Set.of("video/mp4", "video/3gpp");
    /** How long the link to a file too big for WhatsApp works (the text says "for an hour"). */
    static final Duration LINK_FOR = Duration.ofHours(1);
    /** A file of a kind we don't show (TicketFileService.DOWNLOAD_ONLY): sent only as a document. */
    private static final String DOWNLOAD_ONLY = "application/octet-stream";

    private final WhatsAppStore store;
    private final TicketStore tickets;
    private final WhatsAppProvider provider;
    private final WhatsAppSettings settings;
    private final FileRefs files;
    private final JobLeases leases;
    private final UserDirectory users;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean jobs;

    public WhatsAppSendJob(WhatsAppStore store, TicketStore tickets, WhatsAppProvider provider,
                           WhatsAppSettings settings, FileRefs files, JobLeases leases, UserDirectory users,
                           TransactionOperations transactions, Clock clock,
                           @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.users = users;
        this.store = store;
        this.tickets = tickets;
        this.provider = provider;
        this.settings = settings;
        this.files = files;
        this.leases = leases;
        this.transactions = transactions;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 3_000, initialDelay = 30_000)
    public void scheduled() {
        if (jobs && settings.enabled()) {
            leases.runExclusively("ticket-whatsapp", Duration.ofMinutes(5), this::runOnce);
        }
    }

    /**
     * One round: sends what is due, one message at a time, paced to the per-second limit, until none is due or the
     * round's time is up (tests call it directly). Returns how many went (templates included).
     */
    public int runOnce() {
        if (!settings.enabled()) {
            return 0;
        }
        expireHeld();
        giveUpStuck();
        int sent = 0;
        long started = System.nanoTime();
        long gapNanos = 1_000_000_000L / settings.perSecond();
        while (System.nanoTime() - started < ROUND.toNanos()) {
            Instant now = clock.instant();
            List<Outgoing> due = transactions.execute(s -> store.claimDue(now, CLAIM, PER_CLAIM, MAX_ATTEMPTS));
            if (due == null || due.isEmpty()) {
                break;
            }
            sent += sendAll(due, gapNanos);
        }
        return sent;
    }

    /**
     * Sends every message claimed (paced): one left unsent would wait out its claim before anyone tried it again. A
     * database error on one (checking its recipient, recording its outcome) is logged and the rest still go; that one
     * keeps its claim and is tried again when the claim runs out. If the round stops anyway (an Error), the ones not
     * reached are given back at once.
     */
    int sendAll(List<Outgoing> due, long gapNanos) {
        int sent = 0;
        int next = 0;
        try {
            while (next < due.size()) {
                Outgoing o = due.get(next++);
                long before = System.nanoTime();
                try {
                    if (send(o)) {
                        sent++;
                    }
                } catch (RuntimeException e) {
                    log.error("WhatsApp message couldn't be handled (tried again when its claim runs out): {}",
                            e.getClass().getSimpleName());
                }
                pause(gapNanos - (System.nanoTime() - before));
            }
        } finally {
            if (next < due.size()) {
                store.releaseClaims(due.subList(next, due.size()).stream().map(Outgoing::id).toList());
            }
        }
        return sent;
    }

    /** What waited longer than {@link #HELD_FOR} for them to write is EXPIRED (the ticket's history says so). */
    private void expireHeld() {
        Instant now = clock.instant();
        transactions.executeWithoutResult(s -> {
            for (UUID ticket : new java.util.LinkedHashSet<>(store.expireHeld(now.minus(HELD_FOR)))) {
                tickets.addEvent(ticket, null, "WHATSAPP_EXPIRED", "A WhatsApp reply waited " + HELD_FOR.toDays()
                        + " days for them to write and wasn't sent: reach them another way, or use Try again after "
                        + "they write", now);
            }
        });
    }

    /** How long a reply waits (HELD) for them to answer the template or write. */
    static final Duration HELD_FOR = Duration.ofDays(7);

    private boolean send(Outgoing o) {
        Instant now = clock.instant();
        Ticket ticket = tickets.find(o.ticketId()).orElse(null);
        // A ticket support made by hand: the person never wrote on WhatsApp, so its "Got it" follows the window's
        // rules like a reply (the template first), and may go later than 23 hours (held until they tap Show reply)
        boolean fromEmail = ticket != null && ticket.source() == TicketSource.EMAIL_MANUAL;
        boolean freeForm = o.kind().equals("ACK") && !fromEmail;
        if (freeForm && o.createdAt().isBefore(now.minus(Duration.ofHours(23)))) {
            store.markCancelled(o.id(), "TOO_LATE");
            transactions.executeWithoutResult(s -> tickets.notAcknowledged(o.ticketId()));
            return false;
        }
        String reason = recipientProblem(o, ticket);
        if (reason != null) {
            // The number changed hands, the account went, or they opted out: never to whoever has it now
            store.cancel(o.id(), reason);
            event(o, "WHATSAPP_CANCELLED", "A WhatsApp message wasn't sent: " + (reason.equals("OPTED_OUT")
                    ? "they asked not to get WhatsApp messages" : "that number is no longer theirs to reach"), now);
            return false;
        }
        try {
            if (!freeForm && !windowOpen(o.toPhone(), now)) {
                return outsideWindow(o, now);
            }
            String id = switch (o.kind()) {
                case "FILE" -> sendFile(o);
                default -> provider.sendText(o.toPhone(), o.body());
            };
            if (id == null) {
                return false;
            }
            store.markSent(o.id(), id, clock.instant());
            return true;
        } catch (WhatsAppProvider.ProviderException e) {
            if (e.windowClosed() && !freeForm) {
                return outsideWindow(o, now);   // Meta's clock says the window closed: the template instead
            }
            failed(o, e.retryable(), e.reason(), now);
            return false;
        } catch (RuntimeException e) {   // a link that couldn't be made (storage down): tried again
            failed(o, true, e.getClass().getSimpleName(), now);
            return false;
        }
    }

    /**
     * Why this message may not go to its number now (null: it may): the ticket's number is gone (forgotten, the
     * account deleted), an account's phone is no longer that number (changed, or recovered on another), or the
     * number asked us to stop.
     */
    private String recipientProblem(Outgoing o, Ticket t) {
        if (t == null || t.requesterPhone() == null || !o.toPhone().equals(t.requesterPhone())) {
            return "RECIPIENT_CHANGED";
        }
        if (t.requesterId() != null) {
            UserDirectory.Person p = users.find(List.of(t.requesterId())).get(t.requesterId());
            if (p == null || p.phone() == null || !o.toPhone().equals("91" + p.phone())) {
                return "RECIPIENT_CHANGED";
            }
        }
        return store.optedOut(o.toPhone()) ? "OPTED_OUT" : null;
    }

    /** Sends one file as media, or the text that takes its place; null when there is nothing to send. */
    private String sendFile(Outgoing o) {
        Optional<FileRefs.FileRef> found = files.find(o.fileId());
        if (found.isEmpty()) {
            store.markCancelled(o.id(), "FILE_GONE");   // deleted meanwhile (their account deleted, retention)
            return null;
        }
        FileRefs.FileRef f = found.get();
        String name = f.name() == null || f.name().isBlank() ? "file" : f.name();
        String caption = o.body().isBlank() ? null : o.body();
        String ct = f.contentType();
        long size = f.sizeBytes();
        // A photo over 5 MB or an MP4 over 16 MB is too big to show on WhatsApp; another video (MOV, WebM) or any
        // other file goes as a document (up to 100 MB)
        String type = IMAGES.contains(ct) ? (size <= IMAGE_MAX ? "image" : null)
                : VIDEOS.contains(ct) ? (size <= VIDEO_MAX ? "video" : null)
                : size <= DOCUMENT_MAX ? "document" : null;
        Language language = Language.orEnglish(o.language());
        if (type == null) {
            return tooBig(o, f, name, caption, language);
        }
        // A kind we don't show is only ever linked to download (never opened in a browser)
        String link = DOWNLOAD_ONLY.equals(ct) ? files.downloadLinks(List.of(f.id())).get(f.id()) : files.link(f.id());
        if (link == null) {
            store.markCancelled(o.id(), "FILE_GONE");
            return null;
        }
        return provider.sendMedia(o.toPhone(), type, link, caption, type.equals("document") ? name : null);
    }

    /** A file over WhatsApp's limit: "open it in the app" (an account), or an hour's link (a number without one). */
    private String tooBig(Outgoing o, FileRefs.FileRef f, String name, String caption, Language language) {
        boolean hasApp = tickets.find(o.ticketId()).map(Ticket::requesterId).isPresent();
        String note;
        if (hasApp) {
            note = WhatsAppTexts.fileInApp(name, language);
        } else {
            // Signed now for exactly an hour, as the text says (not a shared link from earlier in the hour)
            String link = files.downloadLinkFor(f.id(), LINK_FOR).orElse(null);
            if (link == null) {
                store.markCancelled(o.id(), "FILE_GONE");
                return null;
            }
            note = WhatsAppTexts.fileLink(name, link, language);
        }
        return provider.sendText(o.toPhone(), caption == null ? note : caption + "\n\n" + note);
    }

    /**
     * Outside the 24-hour window: the template once (unless one is already waiting for an answer), and this message
     * and everything after it for the number held until they write.
     */
    private boolean outsideWindow(Outgoing o, Instant now) {
        long seq = store.seqOf(o.id());
        if (store.hasHeld(o.toPhone())) {
            hold(o, seq, now);   // the template is out already: this waits with the rest
            return false;
        }
        if (settings.replyTemplate().isEmpty()) {
            hold(o, seq, now);
            event(o, "WHATSAPP_HELD", "Outside WhatsApp's 24-hour window and no template is set "
                    + "(WHATSAPP_TEMPLATE_REPLY): it goes when they write again", now);
            if (o.kind().equals("ACK")) {   // a ticket made by hand: nothing reaches them for now
                transactions.executeWithoutResult(s -> tickets.notAcknowledged(o.ticketId()));
            }
            return false;
        }
        String template;
        try {
            template = provider.sendTemplate(o.toPhone(), settings.replyTemplate(),
                    settings.templateLanguage(o.language()), List.of(o.ticketLabel()), settings.showReplyPayload());
        } catch (WhatsAppProvider.ProviderException e) {
            failed(o, e.retryable(), "TEMPLATE_" + e.reason(), now);
            return false;
        }
        store.templateSent(o.id(), template);
        hold(o, seq, now);
        event(o, "WHATSAPP_TEMPLATE", "Outside WhatsApp's 24-hour window: the template went; the reply goes when "
                + "they answer it", now);
        return true;
    }

    /**
     * Holds this message and everything after it for the number, under the number's lock (a message from them takes
     * it to release): if they wrote meanwhile, the window is open again and it is released at once.
     */
    private void hold(Outgoing o, long seq, Instant now) {
        transactions.executeWithoutResult(s -> {
            store.lockPhone(o.toPhone());
            store.holdFrom(o.toPhone(), seq, now);
            if (windowOpen(o.toPhone(), clock.instant())) {
                store.release(o.toPhone(), clock.instant());
            }
        });
    }

    private boolean windowOpen(String phone, Instant now) {
        Instant last = tickets.lastWhatsAppIn(phone);
        return last != null && now.isBefore(last.plus(TicketService.WINDOW).minus(MARGIN));
    }

    private void failed(Outgoing o, boolean retryable, String reason, Instant now) {
        if (retryable && o.attempts() <= BACKOFF.size()) {
            store.retryAt(o.id(), now.plus(BACKOFF.get(o.attempts() - 1)), reason);
            log.warn("WhatsApp message failed (try {}), trying again later: {}", o.attempts(), reason);
            return;
        }
        if (store.markFailed(o.id(), reason)) {
            noteFailed(o.ticketId(), o.kind(), reason, now);
        }
        log.error("WhatsApp message given up after {} tries: {}", o.attempts(), reason);
    }

    /** Not delivered: a "Got it" leaves the ticket not acknowledged, and the ticket's history says so. */
    private void noteFailed(UUID ticketId, String kind, String reason, Instant now) {
        if (kind.equals("ACK")) {
            transactions.executeWithoutResult(s -> tickets.notAcknowledged(ticketId));
        }
        transactions.executeWithoutResult(s -> tickets.addEvent(ticketId, null, "WHATSAPP_FAILED", "Our WhatsApp "
                + (kind.equals("ACK") ? "\"Got it\" reply" : kind.equals("FILE") ? "file" : "reply")
                + " wasn't delivered (" + reason + ")", now));
    }

    /** Messages claimed MAX_ATTEMPTS times without an outcome: FAILED, shown not delivered, with Try again. */
    private void giveUpStuck() {
        Instant now = clock.instant();
        for (WhatsAppStore.GivenUp g : store.giveUpSends(MAX_ATTEMPTS)) {
            noteFailed(g.ticketId(), g.kind(), "NO_OUTCOME", now);
            log.error("WhatsApp message given up after {} claims without an outcome", MAX_ATTEMPTS);
        }
    }

    private void event(Outgoing o, String event, String detail, Instant now) {
        transactions.executeWithoutResult(s -> tickets.addEvent(o.ticketId(), null, event, detail, now));
    }

    private static void pause(long nanos) {
        if (nanos <= 0) {
            return;
        }
        try {
            Thread.sleep(Duration.ofNanos(nanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
