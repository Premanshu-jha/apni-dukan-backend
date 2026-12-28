package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.PictureLocks;
import in.apnidukan.common.context.ProfileFacts;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.SupportVisits;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.notify.Language;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.privacy.PrivacyVault;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.helpdesk.domain.SupportTopic;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketEvent;
import in.apnidukan.helpdesk.domain.TicketMessage;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.domain.TicketStatus;
import in.apnidukan.helpdesk.repo.SupportChatStore;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Support tickets: made from "Need help" in the apps, from an email to the support address (the Email Worker posts it
 * to /api/v1/helpdesk/inbound), from a WhatsApp message to the support number, or by support by hand ("New ticket by
 * hand": a complaint by phone, letter, in person, or an email that didn't arrive as a ticket); answered on the admin
 * website by the support person who has it (or any super admin). An app question's and an emailed ticket's
 * acknowledgement and every reply to them are emailed (queued in the same transaction, sent by TicketEmailJob), with
 * the ticket number in the subject, so the person's reply by email comes back into the same ticket; a WhatsApp
 * ticket's go on WhatsApp; a ticket made by hand is answered on WhatsApp (a confirmed phone), in the app (an account),
 * or by support by hand.
 *
 * <p>Who sees what: a support person only the tickets assigned to them (others answer 404); a super admin all of
 * them, Unassigned too, and the counts per person. Field agents and everyone else: 404, as for any page that isn't
 * theirs.
 */
@Service
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);
    /** A list page. */
    static final int PAGE = 50;
    /** "My requests" in the apps: how many. */
    static final int MINE = 30;
    /** Messages one person may add from the apps in an hour. */
    static final int APP_MESSAGES_PER_HOUR = 20;
    /** How a person whose account was deleted is shown. */
    static final String DELETED = "Deleted account";
    /** A message from the app. */
    static final int MESSAGE_MIN = 10;
    /** An email on an account's ticket from an address the account gave up (verified by someone else since). */
    static final String SOMEONE_ELSE = "Someone else (from an email address they no longer use)";
    static final int MESSAGE_MAX = 5000;
    /** A support person's reply. */
    static final int REPLY_MAX = 5000;
    /** Photos, videos and PDFs one message may carry. */
    static final int MAX_FILES = 5;
    /** A ticket's files are deleted this long after it was resolved (its words stay). */
    static final Duration FILES_KEPT = Duration.ofDays(182);
    static final int SUBJECT_MAX = 100;
    /** Opening a ticket again within this long isn't logged again as a profile view. */
    static final Duration VIEW_LOGGED_FOR = Duration.ofMinutes(30);
    /** The apps' "add to my open request" picker: every open request of theirs, up to this many (newest first). */
    static final int OPEN_MAX = 100;
    /** A request resolved longer ago than this can't be added to from the app: a new one instead (409 TICKET_CLOSED). */
    static final Duration CLOSED_AFTER = Duration.ofDays(7);
    /** How often one ticket may be opened again from the app in a day (429 TOO_MANY_REOPENS). */
    static final int REOPENS_PER_DAY = 3;
    /** How much of the newest message the admin list shows under a ticket. */
    static final int PREVIEW = 140;
    /** The app screen a message was written from: a key ("bookings", "salon/day", "bookings/:id"), never words. */
    private static final java.util.regex.Pattern ABOUT = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9/:_.-]{0,59}");

    private final Notifications notifications;
    private final FileRefs files;
    private final TicketStore store;
    private final TicketAssigner assigner;
    private final UserDirectory users;
    private final List<ProfileFacts> facts;
    private final Clock clock;
    private final int newPerHour;
    private final int emailTicketsPerDay;
    private final Set<String> ownAddresses;
    private final WhatsAppStore whatsapp;
    private final WhatsAppSettings whatsappSettings;
    private final ShopMemberships memberships;
    private final PrivacyVault vault;
    /** The salon module's walk-in side, told of STOP and START. */
    private final List<in.apnidukan.common.context.WhatsAppReplies> replies;
    /** Whether a salon is on Pro (the salon module's plans): its people's tickets are tagged Pro when made. */
    private final List<in.apnidukan.common.context.ProSalons> proSalons;
    /** The visits people name in the support chat. */
    private final SupportVisits visits;
    private final SupportChatStore chats;
    private final EmailLimitAlert emailLimits;
    private final PictureLocks locks;

    public TicketService(TicketStore store, TicketAssigner assigner, UserDirectory users, List<ProfileFacts> facts,
                         Notifications notifications, FileRefs files,
                         Clock clock, @Value("${app.helpdesk.new-per-hour}") int newPerHour,
                         WhatsAppStore whatsapp,
                         WhatsAppSettings whatsappSettings, ShopMemberships memberships, PrivacyVault vault,
                         List<in.apnidukan.common.context.WhatsAppReplies> replies,
                         List<in.apnidukan.common.context.ProSalons> proSalons, SupportVisits visits,
                         SupportChatStore chats,
                         @Value("${app.helpdesk.email-tickets-per-day}") int emailTicketsPerDay,
                         @Value("${app.helpdesk.own-addresses}") List<String> ownAddresses, EmailLimitAlert emailLimits,
                         PictureLocks locks) {
        this.emailLimits = emailLimits;
        this.locks = locks;
        if (emailTicketsPerDay < 0) {
            throw new IllegalStateException("app.helpdesk.email-tickets-per-day must be 0 (off) or more");
        }
        this.emailTicketsPerDay = emailTicketsPerDay;
        this.ownAddresses = ownAddresses.stream().map(a -> a.strip().toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.visits = visits;
        this.chats = chats;
        this.vault = vault;
        this.replies = List.copyOf(replies);
        this.proSalons = List.copyOf(proSalons);
        this.whatsapp = whatsapp;
        this.whatsappSettings = whatsappSettings;
        this.memberships = memberships;
        if (newPerHour < 1) {
            throw new IllegalStateException("app.helpdesk.new-per-hour must be at least 1");
        }
        this.store = store;
        this.assigner = assigner;
        this.users = users;
        this.facts = facts;
        this.notifications = notifications;
        this.files = files;
        this.clock = clock;
        this.newPerHour = newPerHour;
    }

    // ---------- from the apps ----------

    /**
     * "Need help" in the customer or partner app: a new ticket from this person, sent to their verified email.
     * 403 PROFILE_INCOMPLETE (details.missing) until their email is verified and their name given; 400
     * VALIDATION_FAILED (message 10 to 5,000 characters, subject at most 100); 429 TOO_MANY_TICKETS after
     * app.helpdesk.new-per-hour new tickets in an hour.
     * @param subject optional; the message's first words when blank
     */
    public Created ask(UUID userId, TicketSource source, String subject, String message, List<UUID> fileIds) {
        return ask(userId, source, subject, message, fileIds, null);
    }

    /** As above, with the app screen it was written from ({@code about}: a key such as "bookings", or null). */
    @Transactional
    public Created ask(UUID userId, TicketSource source, String subject, String message, List<UUID> fileIds,
                       String about) {
        if (source != TicketSource.CUSTOMER && source != TicketSource.PARTNER) {
            throw ApiException.badRequest("VALIDATION_FAILED", "app must be CUSTOMER or PARTNER");
        }
        List<UUID> sent = checkFiles(fileIds);
        String screen = about(about);
        String text = MessageText.clean("message", message, MESSAGE_MIN, MESSAGE_MAX);
        String typed = subject == null ? "" : MessageText.line("subject", subject, 0, SUBJECT_MAX);
        // A subject of one letter (or none) says nothing: the message's first words instead
        String title = typed.length() < 2 ? MessageText.subjectFrom(text, SUBJECT_MAX) : typed;
        users.requireCompleteProfile(userId);
        String email = users.verifiedEmail(userId).orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN,
                "PROFILE_INCOMPLETE", "Verify your email first.", Map.of("missing", List.of("email"))));
        assigner.lock();
        store.lockPerson(userId);
        // Asked of the database again, not of the profile read before it waited: deleted meanwhile
        if (!users.lockIfActive(userId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first.");
        }
        Instant now = clock.instant();   // after the locks, as every message's
        // The answer to their send was lost and they sent it again (its files are on a question of theirs already)
        Optional<Ticket> same = sameQuestion(userId, text, sent, now);
        if (same.isPresent()) {
            return new Created(same.get().id(), same.get().label(), email);
        }
        if (store.openedSince(userId, email, now.minus(Duration.ofHours(1))) >= newPerHour) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_TICKETS",
                    "You've sent several requests in the last hour. We'll answer those first; add anything more by "
                            + "replying to our email.");
        }
        Ticket t = open(source, title, userId, email, null, text, 0, null, true, screen, now);
        if (screen != null) {
            store.aboutApp(t.id(), userId, source.name());   // the screen is in this app
        }
        attach(t, userId, sent);
        return new Created(t.id(), t.label(), email);
    }

    // ---------- from the support inbox ----------

    /**
     * An email to the support address. A reply to one of our emails, its CLZ number in the subject, its
     * sender proven (by Cloudflare) and the ticket's own account by its verified email, or, on a ticket with no account,
     * its address, goes into that ticket and opens it again if it was resolved. A person's other email makes a ticket of its own and gets
     * one automatic reply ({@link #openByEmail}). An auto-reply, a bounce, a list, our own email and
     * the same email a second time make none and get no answer: they are in the support Gmail. Its files kept from the
     * email ({@code fileIds}, stored by InboundMail beforehand) go with its message; when nothing is saved they are
     * deleted after a day as unsent.
     */
    @Transactional
    public Received receive(InboundEmail e, List<Emailed> fileIds) {
        if (e.automated()) {
            log.info("Support email ignored: automated");
            return Received.IGNORED;
        }
        if (store.hasEmail(e.messageId())) {
            return Received.DUPLICATE;
        }
        Instant now = clock.instant();
        if (!joins(e)) {
            return openByEmail(e, now);
        }
        assigner.lock();
        if (store.hasEmail(e.messageId())) {
            return Received.DUPLICATE;   // the same email delivered twice at once: the other one saved it first
        }
        if (floods(e.fromAddress(), now)) {
            log.warn("Support email dropped: over {} an hour from one sender", EMAILS_PER_SENDER_HOUR);
            return Received.IGNORED;   // still in the support Gmail
        }
        Ticket t = store.lockByNumber(e.ticketNumber()).orElse(null);
        if (t == null || !fromRequester(t, e.fromAddress())) {
            return Received.IGNORED;   // their account was deleted, or its email changed, meanwhile
        }
        if (!incoming(t, t.requesterId(), e.text(), e.attachments(), e.messageId(), true, now)) {
            return Received.DUPLICATE;
        }
        attachEmailed(t, fileIds);
        if (t.status() == TicketStatus.RESOLVED) {
            acknowledgeReturn(store.find(t.id()).orElse(t), "EMAIL", e.text(), true, now);
        }
        return Received.ADDED;
    }

    /**
     * A new email of somebody who would hear nothing: a ticket, given to someone, and one automatic reply with its number, in that
     * transaction; so one reply for each ticket. With a proven sender (Cloudflare's DMARC result, never what the email says of itself) it has a
     * copy of what they wrote, and the ticket is their account's, if there is one. Else only the number goes there, and the ticket stays "Not
     * acknowledged" with the text to copy, until our team has sent it. Its files stay in the support Gmail; the ticket says how many.
     * <p>Not for what InboundEmail.answerable leaves out, our own addresses, or an unproven reply to a ticket of ours (else two robots could go
     * on for ever). Limits, over a day: {@value #PROVEN_A_DAY} from one address, {@value #UNPROVEN_A_DAY} when it isn't proven, and
     * app.helpdesk.email-tickets-per-day from everybody proven, {@value #UNPROVEN_FROM_ALL_A_DAY} from all the others together (the super
     * admins hear once a day when one of the two is reached). Counted under the helpdesk lock, so emails that arrive together can't pass them; past
     * them an email stays in the support Gmail only.
     */
    private Received openByEmail(InboundEmail e, Instant now) {
        if (!e.answerable() || ownAddresses.contains(e.fromAddress()) || couldJoin(e) || pastEmailLimits(e, now)) {
            log.info("Support email makes no ticket: it stays in the support inbox");
            return Received.IGNORED;   // looked at before the lock too: a flood ends here
        }
        assigner.lock();
        if (store.hasEmail(e.messageId())) {
            return Received.DUPLICATE;
        }
        if (pastEmailLimits(e, now)) {
            return Received.IGNORED;
        }
        UUID account = !e.senderVerified() ? null : users.findByVerifiedEmail(e.fromAddress()).orElse(null);
        if (account != null) {
            store.lockPerson(account);
            if (!users.lockIfActive(account)) {
                account = null;   // deleted meanwhile
            }
        }
        String subject = e.subject().length() < 2 ? MessageText.subjectFrom(e.text(), SUBJECT_MAX) : e.subject();
        Ticket t = made(TicketSource.EMAIL, subject, account, e.fromAddress(), e.fromName().isBlank() ? null : e.fromName(), e.text(),
                e.attachments(), e.messageId(), e.senderVerified(), null, now);
        Language language = emailLanguage(t);
        store.queueEmail(t.id(), e.fromAddress(), TicketEmails.ackSubject(t, TicketEmails.usable(language)), TicketEmails.autoBody(t,
                t.dueFrom().plus(Duration.ofDays(DUE_DAYS)), e.senderVerified() ? e.text() : null, language), true, now);
        if (!e.senderVerified()) {
            store.notAcknowledged(t.id());
            store.addEvent(t.id(), null, "ACK_BY_HAND", "Their address isn't proven, so our automatic reply has the number only: ask them within "
                    + "24 hours whether they wrote to us (the text is below), if this looks like a real person. The copy of what they wrote goes "
                    + "only once they said yes", now);
        }
        return Received.CREATED;
    }

    private boolean pastEmailLimits(InboundEmail e, Instant now) {
        Instant since = now.minus(Duration.ofDays(1));
        if (store.byEmailSince(e.fromAddress(), since) >= (e.senderVerified() ? PROVEN_A_DAY : UNPROVEN_A_DAY)) {
            return true;
        }
        // Anybody can invent addresses: those that aren't proven have a small limit of their own, and take nobody else's place
        int most = e.senderVerified() ? emailTicketsPerDay : Math.min(emailTicketsPerDay, UNPROVEN_FROM_ALL_A_DAY);
        if (store.byEmailSince(since, e.senderVerified()) < most) {
            return false;
        }
        if (most > 0) {
            emailLimits.reached(e.senderVerified(), most);
        }
        return true;
    }

    /** Tickets one address can make by email in a day, each with one automatic reply. */
    static final int PROVEN_A_DAY = 5;
    static final int UNPROVEN_A_DAY = 2;
    /** And all addresses that aren't proven together. */
    static final int UNPROVEN_FROM_ALL_A_DAY = 50;

    /**
     * Whether this email is a reply that goes into a ticket (see {@link #receive}); the files of any other are never stored: they stay in the
     * support Gmail.
     */
    @Transactional(readOnly = true)
    public boolean joins(InboundEmail e) {
        return e.senderVerified() && couldJoin(e);
    }

    /**
     * The same from its headers alone (a big email: the worker posts those first), before its sender can be proven: it
     * names a ticket and says it is from that ticket's person. Only then is the whole email read, and proven or not.
     */
    @Transactional(readOnly = true)
    public boolean couldJoin(InboundEmail e) {
        if (e.automated() || e.ticketNumber() == null) {
            return false;
        }
        return store.findByNumber(e.ticketNumber()).filter(t -> fromRequester(t, e.fromAddress())).isPresent();
    }

    /**
     * Whether this sender's emails are past {@value #EMAILS_PER_SENDER_HOUR} in the last hour: the rest are dropped
     * (kept in the support Gmail), their files never even stored. A person writes a few; a flood is a robot or a loop.
     */
    @Transactional(readOnly = true)
    public boolean floods(String fromAddress) {
        return floods(fromAddress, clock.instant());
    }

    private boolean floods(String fromAddress, Instant now) {
        return store.emailsFromSince(fromAddress, now.minus(Duration.ofHours(1))) >= EMAILS_PER_SENDER_HOUR;
    }

    /** Emails one sender may add to their tickets in an hour. */
    static final int EMAILS_PER_SENDER_HOUR = 30;

    /** Whether this email (by InboundEmail.messageId) was saved already: its files needn't even be stored. */
    @Transactional(readOnly = true)
    public boolean hasEmail(String messageId) {
        return store.hasEmail(messageId);
    }

    /**
     * An email's files go with its message (the ticket's newest): ticket files stored from that email (no uploader,
     * not sent yet). One deleted meanwhile is left out: the email is never refused for a file.
     */
    private void attachEmailed(Ticket t, List<Emailed> emailed) {
        if (emailed == null || emailed.isEmpty()) {
            return;
        }
        TicketMessage message = store.lastMessage(t.id()).orElseThrow();
        // A reply quoting our earlier email sends its pasted photos (and a signature banner) again: kept once
        Set<String> had = new HashSet<>(store.fileFingerprints(t.id()));
        int position = 0;
        for (Emailed e : emailed.stream().limit(InboundMail.MAX_FILES).toList()) {
            Optional<FileRefs.FileRef> f = files.find(e.fileId()).filter(x -> "TICKET_FILE".equals(x.purpose())
                    && x.shopId() == null && x.uploadedBy() == null);
            if (f.isEmpty() || had.contains(e.sha256()) || store.fileSent(e.fileId()) || !files.tryKeep(e.fileId())) {
                continue;   // a copy is deleted after a day as unsent
            }
            if (store.addFile(e.fileId(), message.id(), t.id(), position, f.get().contentType(), f.get().sizeBytes(),
                    f.get().name(), e.sha256())) {
                had.add(e.sha256());
                position++;
            }
        }
    }

    /**
     * A file kept from a support email, to go with its message.
     * @param sha256 of the file as it came in the email (before a photo was cleaned): the same photo again is one
     */
    public record Emailed(UUID fileId, String sha256) {
    }

    /**
     * Whether this is the address of the person who asked: their account's verified email as it is now (one they gave
     * up is never them), or, on a ticket with no account, its address. Anyone can write any From: an email counts only
     * when it is proven too ({@link #joins}).
     */
    private boolean fromRequester(Ticket t, String from) {
        if (t.requesterId() != null) {
            return users.findByVerifiedEmail(from).filter(t.requesterId()::equals).isPresent();
        }
        return t.requesterEmail() != null && t.requesterEmail().equalsIgnoreCase(from);
    }

    /** A new ticket with its first message, given to someone, its acknowledgement queued. Holds the assigner's locks. */
    Ticket open(TicketSource source, String subject, UUID requesterId, String email, String name, String text,
                        int attachments, String messageId, boolean verified, String about, Instant now) {
        Ticket t = made(source, subject, requesterId, email, name, text, attachments, messageId, verified, about, now);
        if (email == null) {
            toldInTheApp(t, now);   // the support chat of someone without a verified email
        } else {
            // A From we couldn't prove may be someone else's address: their own words are never quoted back to it
            Language language = emailLanguage(t);
            store.queueEmail(t.id(), email, TicketEmails.ackSubject(t, language),
                    TicketEmails.ackBody(t, requesterName(t), verified ? text : null, language), now);
        }
        return t;
    }

    /**
     * "Tell me when one opens" in the app's own words: the app has answered it ("We'll write to you here when a salon opens near you"), so no
     * email promises a day.
     */
    Ticket openAnswered(String subject, UUID requesterId, String email, String text, String about, Instant now) {
        Ticket t = made(TicketSource.CUSTOMER, subject, requesterId, email, null, text, 0, null, true, about, now);
        store.addEvent(t.id(), null, "ACK_IN_APP", "Told in the app: we write to them there when a salon opens near them", now);
        return t;
    }

    /** The ticket with its first message, given to someone; nobody is told anything yet. */
    private Ticket made(TicketSource source, String subject, UUID requesterId, String email, String name, String text, int attachments,
                        String messageId, boolean verified, String about, Instant now) {
        UUID to = assigner.next(requesterId);
        Ticket t = tagged(store.insert(source, subject, requesterId, email, name, to, verified, now));
        store.addMessage(t.id(), "IN", requesterId, text, attachments, messageId, verified, about, now);
        store.addEvent(t.id(), null, "CREATED", switch (source) {
            case EMAIL -> "By email";
            case CUSTOMER -> "From the customer app";
            case PARTNER -> "From the partner app";
            case WHATSAPP -> "By WhatsApp";
            case EMAIL_MANUAL -> "Made by hand";
        }, now);
        store.addEvent(t.id(), null, to == null ? "UNASSIGNED" : "ASSIGNED",
                to == null ? "Nobody is in support yet" : "Given to " + name(to), now);
        return t;
    }

    /** Acknowledged where they wrote: the app showed it was received, with the number and the resolve-by day. */
    private void toldInTheApp(Ticket t, Instant now) {
        store.addEvent(t.id(), null, "ACK_IN_APP", "Told in the app we have it (due by "
                + shownTime(t.dueFrom().plus(Duration.ofDays(DUE_DAYS))) + ")", now);
    }

    /**
     * A support chat message on one of their tickets, its row locked: added as any message of theirs. A resolved ticket
     * opens again, a new complaint from now: by email as for "My requests" when they have a verified one, else the
     * app's own answer is the acknowledgement. A message on an open ticket sends no copy: it is a chat.
     */
    void addFromChat(Ticket t, UUID userId, String text, String screen, Instant now) {
        incoming(t, userId, text, 0, null, true, screen, now);
        if (t.status() == TicketStatus.RESOLVED) {
            Ticket again = store.find(t.id()).orElse(t);
            if (emailTo(again) != null) {
                acknowledgeReturn(again, "APP", text, true, now);
            } else {
                toldInTheApp(again, now);
            }
        }
    }

    /**
     * The person wrote again: the message is added, the ticket is waiting on us again (reopened if resolved), and
     * goes to someone if nobody who may hold it has it. False when this email was saved already.
     */
    private boolean incoming(Ticket t, UUID authorId, String text, int attachments, String messageId, boolean verified,
                             Instant now) {
        return incoming(t, authorId, text, attachments, messageId, verified, null, now);
    }

    /** As above, with the app screen it was written from ({@code about}, or null). */
    private boolean incoming(Ticket t, UUID authorId, String text, int attachments, String messageId, boolean verified,
                             String about, Instant now) {
        if (store.addMessage(t.id(), "IN", authorId, text, attachments, messageId, verified, about, now).isEmpty()) {
            return false;
        }
        cameBack(t, now);
        return true;
    }

    /**
     * After the person's new message is saved: the ticket waits on us again (reopened if resolved) and goes to
     * someone if nobody who may hold it has it.
     */
    private void cameBack(Ticket t, Instant now) {
        UUID assignee = t.assigneeId();
        // Coming back to someone no longer in support, or away: it goes to whoever is here with fewest. Assigning
        // needs the helpdesk lock (held by every caller but addToMine, which takes it when it saw this coming; if the
        // person went away just now and the lock is busy, StrandedTicketJob moves it within minutes)
        if (!assigner.mayReceive(assignee) && assigner.tryLockAssigning()) {
            assignee = assigner.next(t.requesterId());
            if (!Objects.equals(assignee, t.assigneeId())) {
                store.addEvent(t.id(), null, assignee == null ? "UNASSIGNED" : "ASSIGNED",
                        assignee == null ? "Nobody is in support" : "Given to " + name(assignee), now);
            }
        }
        if (t.noDay()) {
            store.reopened(t.id(), now);   // she wrote on it again after our answer: the days to answer that count from here
        }
        if (t.status() == TicketStatus.RESOLVED) {
            // A new complaint now: its days to resolve count from here (the event keeps each round's due day: provable later)
            store.addEvent(t.id(), null, "REOPENED", "They wrote again (due by "
                    + shownTime(now.plus(Duration.ofDays(DUE_DAYS))) + ")", now);
            store.reopened(t.id(), now);
            if (t.resolvedAt() != null && t.resolvedAt().isBefore(now.minus(CLOSED_AFTER))) {
                store.addEvent(t.id(), null, "LATE_RETURN", "Came back after "
                        + Duration.between(t.resolvedAt(), now).toDays()
                        + " days: check whether it's a new problem (move it to a new ticket if so)", now);
            }
        }
        store.update(t.id(), TicketStatus.OPEN, assignee, now, null, now);
    }

    // ---------- by hand (a complaint by phone, letter, in person, or an email that didn't arrive as one) ----------

    /** The longest text support can type or paste (the request stays under the 64 KB limit in any script). */
    static final int EMAIL_TEXT_MAX = 10_000;
    /** The longest email address (RFC 5321). */
    static final int EMAIL_MAX = 254;
    static final int NAME_MAX = 100;

    /** How far back "When it came in" may be: an older complaint isn't made a ticket late. */
    static final Duration ARRIVED_WITHIN = Duration.ofDays(7);
    /** How far ahead of the server's clock "When it came in" may be (a browser clock a little fast): read as now. */
    static final Duration ARRIVED_SKEW = Duration.ofMinutes(5);
    /** The same email added to a ticket again within this long (a double tap, a retry) is added once. */
    static final Duration ADD_AGAIN_WITHIN = Duration.ofMinutes(10);

    /**
     * "New ticket by hand" on the admin website, extra to the automatic email tickets: support makes a numbered ticket
     * (EMAIL_MANUAL) for a complaint that came by phone, by letter, in person, or by an email that didn't arrive as a
     * ticket (pasted in). Their name, what they said and when it came in are required, and at least one of their
     * email address and a phone (an Indian mobile): a phone alone is fine for a call or a letter.
     * <ul>
     *   <li>A phone typed in may not be the person's own (copied from an email, said on a call), so by default
     *       ({@code phoneConfirmed} false) the ticket is never linked to an account by it (no requester, nothing in
     *       anyone's app) and nothing goes to it on WhatsApp: the reply is BY_HAND (support calls them, or emails
     *       them when an address was given), until a WhatsApp message from that number names the ticket's CLZ number
     *       (only then does it join this ticket, if the number has no account, and replies go there; by the number
     *       alone it never joins). With "I've confirmed this is the sender's own
     *       number" ({@code phoneConfirmed} true) a live account's phone links the ticket to it (the ticket screen
     *       says "matched by the phone number only") and the acknowledgement goes on WhatsApp.</li>
     *   <li>The address is never used to find an account (anyone can type any From).</li>
     *   <li>It is given to the support person who makes it; their own account's phone (confirmed): 400 OWN_TICKET.</li>
     *   <li>{@code arrivedAt} (when it came in: not in the future, at most {@link #ARRIVED_WITHIN} back) is the ticket's
     *       created_at and
     *       its first message's time: the 24-hour acknowledgement and the "Due by" day count from it.</li>
     *   <li>The acknowledgement: on WhatsApp only to a confirmed phone that can get one (WhatsApp on, not opted out,
     *       an account's still its phone), by the template first when the 24-hour window is closed, never quoting what
     *       they said; otherwise none is sent, the ticket shows "Not acknowledged" with a text to copy, until support says
     *       they sent it ({@link #acknowledged}).</li>
     *   <li>Files (uploaded by support with POST /files/ticket, at most {@value #MAX_FILES}) go with its message.</li>
     *   <li>The same form sent twice ({@code requestId}, the same fields) is one ticket: the first one is returned
     *       (created false). The same request id with edited fields: 409 REQUEST_REUSED.</li>
     * </ul>
     * 400 VALIDATION_FAILED naming the field (email, phone, name, subject, message, arrivedAt, fileIds; email when
     * neither an address nor a phone was given); the files'
     * refusals as for a reply (FILE_NOT_FOUND, FILE_ALREADY_SENT).
     */
    @Transactional
    public FromEmail fromEmail(UUID adminId, UUID requestId, String email, String phone, boolean phoneConfirmed,
                               String senderName, String subject, String message, Instant arrivedAt,
                               List<UUID> fileIds) {
        requireHandles(adminId);
        if (requestId == null) {
            throw invalid("requestId", "required");
        }
        List<UUID> sent = checkFiles(fileIds);
        String mobile = mobile(phone);
        // An address, or a phone alone (a call or a letter): at least one of the two
        if ((email == null || email.isBlank()) && mobile == null) {
            throw invalid("email", "type their email address or their mobile number (at least one)");
        }
        String address = email == null || email.isBlank() ? null : emailAddress(email);
        String who = MessageText.line("name", senderName, 1, NAME_MAX);
        String text = MessageText.clean("message", message, 2, EMAIL_TEXT_MAX);
        String typed = subject == null ? "" : MessageText.line("subject", subject, 0, SUBJECT_MAX);
        String title = typed.length() < 2 ? MessageText.subjectFrom(text, SUBJECT_MAX) : typed;
        Instant now = clock.instant();
        Instant arrived = arrivedAt(arrivedAt, now);
        boolean confirmed = mobile != null && phoneConfirmed;
        String hash = fingerprint(address, mobile, confirmed, who, typed, text, arrivedAt, sent);
        assigner.lock();   // one at a time with every other new ticket (who gets it), and the same form sent twice
        Optional<Ticket> made = store.findByRequest(requestId);
        if (made.isPresent()) {
            return new FromEmail(false, again(adminId, made.get(), hash));
        }
        UUID account = confirmed ? users.findByPhone(mobile).filter(users::isActive).orElse(null) : null;
        if (adminId.equals(account)) {
            // Their own question goes to someone else, who then holds it: a support person couldn't open it after
            throw ApiException.badRequest("OWN_TICKET", "That phone number is your own account's: ask someone else in "
                    + "support to make this ticket.");
        }
        UUID to = assigner.mayHold(adminId) ? adminId : assigner.next(account);
        Optional<Ticket> inserted = store.insertFromEmail(title, account, address, who,
                mobile == null ? null : "91" + mobile, confirmed, to, requestId, hash, arrived, now);
        if (inserted.isEmpty()) {
            // Made by the same form in another tab at this very moment
            return new FromEmail(false, again(adminId, store.findByRequest(requestId).orElseThrow(), hash));
        }
        Ticket t = tagged(inserted.get());
        // Written as the account's own only when the phone is confirmed theirs (then they see it in My requests)
        store.addMessage(t.id(), "IN", account, text, 0, null, true, arrived);
        attach(t, adminId, sent);
        store.addEvent(t.id(), adminId, "CREATED", "Made by hand (it came in " + shownTime(arrived)
                + "), entered by " + name(adminId) + (mobile == null ? "" : confirmed
                ? " (phone confirmed as the sender's own)" : " (phone not confirmed: not linked, nothing sent to it)"),
                now);
        store.addEvent(t.id(), null, to == null ? "UNASSIGNED" : "ASSIGNED",
                to == null ? "Nobody is in support yet" : "Given to " + name(to), now);
        String wa = confirmed ? whatsAppNumber(t) : null;
        if (wa != null) {
            Language language = whatsAppLanguage(account, text);
            // Never their words nor anything typed in: only the number and how to add more
            whatsapp.queue(t.id(), null, wa, "ACK", WhatsAppTexts.ack(t.label(), "", language), null,
                    language.code(), t.label(), "PENDING", now);
        } else {
            store.notAcknowledged(t.id());
            store.addEvent(t.id(), null, "ACK_BY_HAND", account != null
                    ? "No WhatsApp to acknowledge it on: send them the acknowledgement, with a copy of what they told us, within 24 hours of when it "
                    + "came in"
                    : "Nothing is sent to them from here: send the acknowledgement by email, with a copy of what they told us, within 24 hours "
                    + "of when it came in", now);
        }
        return new FromEmail(true, get(adminId, t.id()));
    }

    /** The ticket this form made already, as the ticket screen shows it; 409 REQUEST_REUSED when fields were edited. */
    private Detail again(UUID adminId, Ticket t, String hash) {
        String first = store.requestHash(t.id()).orElse(hash);
        // (compared in constant time, as for any digest)
        if (!java.security.MessageDigest.isEqual(first.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                hash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.CONFLICT, "REQUEST_REUSED", "This form already made ticket "
                    + t.label() + " with different details. Open " + t.label() + " to check it, or start a new form "
                    + "for another complaint.");
        }
        return get(adminId, t.id());
    }

    /**
     * "When it came in": required, not in the future (a few minutes ahead read as now: a browser clock a little
     * fast), at most {@link #ARRIVED_WITHIN} back; 400 VALIDATION_FAILED (arrivedAt) otherwise.
     */
    static Instant arrivedAt(Instant typed, Instant now) {
        if (typed == null) {
            throw invalid("arrivedAt", "type when it came in (the date and time of the call, letter or email)");
        }
        if (typed.isAfter(now.plus(ARRIVED_SKEW))) {
            throw invalid("arrivedAt", "that's in the future: type when it came in");
        }
        if (typed.isBefore(now.minus(ARRIVED_WITHIN))) {
            throw invalid("arrivedAt", "that's more than 7 days ago: answer them directly instead");
        }
        return typed.isAfter(now) ? now : typed;
    }

    /** What one "Create ticket" sent, as SHA-256 hex (the same request id with edited fields is told apart by it). */
    static String fingerprint(String address, String mobile, boolean confirmed, String name, String subject,
                              String text, Instant arrivedAt, List<UUID> fileIds) {
        StringBuilder b = new StringBuilder();
        for (Object part : List.of(String.valueOf(address), String.valueOf(mobile), confirmed, name, subject, text,
                arrivedAt.getEpochSecond() / 60, fileIds.stream().map(UUID::toString).sorted().toList())) {
            String v = String.valueOf(part);
            b.append(v.length()).append(':').append(v).append('|');
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always there", e);
        }
    }

    /** A time as the ticket history shows it, in India's time ("11 Dec 2026, 10:42"). */
    private static String shownTime(Instant at) {
        return java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH)
                .withZone(INDIA).format(at);
    }

    /** India's time zone: dates support and the person read. */
    static final java.time.ZoneId INDIA = java.time.ZoneId.of("Asia/Kolkata");

    /**
     * @param created false when this form (its requestId) had made the ticket already
     * @param ticket  the ticket, as the ticket screen shows it
     */
    public record FromEmail(boolean created, Detail ticket) {
    }

    /**
     * "Add to CLZ-1042 as their message": an email about an existing ticket (it names the ticket's number) is added to
     * it instead of making a new ticket. Written as their incoming message (the ticket waits on us again, opened
     * again if resolved) only when {@code email} is the address on the ticket (any case), marked "pasted by support,
     * sender not proven" (no author, sender_verified false: never in their app, as the intake treats an unproven
     * sender); otherwise it is kept as
     * support's internal note (NOTE: never shown in their app nor sent anywhere), saying which address it came from.
     * The same email added again within {@link #ADD_AGAIN_WITHIN} (a double tap, a retry) is added once. 404 when it
     * isn't theirs to see; 409 NOT_YOURS as for a reply; 400 VALIDATION_FAILED (email, message, arrivedAt); the files'
     * refusals as for a reply.
     */
    @Transactional
    public Detail addEmail(UUID adminId, UUID ticketId, String email, String message, Instant arrivedAt,
                           List<UUID> fileIds) {
        TeamRole role = requireHandles(adminId);
        List<UUID> sent = checkFiles(fileIds);
        String address = emailAddress(email);
        String text = MessageText.clean("message", message, 2, EMAIL_TEXT_MAX);
        Instant now = clock.instant();
        Instant arrived = arrivedAt(arrivedAt, now);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        boolean theirs = t.requesterEmail() != null && t.requesterEmail().equalsIgnoreCase(address);
        // From the ticket's own address: theirs to answer, but pasted by support from an inbox, so never proven (as the
        // email intake treats an unproven sender: no author, sender not proven, never in their app)
        String body = theirs ? PASTED + "\n\n" + text : "Email from " + address + " (not the address on this ticket), arrived "
                + shownTime(arrived) + ":\n\n" + text;
        if (body.length() > NOTE_MAX) {
            body = body.substring(0, NOTE_MAX - 1) + "…";
        }
        if (store.saidSince(t.id(), body, now.minus(ADD_AGAIN_WITHIN))) {
            return get(adminId, ticketId);
        }
        if (theirs) {
            store.addMessage(t.id(), "IN", null, body, 0, null, false, now);
            attach(t, adminId, sent);
            store.addEvent(t.id(), adminId, "EMAIL_ADDED", "Their email (arrived " + shownTime(arrived)
                    + ") pasted by " + name(adminId) + ": sender not proven", now);
            cameBack(t, now);
        } else {
            store.addMessage(t.id(), "NOTE", adminId, body, 0, null, true, now);
            attach(t, adminId, sent);
            store.addEvent(t.id(), adminId, "NOTE_ADDED", "An email from another address kept as a note by "
                    + name(adminId), now);
            store.update(t.id(), t.status(), t.assigneeId(), t.lastMessageAt(), t.resolvedAt(), now);
        }
        return get(adminId, ticketId);
    }

    /** The first line of an email support pasted from the ticket's own address (its sender isn't proven). */
    static final String PASTED = "(Pasted by support from an email: sender not proven)";

    /** The longest internal note (the email's text and the line saying where it came from). */
    static final int NOTE_MAX = EMAIL_TEXT_MAX + 400;

    /**
     * "I've sent the acknowledgement": support sent the 24-hour acknowledgement themselves (by email or a call: the
     * ticket screen gives the text to copy), so the ticket is no longer "Not acknowledged". A reply kept on the
     * ticket (BY_HAND) never clears it by itself. Nothing to do when it is acknowledged already. 404 / 409 NOT_YOURS
     * as for a reply.
     */
    @Transactional
    public Detail acknowledged(UUID adminId, UUID ticketId) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        if (t.notAcknowledged()) {
            Instant now = clock.instant();
            store.acknowledged(t.id());
            store.addEvent(t.id(), adminId, "ACK_SENT_BY_HAND", "Acknowledgement sent by " + name(adminId), now);
            store.update(t.id(), t.status(), t.assigneeId(), t.lastMessageAt(), t.resolvedAt(), now);
        }
        return get(adminId, ticketId);
    }

    /**
     * A file somebody sent that nobody may see any more (the written procedure for serious photos): no link to it for us or for them, and
     * nothing deletes it, neither the end of the ticket nor of the account. For them it is gone. Again: nothing changes. Whoever may open the
     * ticket; 404 for a file that isn't in it; 409 FILE_REMOVED.
     */
    @Transactional
    public Detail lockFile(UUID adminId, UUID ticketId, UUID fileId) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        if (store.sentWith(fileId).filter(s -> s.ticketId().equals(ticketId)).isEmpty()) {
            throw ApiException.notFound("File");
        }
        if (locks.locked(Set.of(fileId)).isEmpty()) {
            Instant now = clock.instant();
            if (!locks.lockTicketFile(fileId, t.number(), adminId)) {
                throw new ApiException(HttpStatus.CONFLICT, "FILE_REMOVED", "This file was removed before.");
            }
            store.fileRemoved(fileId, now);
            store.addEvent(t.id(), adminId, "FILE_LOCKED", null, now);
        }
        return get(adminId, ticketId);
    }

    /** An email address as typed (trimmed, lower case); 400 VALIDATION_FAILED (email) unless it looks like one. */
    static String emailAddress(String typed) {
        String e = typed == null ? "" : typed.strip().toLowerCase(Locale.ROOT);
        int at = e.indexOf('@');
        boolean ok = !e.isEmpty() && e.length() <= EMAIL_MAX && at > 0 && at == e.lastIndexOf('@')
                && e.indexOf('.', at + 2) > 0 && !e.endsWith(".") && e.chars().allMatch(c -> c > ' ' && c < 127
                && c != '<' && c != '>' && c != ',' && c != ';' && c != '"' && c != '(' && c != ')');
        if (!ok) {
            throw invalid("email", "type their email address, like name@gmail.com");
        }
        return e;
    }

    /** An Indian mobile as accounts keep it (10 digits), or null when none was typed; 400 VALIDATION_FAILED (phone). */
    private String mobile(String typed) {
        if (typed == null || typed.isBlank()) {
            return null;
        }
        try {
            return users.normalizePhone(typed);
        } catch (ApiException e) {
            throw invalid("phone", "type an Indian mobile number (10 digits), or leave it empty");
        }
    }

    private static ApiException invalid(String field, String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, problem));
    }

    // ---------- from WhatsApp ----------

    /**
     * A WhatsApp message to the support number (handled by WhatsAppInbox after the webhook answered). Ignored: the
     * same message a second time (DUPLICATE); past {@value #WHATSAPP_PER_SENDER_HOUR} an hour from one number, an
     * event dropped meanwhile (its account deleted), and "STOP" (IGNORED; STOP
     * records that the number doesn't want WhatsApp messages from us). Otherwise:
     * <ul>
     *   <li><b>It never makes a ticket</b>: people write to support in the apps. It only joins one that came by WhatsApp
     *       from this number (from when WhatsApp made tickets), or one made by hand with this number confirmed as
     *       theirs: the one a "CLZ-1043" in the words names (opened again if resolved), else the one still open or
     *       waiting, or resolved within {@link #REOPEN_WITHIN} (it opens again). The sender is matched to a live
     *       account by the number alone (an Indian mobile's 10 digits), so it never joins an app or email ticket.
     *       With none to join it is IGNORED.</li>
     *   <li>Its files ({@code fileIds}, stored by WhatsAppInbox beforehand, outside this transaction) go with it.</li>
     *   <li>Replies held for this number (a template went outside the 24-hour window) are sent now.</li>
     * </ul>
     * @param inboxId the inbox event it came as: only made into a ticket while that event is still waiting (null in
     *                tests that call this directly)
     */
    @Transactional
    public Received receiveWhatsApp(WhatsAppIn m, List<Emailed> fileIds, String inboxId) {
        if (store.hasWhatsApp(m.id())) {
            return Received.DUPLICATE;
        }
        Instant now = clock.instant();
        Instant at = m.at().isAfter(now) ? now : m.at();
        assigner.lock();
        // Locked after the helpdesk locks (an account's deletion takes them in the same order): an account deleted
        // meanwhile dropped this event, and nothing is made of it
        if (inboxId != null && !whatsapp.lockPending(inboxId)) {
            return Received.IGNORED;
        }
        if (store.hasWhatsApp(m.id())) {
            return Received.DUPLICATE;   // the same message handled twice at once: the other one saved it first
        }
        whatsapp.connected();   // a message came through: the number is linked
        UUID account = accountOf(m.phone());
        // STOP and START before the hourly limit (P10): a number past it still stops (or starts) at once
        if (isStop(m.text())) {
            whatsapp.optOut(m.phone(), null, now);
            int cancelled = whatsapp.cancelFor(m.phone(), "OPTED_OUT");
            store.lockLatestOfPhone(account, m.phone()).ifPresent(t -> store.addEvent(t.id(), null,
                    "WHATSAPP_OPTED_OUT", "They wrote STOP: no more WhatsApp messages to them"
                            + (cancelled > 0 ? " (" + cancelled + " waiting cancelled)" : ""), now));
            // One list for every salon too: its walk-in messages stop and its birthdays go (M4)
            String mobile = tenDigits(m.phone());
            if (mobile != null) {
                replies.forEach(r -> r.stopped(mobile, now, true));
            }
            return Received.IGNORED;
        }
        if (isStart(m.text())) {
            // START: the number asked for WhatsApp again (every salon's earlier yes counts again); never a ticket
            if (whatsapp.optedOut(m.phone())) {
                whatsapp.clearOptOut(m.phone());
                store.lockLatestOfPhone(account, m.phone()).ifPresent(t -> store.addEvent(t.id(), null,
                        "WHATSAPP_OPTED_IN", "They wrote START: WhatsApp messages to them again", now));
                String mobile = tenDigits(m.phone());
                if (mobile != null) {
                    replies.forEach(r -> r.started(mobile, now));
                }
            }
            return Received.IGNORED;
        }
        if (overLimit(m.phone(), now)) {
            log.warn("WhatsApp message dropped: over {} an hour from one number", WHATSAPP_PER_SENDER_HOUR);
            return Received.IGNORED;
        }
        String text = m.text().length() <= MESSAGE_MAX ? m.text() : m.text().substring(0, MESSAGE_MAX - 1) + "…";
        Ticket t = whatsAppTicket(account, m.phone(), text, now).orElse(null);
        if (t == null) {
            log.info("A WhatsApp message joins no ticket: ignored");
            return Received.IGNORED;
        }
        if (store.addWhatsAppMessage(t.id(), "IN", account, text, m.id(), now).isEmpty()) {
            return Received.DUPLICATE;
        }
        cameBack(t, now);
        if (t.status() == TicketStatus.RESOLVED) {
            acknowledgeReturn(store.find(t.id()).orElse(t), "WHATSAPP", text, true, now);
        }
        store.whatsAppIn(t.id(), m.phone(), at);
        attachEmailed(t, fileIds);
        whatsapp.lockPhone(m.phone());   // after the job's hold, never in the middle of it
        int released = whatsapp.release(m.phone(), now);
        if (released > 0) {
            store.addEvent(t.id(), null, "WHATSAPP_RELEASED", released + " held WhatsApp message"
                    + (released == 1 ? "" : "s") + " sent now (they wrote again)", now);
        }
        return Received.ADDED;
    }

    /** The ticket a WhatsApp message from this number goes into (see receiveWhatsApp), its row locked. */
    private Optional<Ticket> whatsAppTicket(UUID account, String phone, String text, Instant now) {
        Long number = text.toLowerCase(Locale.ROOT).contains("clz") ? ticketNumber(text) : null;
        return (number == null ? Optional.<Ticket>empty()
                : store.lockByNumber(number).filter(x -> theirs(x, account, phone)))
                .or(() -> store.lockActiveOf(account, phone, now.minus(REOPEN_WITHIN)));
    }

    /** Whether a message from this number would join a ticket: if not, its file needn't even be downloaded. */
    @Transactional
    public boolean joinsWhatsApp(String phone, String text) {
        return whatsAppTicket(accountOf(phone), phone, text, clock.instant()).isPresent();
    }

    /** A resolved WhatsApp ticket they write on again within this long opens again. */
    static final Duration REOPEN_WITHIN = Duration.ofDays(7);

    /** WhatsApp messages one number may add in an hour. */
    static final int WHATSAPP_PER_SENDER_HOUR = 30;

    /** What people write to stop WhatsApp messages from us, in the apps' languages (the whole message). */
    static final Set<String> STOP_WORDS = Set.of("stop", "रोकें", "रोको", "बंद करो", "ఆపు", "ఆపండి", "थांबवा",
            "थांबा", "நிறுத்து", "நிறுத்துங்கள்", "ನಿಲ್ಲಿಸಿ", "ನಿಲ್ಲಿಸು", "unsubscribe",
            "स्टॉप", "స్టాప్", "ஸ்டாப்", "ಸ್ಟಾಪ್"); // "stop" typed in each script (स्टॉप: Hindi and Marathi), as START

    /**
     * What people write to get WhatsApp messages from us again, in the same six languages as STOP (Deepak 9/10; the
     * whole message). Checked by Lakshmi: the everyday words, in the same two forms as STOP (familiar and polite), and
     * "start" typed in each script.
     */
    static final Set<String> START_WORDS = Set.of("start",
            "शुरू", "शुरू करें", "शुरू करो", "चालू करो", "चालू करें", "चालू", "स्टार्ट", // Hindi (स्टार्ट: Marathi too)
            "ప్రారంభించు", "ప్రారంభించండి", "మొదలు పెట్టు", "మొదలు పెట్టండి",
            "మొదలుపెట్టు", "మొదలుపెట్టండి", "స్టార్ట్", "స్టార్ట్ చేయండి",   // Telugu
            "सुरू करा", "सुरू", "चालू करा", "पुन्हा सुरू करा",   // Marathi
            "தொடங்கு", "தொடங்குங்கள்", "ஆரம்பி", "ஆரம்பியுங்கள்", "ஸ்டார்ட்",   // Tamil
            "ಪ್ರಾರಂಭಿಸಿ", "ಶುರು ಮಾಡಿ", "ಶುರು ಮಾಡು", "ಶುರು", "ಸ್ಟಾರ್ಟ್");   // Kannada

    /** START in any of the six languages (as STOP: any case, a full stop after it). */
    static boolean isStart(String text) {
        String t = text == null ? "" : text.strip().replaceAll("[.!।]+$", "").strip().toLowerCase(Locale.ROOT);
        return START_WORDS.contains(t);
    }

    /** The 10-digit Indian mobile of a WhatsApp number (91 and the 10 digits), or null (M6: one format). */
    static String tenDigits(String waNumber) {
        String d = waNumber == null ? "" : waNumber.replaceAll("[^0-9]", "");
        if (d.length() == 12 && d.startsWith("91")) {
            d = d.substring(2);
        }
        return d.matches("[6-9][0-9]{9}") ? d : null;
    }

    static boolean isStop(String text) {
        String t = text == null ? "" : text.strip().replaceAll("[.!।]+$", "").strip().toLowerCase(Locale.ROOT);
        return STOP_WORDS.contains(t);
    }

    /** Whether this number is past {@value #WHATSAPP_PER_SENDER_HOUR} messages in the last hour (checked before media). */
    @Transactional(readOnly = true)
    public boolean overLimit(String phone) {
        return overLimit(phone, clock.instant());
    }

    private boolean overLimit(String phone, Instant now) {
        return store.whatsAppFromSince(phone, now.minus(Duration.ofHours(1))) >= WHATSAPP_PER_SENDER_HOUR;
    }

    /** Whether this WhatsApp message (by Meta's id) is on a ticket already: its files needn't even be downloaded. */
    @Transactional(readOnly = true)
    public boolean hasWhatsApp(String messageId) {
        return store.hasWhatsApp(messageId);
    }

    /**
     * A WhatsApp message.
     * @param phone      the sender's wa_id (country code and number, digits)
     * @param name       their WhatsApp profile name (they chose it; not proven), or null
     * @param id         Meta's message id (wamid)
     * @param at         when they sent it (Meta's timestamp)
     * @param text       their words (a file's caption, notes about files not kept); may be empty
     */
    public record WhatsAppIn(String phone, String name, String id, Instant at, String text) {
    }

    /**
     * They tapped "Show reply" on the template we sent outside the 24-hour window: what was held for them goes now.
     * The tap opens the window (it is a message from them) but isn't written on any ticket.
     */
    @Transactional
    public int whatsAppTapped(String phone, Instant at) {
        Instant now = clock.instant();
        Instant when = at.isAfter(now) ? now : at;
        // The window counts from their newest message: written on their latest WhatsApp ticket from that number
        store.lockLatestOfPhone(accountOf(phone), phone).ifPresent(t -> store.whatsAppIn(t.id(), phone, when));
        whatsapp.lockPhone(phone);
        return whatsapp.release(phone, now);
    }

    /**
     * A message the owner typed in the WhatsApp Business app on the phone (an echo, under coexistence, when the
     * provider forwards them): recorded as the owner's reply ("Owner, from the WhatsApp Business app") on the ticket
     * that came by WhatsApp from that number, still open or waiting (which then waits on them), or resolved within
     * {@link #REOPEN_WITHIN} (it stays resolved). A sticker, voice note or photo without words is recorded as such and
     * changes nothing. Not recorded: our own API message coming back, one seen already, and a chat with no such
     * ticket (most chats on the support phone aren't tickets). Returns whether it was recorded.
     */
    @Transactional
    public boolean whatsAppEcho(String toPhone, String messageId, String text, String type) {
        if (store.hasWhatsApp(messageId) || whatsapp.sentByUs(messageId)) {
            return false;
        }
        Instant now = clock.instant();
        Ticket t = store.lockEchoTarget(toPhone, now.minus(REOPEN_WITHIN)).orElse(null);
        if (t == null) {
            return false;
        }
        boolean words = text != null && !text.isBlank();
        String what = switch (type == null ? "" : type) {
            case "image" -> "A photo";
            case "video" -> "A video";
            case "audio" -> "A voice message";
            case "sticker" -> "A sticker";
            case "document" -> "A document";
            default -> "A message";
        };
        String body = words ? (text.length() <= REPLY_MAX ? text : text.substring(0, REPLY_MAX - 1) + "…")
                : "[" + what + " sent from the WhatsApp Business app]";
        if (store.addWhatsAppMessage(t.id(), "OUT", null, body, messageId, now).isEmpty()) {
            return false;
        }
        if (words && t.status() != TicketStatus.RESOLVED) {
            store.update(t.id(), TicketStatus.WAITING, t.assigneeId(), now, null, now);
            store.addEvent(t.id(), null, "REPLIED", "By the owner, from the WhatsApp Business app", now);
            notifyReplied(t, false, now);
        }
        return true;
    }

    /**
     * Meta's status callback for a message we sent: delivered and read are recorded; failed marks it not delivered
     * (the ticket shows it, with Try again). A reply refused because the 24-hour window had closed meanwhile (131047)
     * is sent again once, as the template; a second time it stays not delivered. Returns false when the id isn't one
     * of ours yet (the status came before the send was recorded: the inbox tries it again a few times).
     */
    @Transactional
    public boolean whatsAppStatus(String providerMessageId, String status, String code) {
        Optional<WhatsAppStore.StatusChange> changed = whatsapp.status(providerMessageId, status,
                code == null ? null : "META_" + code);
        if (changed.isEmpty()) {
            return whatsapp.knownProvider(providerMessageId);
        }
        if (!"FAILED".equals(status)) {
            return true;
        }
        Instant now = clock.instant();
        WhatsAppStore.StatusChange c = changed.get();
        // A "Got it" goes free-form inside the window only; one on a ticket made by hand follows a reply's rules
        boolean asReply = !"ACK".equals(c.kind()) || store.find(c.ticketId())
                .map(t -> t.source() == TicketSource.EMAIL_MANUAL).orElse(false);
        if ("131047".equals(code) && asReply && whatsapp.requeueWindowClosed(c.id(), now)) {
            return true;   // the job sends the template, then this once they answer
        }
        if ("ACK".equals(c.kind())) {
            store.notAcknowledged(c.ticketId());
        }
        store.addEvent(c.ticketId(), null, "WHATSAPP_FAILED", "A WhatsApp message wasn't delivered"
                + (code == null ? "" : " (Meta's code " + code + ")"), now);
        return true;
    }

    /** Meta reported the number disconnected from the API, or connected again (account_update). */
    @Transactional
    public void whatsAppAccount(String event, Instant at) {
        if ("PARTNER_ADDED".equals(event)) {
            whatsapp.connected();
            log.info("WhatsApp: the support number is connected to the API again");
        } else {
            whatsapp.disconnected(event, at);
            log.warn("WhatsApp: the support number was disconnected from the API ({}): open the WhatsApp Business "
                    + "app on the support phone and reconnect", event);
        }
    }

    /** The live account with this WhatsApp number (an Indian mobile), if any. */
    private UUID accountOf(String phone) {
        if (phone.length() != 12 || !phone.startsWith("91")) {
            return null;   // a number from abroad: no Clozest account has one
        }
        try {
            return users.findByPhone(phone.substring(2)).filter(users::isActive).orElse(null);
        } catch (ApiException notAMobile) {
            return null;   // +91 but not a mobile number
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException several) {
            // The phone is unique on accounts, so this can't happen; if it ever did, no account is guessed
            log.error("Two accounts share one phone number: a WhatsApp message kept as a guest ticket");
            return null;
        }
    }

    /**
     * Whether a ticket is this sender's WhatsApp ticket: it came by WhatsApp from this number (or was made from an
     * email that gave it, whose replies go to it), for this account.
     */
    private static boolean theirs(Ticket t, UUID account, String phone) {
        return (t.source() == TicketSource.WHATSAPP || t.source() == TicketSource.EMAIL_MANUAL)
                && phone.equals(t.requesterPhone()) && Objects.equals(account, t.requesterId());
    }

    /** The language of our WhatsApp messages: their account's; else the script they wrote in; else English. */
    private Language whatsAppLanguage(UUID account, String theirWords) {
        if (account != null) {
            return Language.orEnglish(users.language(account));
        }
        return WhatsAppTexts.fromScript(theirWords);
    }

    /**
     * Support's "Try again" on a WhatsApp message that wasn't delivered or expired (the ticket's {@code deliveryId}):
     * queued again now. 404 when it isn't this ticket's; 409 RECIPIENT_CHANGED when that number is no longer where
     * replies go (their account's phone changed, they opted out, WhatsApp is off; the message is cancelled); 409
     * NOT_FAILED when it isn't a failed one (sent meanwhile, or the number is gone); NOT_YOURS as for a reply.
     */
    @Transactional(noRollbackFor = ApiException.class)   // the cancel of a changed number's message is kept
    public Detail retryWhatsApp(UUID adminId, UUID ticketId, UUID deliveryId) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        requireMayAnswer(role, adminId, t);
        String to = whatsapp.phoneOf(deliveryId, ticketId).orElseThrow(() -> ApiException.notFound("Message"));
        Instant now = clock.instant();
        if (!to.isEmpty() && !to.equals(whatsAppNumber(t))) {
            whatsapp.cancel(deliveryId, "RECIPIENT_CHANGED");
            throw new ApiException(HttpStatus.CONFLICT, "RECIPIENT_CHANGED",
                    "That WhatsApp number is no longer where replies to them go, so the message was cancelled. "
                            + "Check the ticket again.");
        }
        if (!whatsapp.retryFailed(deliveryId, ticketId, now)) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_FAILED",
                    "That WhatsApp message isn't waiting to be sent again. Check the ticket again.");
        }
        store.addEvent(t.id(), adminId, "WHATSAPP_RETRIED", "Sent again by " + name(adminId), now);
        return get(adminId, ticketId);
    }

    /**
     * Support marks the ticket's WhatsApp number as not wanting WhatsApp messages from us (or wanting them again):
     * replies then go only in the app (an account) or support calls them; what waits for the number is cancelled.
     * 400 NO_WHATSAPP for a ticket without a number; NOT_YOURS as for a reply.
     */
    @Transactional
    public Detail setWhatsAppOptOut(UUID adminId, UUID ticketId, boolean optOut) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        requireMayAnswer(role, adminId, t);
        if (t.requesterPhone() == null) {
            throw ApiException.badRequest("NO_WHATSAPP", "This ticket has no WhatsApp number.");
        }
        Instant now = clock.instant();
        if (optOut) {
            whatsapp.optOut(t.requesterPhone(), adminId, now);
            whatsapp.cancelFor(t.requesterPhone(), "OPTED_OUT");
            // P10: the same as their own STOP for the salons' side (waiting messages, birthdays, reminder lines),
            // without the STOP reply (they didn't write it)
            String mobile = tenDigits(t.requesterPhone());
            if (mobile != null) {
                replies.forEach(r -> r.stopped(mobile, now, false));
            }
        } else {
            whatsapp.clearOptOut(t.requesterPhone());
        }
        store.addEvent(t.id(), adminId, optOut ? "WHATSAPP_OPTED_OUT" : "WHATSAPP_OPTED_IN",
                (optOut ? "Marked \"Don't WhatsApp\" by " : "WhatsApp allowed again by ") + name(adminId), now);
        return get(adminId, ticketId);
    }

    /**
     * Forgets a WhatsApp number with no account, on their request (DPDP erasure): on every ticket from it, the number,
     * the WhatsApp name, the subject and the words go (support's replies too), and the files are deleted; the tickets'
     * numbers, dates and history stay. What is wiped goes into the locked copy (a year). Nothing more is sent to it and
     * its events not handled yet are dropped. 400 NOT_A_GUEST for a ticket of an account (they delete their account
     * in the app) or without a number; NOT_YOURS as for a reply.
     */
    @Transactional
    public Detail forgetWhatsAppNumber(UUID adminId, UUID ticketId) {
        TeamRole role = requireHandles(adminId);
        assigner.lock();
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        requireMayAnswer(role, adminId, t);
        if (t.requesterId() != null || t.requesterPhone() == null) {
            throw ApiException.badRequest("NOT_A_GUEST",
                    "Only a WhatsApp number with no Clozest account is forgotten here. Someone with an account deletes "
                            + "it in the app.");
        }
        Instant now = clock.instant();
        String phone = t.requesterPhone();
        String key = whatsappSettings.senderKey(phone);
        whatsapp.dropPendingFrom(key, now);
        List<UUID> tickets = store.forgetNumber(phone, now, (rows, messages) -> {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("tickets", rows);
            data.put("messages", messages);
            vault.keep(PrivacyVault.Subject.WHATSAPP, key, "WHATSAPP_FORGOTTEN_ASKED", data, now);
        });
        for (UUID fileId : store.keptFiles(tickets)) {
            files.release(fileId);
            store.fileRemoved(fileId, now);
        }
        whatsapp.clearOptOut(phone);
        for (UUID id : tickets) {
            store.addEvent(id, adminId, "FORGOTTEN", "Their WhatsApp number and words removed at their request by "
                    + name(adminId), now);
        }
        return get(adminId, ticketId);
    }

    /**
     * The WhatsApp link's health for the admin website: whether it is on, whether Meta reported the number
     * disconnected (and how), and (super admins) how many webhook events were given up on.
     */
    @Transactional(readOnly = true)
    public WhatsAppHealth whatsAppHealth(UUID adminId) {
        TeamRole role = requireHandles(adminId);
        Optional<WhatsAppStore.Disconnected> off = whatsapp.disconnection();
        return new WhatsAppHealth(whatsappSettings.enabled(), off.map(WhatsAppStore.Disconnected::at).orElse(null),
                off.map(WhatsAppStore.Disconnected::event).orElse(null),
                role == TeamRole.SUPER_ADMIN ? whatsapp.inboxFailedCount() : 0);
    }

    /**
     * @param disconnectedAt  when Meta reported the support number disconnected from the API; null while connected
     * @param disconnectEvent PARTNER_REMOVED or ACCOUNT_OFFBOARDED
     * @param failedEvents    webhook events given up on, still kept (super admins; 0 for others)
     */
    public record WhatsAppHealth(boolean enabled, Instant disconnectedAt, String disconnectEvent, long failedEvents) {
    }

    /** Super admins: the webhook events given up on are handled again (after what made them fail is fixed). */
    @Transactional
    public int requeueWhatsAppEvents(UUID superAdminId) {
        requireSuperAdmin(superAdminId);
        return whatsapp.requeueFailed(clock.instant());
    }

    // ---------- the admin website ----------

    /**
     * A page of tickets, newest activity first. A support person sees only their own; a super admin everyone's
     * ({@code assignee} narrows it to one person) and the Unassigned view.
     * @param view   ACTIVE (open or waiting; the default), OPEN (waiting on us), WAITING (on them), RESOLVED,
     *               UNASSIGNED (super admins; open or waiting with nobody), DUE_SOON (not resolved, came
     *               {@value #DUE_SOON_DAYS} to {@value #DUE_DAYS} days ago) or OVERDUE (not resolved, past the
     *               {@value #DUE_DAYS} days the grievance promise gives)
     * @param before   the previous page's last lastMessageAt, for the next page
     * @param beforeId the previous page's last id (tickets with the same lastMessageAt come after it by id)
     */
    @Transactional(readOnly = true)
    public List<Summary> list(UUID adminId, String view, UUID assignee, Instant before, UUID beforeId) {
        return list(adminId, view, assignee, false, before, beforeId);
    }

    /** As above; {@code proOnly}: only tickets from Pro salons (priority support). */
    @Transactional(readOnly = true)
    public List<Summary> list(UUID adminId, String view, UUID assignee, boolean proOnly, Instant before,
                              UUID beforeId) {
        return list(adminId, view, assignee, proOnly, before, beforeId, null);
    }

    /**
     * As above; Pro salons' tickets come first on every page, so the cursor is the last ticket's (pro, lastMessageAt,
     * id): {@code beforePro} its pro (null: read from the ticket beforeId).
     */
    @Transactional(readOnly = true)
    public List<Summary> list(UUID adminId, String view, UUID assignee, boolean proOnly, Instant before,
                              UUID beforeId, Boolean beforePro) {
        TeamRole role = requireHandles(adminId);
        String v = view == null || view.isBlank() ? "ACTIVE" : view.toUpperCase(Locale.ROOT);
        Set<TicketStatus> statuses = switch (v) {
            case "ACTIVE", "UNASSIGNED", "DUE_SOON", "OVERDUE" -> EnumSet.of(TicketStatus.OPEN, TicketStatus.WAITING);
            // Resolved ones too: until support says they told them, a ticket resolved without that stays here
            case "TO_TELL" -> EnumSet.allOf(TicketStatus.class);
            case "OPEN" -> EnumSet.of(TicketStatus.OPEN);
            case "WAITING" -> EnumSet.of(TicketStatus.WAITING);
            case "RESOLVED" -> EnumSet.of(TicketStatus.RESOLVED);
            default -> throw ApiException.badRequest("VALIDATION_FAILED",
                    "view must be ACTIVE, OPEN, WAITING, RESOLVED, UNASSIGNED, DUE_SOON, OVERDUE or TO_TELL");
        };
        boolean unassigned = v.equals("UNASSIGNED");
        if (role == TeamRole.SUPPORT) {
            if (unassigned) {
                throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
            }
            assignee = adminId;
        }
        Instant now = clock.instant();
        Instant overdue = now.minus(Duration.ofDays(DUE_DAYS));
        Instant dueSoon = now.minus(Duration.ofDays(DUE_SOON_DAYS));
        // TO_TELL: "Tell them yourself": the acknowledgement or "we moved your message" still to send by hand, the
        // most urgent first, in one page (the count says how many in all)
        if (v.equals("TO_TELL") && before != null) {
            return List.of();
        }
        boolean dueViews = v.equals("OVERDUE") || v.equals("DUE_SOON");
        List<Ticket> tickets = store.list(unassigned ? null : assignee, statuses, unassigned, v.equals("TO_TELL"),
                proOnly,
                v.equals("OVERDUE") ? overdue : v.equals("DUE_SOON") ? dueSoon : null,
                v.equals("DUE_SOON") ? overdue : null, dueViews ? now : null, v.equals("OVERDUE"), before, beforeId,
                beforePro, PAGE);
        Map<UUID, String> names = names(tickets);
        return summaries(tickets, names);
    }

    /**
     * Finds tickets by what someone quotes: a ticket number ("CLZ-1042" or "1042"), a phone number (their account's
     * tickets) or an email address; or {@code requester}, one account's tickets ("N other tickets from them"). A
     * support person finds only their own. Newest activity first, 50 a page: the next page after the previous
     * page's last (lastMessageAt, id), both or neither. 400 VALIDATION_FAILED for anything else.
     */
    @Transactional(readOnly = true)
    public List<Summary> search(UUID adminId, String q, UUID requester) {
        return search(adminId, q, requester, null, null);
    }

    /** The customer app's screen of "Tell me when one opens": what such a message carries as {@code about}. */
    static final String TELL_ME = "salons/tell-me";

    /**
     * Who asked to be told when a salon opens near them, the oldest first, 50 a page: the next page after the last one's (askedAt, id),
     * both or neither. A support person sees their own, as in every list. Resolve one once they were told.
     * @param view OPEN (the default: not told yet) or ALL
     */
    @Transactional(readOnly = true)
    public TellMeList tellMe(UUID adminId, String view, Instant after, UUID afterId) {
        TeamRole role = requireHandles(adminId);
        String v = view == null || view.isBlank() ? "OPEN" : view.toUpperCase(Locale.ROOT);
        if (!v.equals("OPEN") && !v.equals("ALL")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid", Map.of("view", "OPEN or ALL"));
        }
        if ((after == null) != (afterId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterId", "send after and afterId together"));
        }
        UUID only = role == TeamRole.SUPPORT ? adminId : null;
        List<TicketStore.TellMe> found = store.tellMe(only, v.equals("ALL"), after, afterId, PAGE);
        Set<UUID> people = new HashSet<>();
        found.forEach(t -> {
            addIfSet(people, t.requesterId());
            addIfSet(people, t.assigneeId());
        });
        Map<UUID, String> names = people.isEmpty() ? Map.of() : names(people);
        return new TellMeList(store.tellMeOpen(only), found.stream().map(t -> new TellMeRequest(t.id(), Ticket.label(t.number()), t.status(),
                t.requesterId() == null ? DELETED : names.getOrDefault(t.requesterId(), DELETED), t.words(), t.askedAt(), t.answeredAt(),
                t.resolvedAt(), t.assigneeId() == null ? null : names.getOrDefault(t.assigneeId(), DELETED))).toList());
    }

    /** @param open how many are still open in all, whatever the page and view */
    public record TellMeList(long open, List<TellMeRequest> requests) {
        public TellMeList {
            requests = List.copyOf(requests);
        }
    }

    /**
     * @param status     OPEN: she waits for our answer. WAITING: no salon yet (answered, or nothing to answer). RESOLVED: told, done
     * @param words      what she wrote, with the place until she was told; null once forgotten
     * @param answeredAt when we last wrote to her on it; null: never
     */
    public record TellMeRequest(UUID id, String number, TicketStatus status, String requester, String words, Instant askedAt,
                                Instant answeredAt, Instant resolvedAt, String assigneeName) {
    }

    /** search() one page at a time (see above). */
    @Transactional(readOnly = true)
    public List<Summary> search(UUID adminId, String q, UUID requester, Instant before, UUID beforeId) {
        TeamRole role = requireHandles(adminId);
        if ((before == null) != (beforeId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("beforeId", "send before and beforeId together"));
        }
        UUID only = role == TeamRole.SUPPORT ? adminId : null;
        List<Ticket> found;
        if (requester != null) {
            found = store.search(null, requester, null, only, before, beforeId, PAGE);
        } else {
            String text = q == null ? "" : q.strip();
            Long number = text.contains("@") ? null : ticketNumber(text);
            if (number != null) {
                found = store.search(number, null, null, only, before, beforeId, PAGE);
            } else if (text.contains("@") && text.length() <= 254) {
                found = store.searchByEmail(text, users.findByVerifiedEmail(text).orElse(null), only, before,
                        beforeId, PAGE);
            } else {
                String digits = text.replaceAll("[\\s+()-]", "");
                UUID account;
                String wa;
                try {
                    String mobile = users.normalizePhone(text);
                    account = users.findByPhone(mobile).orElse(null);
                    wa = "91" + mobile;
                } catch (ApiException e) {
                    // A number from abroad (WhatsApp guests): its digits as WhatsApp gives them
                    if (!digits.matches("[1-9][0-9]{6,18}") || digits.length() <= 10) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                                "Some fields are not valid",
                                Map.of("q", "type a ticket number (CLZ-1042), a mobile number or an email"));
                    }
                    account = null;
                    wa = digits;
                }
                found = store.searchByPhone(wa, account, only, before, beforeId, PAGE);
            }
        }
        Map<UUID, String> names = names(found);
        return summaries(found, names);
    }

    /**
     * The ticket number someone typed or pasted: "1042", "CLZ-1042", "clz 1042", "CLZ - 1042", or anywhere in a pasted
     * email subject ("Re: [CLZ-1042] My booking"); null when there is none. A plain scan, no regular expression (one
     * pass, whatever is typed).
     */
    static Long ticketNumber(String text) {
        if (!text.isEmpty() && text.length() <= 9 && text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return Long.valueOf(text);
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        for (int at = lower.indexOf("clz"); at >= 0; at = lower.indexOf("clz", at + 1)) {
            if (at > 0 && Character.isLetterOrDigit(lower.charAt(at - 1))) {
                continue;   // part of a word ("xclz")
            }
            int i = skipSpaces(lower, at + 3);
            if (i < lower.length() && lower.charAt(i) == '-') {
                i = skipSpaces(lower, i + 1);
            }
            int start = i;
            while (i < lower.length() && i - start < 10 && lower.charAt(i) >= '0' && lower.charAt(i) <= '9') {
                i++;
            }
            boolean ends = i == lower.length() || !Character.isLetterOrDigit(lower.charAt(i));
            if (i > start && i - start <= 9 && ends) {
                return Long.valueOf(lower.substring(start, i));
            }
        }
        return null;
    }

    private static int skipSpaces(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    /**
     * Super admins: every open ticket of one person goes to another support person ({@code to}), or (null) to the
     * other support people by the usual rule (someone away or on leave). Returns how many moved. 400 NOT_SUPPORT.
     */
    @Transactional
    public Moved moveAll(UUID superAdminId, UUID from, UUID to) {
        requireSuperAdmin(superAdminId);
        assigner.lock();
        requireSuperAdmin(superAdminId);   // again, under the team lock
        if (to != null && (to.equals(from) || !assigner.mayReceive(to))) {
            throw ApiException.badRequest("NOT_SUPPORT", "Choose another support person (not someone away).");
        }
        int moved = assigner.moveAll(from, to, superAdminId);
        return new Moved(moved, store.notResolvedOf(from));
    }

    /**
     * Opens a resolved ticket again without emailing anyone (closed by mistake). 409 TICKET_CHANGED on a stale
     * {@code version}; NOT_YOURS as for a reply. A ticket not resolved: nothing changes.
     */
    @Transactional
    public Detail reopen(UUID adminId, UUID ticketId, long version) {
        TeamRole role = requireHandles(adminId);
        // The helpdesk lock first (as every change of holder): a reopen and "move all" or someone leaving support
        // never pass each other, and the holder is checked against the team as it is now
        assigner.lock();
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        requireMayAnswer(role, adminId, t);
        if (t.version() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "TICKET_CHANGED",
                    "This ticket changed meanwhile. Check it again, then choose.");
        }
        if (t.status() == TicketStatus.RESOLVED) {
            Instant now = clock.instant();
            UUID assignee = t.assigneeId();
            // Resolved by someone no longer in support, or away: it goes to whoever is here with fewest (someone away
            // who opens their own ticket again keeps it: they chose to)
            if (!assigner.mayReceive(assignee) && !(adminId.equals(assignee) && assigner.mayHold(adminId))) {
                assignee = assigner.next(t.requesterId());
                if (!Objects.equals(assignee, t.assigneeId())) {
                    store.addEvent(t.id(), null, assignee == null ? "UNASSIGNED" : "ASSIGNED",
                            assignee == null ? "Nobody is in support" : "Given to " + name(assignee), now);
                }
            }
            // Its activity is now: it comes to the top of the lists, not below two months of others
            // Support's own "Open again" is no new complaint: Due by keeps counting from the person's (R1)
            store.update(t.id(), TicketStatus.OPEN, assignee, now, null, now);
            store.addEvent(t.id(), adminId, "REOPENED", "Opened again by " + name(adminId) + " (nobody was emailed)",
                    now);
        }
        return get(adminId, ticketId);
    }

    /**
     * "Support replied" in the app's list and as a push to their phones (the email goes too): in the app the
     * question came from (an emailed one: the customer app). Each reply is in the list; a push not sent yet is
     * replaced by the newest (quick replies make one push). Only the ticket number shows: never the reply's or the
     * subject's words (a phone's lock screen; a subject can be the first words of their message).
     */
    private void notifyReplied(Ticket t, boolean resolved, Instant now) {
        if (t.requesterId() == null) {
            return;   // an email from someone without an account: the email is all
        }
        String type = noticeType(t);
        notifications.cancelPending(t.id(), type);
        notifications.queue(new Notifications.Notice(t.requesterId(), type, t.id(), now,
                resolved ? "Support resolved " + t.label() : "Support replied on " + t.label(),
                (resolved ? "We answered" : "We replied to") + " your question. Tap to read it.",
                "/help/requests/" + t.id(), Map.of())
                .in(resolved ? "HELP_RESOLVED" : "HELP_REPLIED", Map.of("ticket", t.label())));
    }


    /**
     * Which app's list a notice about this ticket goes to: a WhatsApp ticket or one made by hand to the partner app
     * for someone in a salon's team, else the customer app; an app's own ticket to that app.
     */
    private String noticeType(Ticket t) {
        if (t.source() == TicketSource.CUSTOMER || t.source() == TicketSource.PARTNER) {
            // One chat in both apps: the answer is told in the one they last wrote in
            Optional<String> app = chats.lastApp(t.id());
            if (app.isPresent()) {
                return app.get().equals(TicketSource.PARTNER.name()) ? PARTNER_REPLIED : CUSTOMER_REPLIED;
            }
        }
        boolean partner = t.source() == TicketSource.PARTNER
                || ((t.source() == TicketSource.WHATSAPP || t.source() == TicketSource.EMAIL_MANUAL)
                && memberships.find(t.requesterId()).isPresent());
        return partner ? PARTNER_REPLIED : CUSTOMER_REPLIED;
    }

    // ---------- moving a message to a new ticket ----------

    /**
     * "Move to a new ticket" on one of the person's messages (they raised something else on an open request): a new
     * ticket for the same person and the same source, dated at that message, given to the same support person, with
     * the message and its files moved there (the conversations keep their order). History on both tickets. The person
     * is told "We moved your message to CLZ-…" where our replies reach them (WhatsApp, else email) and, with an
     * account, in their app's list. 404 (not theirs to see, or no such message); 409 NOT_YOURS / TICKET_CHANGED
     * ({@code version}); 400 NOT_THEIRS (only a message from the person moves), FIRST_MESSAGE (the message the
     * ticket began with stays).
     */
    @Transactional
    public Detail moveMessage(UUID adminId, UUID ticketId, long seq, long version) {
        return moveMessage(adminId, ticketId, seq, version, false);
    }

    /**
     * As above; {@code andLater}: this message and every later one of theirs go together to the one new ticket
     * ("Move this and their later messages"). Support's replies in between stay on the old ticket. Only the person's
     * own messages move (an account's, or on a ticket with no account one whose sender was proven); 400 NOT_THEIRS
     * otherwise. The old ticket is put back as it was: waiting on them when support's reply is now its newest, or
     * resolved again (with its earlier due day) when the moved message was the one that opened it again.
     */
    @Transactional
    public Detail moveMessage(UUID adminId, UUID ticketId, long seq, long version, boolean andLater) {
        TeamRole role = requireHandles(adminId);
        assigner.lock();   // a new ticket and its holder, as every change of holder
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        if (t.version() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "TICKET_CHANGED",
                    "This ticket changed meanwhile. Check it again, then choose.");
        }
        TicketMessage m = store.message(t.id(), seq).orElseThrow(() -> ApiException.notFound("Message"));
        if (!theirs(t, m)) {
            throw ApiException.badRequest("NOT_THEIRS", "Only a message from them (proven to be theirs) can be moved "
                    + "to a new ticket.");
        }
        if (store.firstIncoming(t.id()).orElseThrow().id().equals(m.id())) {
            throw ApiException.badRequest("FIRST_MESSAGE",
                    "This is the message the ticket began with, so it stays. Move a later one.");
        }
        Instant now = clock.instant();
        String subject = m.body().isBlank() ? "(a file they sent)" : MessageText.subjectFrom(m.body(), SUBJECT_MAX);
        Ticket made = tagged(store.insert(t.source(), subject, t.requesterId(), t.requesterEmail(), t.requesterName(),
                t.requesterPhone(), t.assigneeId(), t.senderVerified(), now));
        store.copyRouting(made.id(), t.id());
        // The ticket is locked, so nothing is added or moved meanwhile; a long ticket's other messages are never read
        List<Instant> moved = store.moveMessages(t.id(), made.id(), t.requesterId(), seq, andLater ? Long.MAX_VALUE : seq);
        store.datesFromMessages(made.id(), m.createdAt(), now);
        putBack(t, moved, now);
        String who = name(adminId);
        store.addEvent(t.id(), adminId, "MOVED_OUT", (moved.size() == 1 ? "Their message of "
                + shownTime(m.createdAt()) : "Their " + moved.size() + " messages from " + shownTime(m.createdAt()))
                + " moved to " + made.label() + " by " + who, made.id(), now);
        store.addEvent(made.id(), adminId, "CREATED", "Moved from " + t.label() + " by " + who, now);
        store.addEvent(made.id(), null, made.assigneeId() == null ? "UNASSIGNED" : "ASSIGNED",
                made.assigneeId() == null ? "Nobody is in support yet" : "Given to " + name(made.assigneeId()), now);
        tellMoved(t, store.find(made.id()).orElseThrow(), m, now);
        return get(adminId, made.id());
    }

    /**
     * Whether a message is the person's own: from their account, or (a ticket with no account) one whose sender was
     * proven. An email we couldn't prove, or one from an address their account gave up, is never moved as theirs.
     */
    private static boolean theirs(Ticket t, TicketMessage m) {
        if (!m.direction().equals("IN")) {
            return false;
        }
        return t.requesterId() != null ? t.requesterId().equals(m.authorId()) : m.senderVerified();
    }

    /**
     * The old ticket after messages left it: as it was before them (see moveMessage).
     * @param moved when each message that left was written
     */
    private void putBack(Ticket t, List<Instant> moved, Instant now) {
        TicketMessage newest = store.lastMessage(t.id()).orElseThrow();   // the one it began with always stays
        boolean reopener = t.reopenedAt() != null && moved.contains(t.reopenedAt());
        boolean theirsSince = reopener && store.lastIncoming(t.id())
                .filter(x -> x.createdAt().isAfter(t.reopenedAt())).isPresent();
        if (reopener && !theirsSince) {
            // Resolved again, as before the moved message opened it: its resolve time and its earlier due day back
            Instant resolvedAt = store.lastEventBefore(t.id(), "RESOLVED", false, t.reopenedAt());
            Instant earlier = store.lastEventBefore(t.id(), "REOPENED", true, t.reopenedAt());
            store.backToResolved(t.id(), resolvedAt != null ? resolvedAt : t.reopenedAt(), earlier,
                    newest.createdAt(), now);
            store.addEvent(t.id(), null, "RESOLVED", "Resolved again: the message that opened it moved away", now);
            return;
        }
        TicketStatus status = t.status() == TicketStatus.RESOLVED ? TicketStatus.RESOLVED
                : newest.direction().equals("OUT") ? TicketStatus.WAITING : TicketStatus.OPEN;
        store.update(t.id(), status, t.assigneeId(), newest.createdAt(), t.resolvedAt(), now);
    }

    /**
     * "We moved your message of {day} ("its first words") to CLZ-…, resolved by {day}": where our replies reach them,
     * and in their app's list (an account). With neither, the new ticket shows "Not acknowledged" and is in "Tell them
     * yourself" until support says they told them.
     */
    private void tellMoved(Ticket from, Ticket made, TicketMessage m, Instant now) {
        Instant dueBy = made.dueFrom().plus(Duration.ofDays(DUE_DAYS));
        String wa = whatsAppReplyTo(made);
        String to = wa != null ? null : emailTo(made);
        if (wa != null) {
            Language language = whatsAppLanguage(made.requesterId(), latestIncomingText(made));
            whatsapp.queue(made.id(), null, wa, "REPLY", WhatsAppTexts.moved(from.label(), made.label(), m.body(),
                    m.createdAt(), dueBy, language), null, language.code(), made.label(), "PENDING", now);
        } else if (to != null) {
            Language language = emailLanguage(made);
            boolean theirOwn = made.requesterId() != null
                    && users.verifiedEmail(made.requesterId()).filter(to::equalsIgnoreCase).isPresent();
            store.queueEmail(made.id(), to, TicketEmails.movedSubject(made, language),
                    TicketEmails.movedBody(from, made, requesterName(made), theirOwn ? m.body() : null,
                            m.createdAt(), dueBy, language), now);
        }
        boolean inApp = made.requesterId() != null && users.isActive(made.requesterId());
        if (inApp) {
            notifications.queue(new Notifications.Notice(made.requesterId(), noticeType(made), made.id(), now,
                    "Your message is now " + made.label(),
                    "We moved it to a new request so each problem gets its own answer. Tap to see it.",
                    "/help/requests/" + made.id(), Map.of()).in("HELP_MOVED", Map.of("ticket", made.label())));
        }
        if (wa == null && to == null && !inApp) {
            store.notAcknowledged(made.id());
            store.addEvent(made.id(), null, "TELL_BY_HAND", "Nothing reaches them from here: tell them by email or a "
                    + "call that their message is now " + made.label() + ", resolved by "
                    + shownTime(dueBy), now);
        }
    }

    /** The notification types (their first word puts them in the right app's list). */
    static final String CUSTOMER_REPLIED = "CUSTOMERHELP_REPLIED";
    static final String PARTNER_REPLIED = "PARTNERHELP_REPLIED";

    /** Who is away (a super admin: everyone; a support person: themselves). */
    @Transactional(readOnly = true)
    public List<Away> away(UUID adminId) {
        TeamRole role = requireHandles(adminId);
        Map<UUID, Instant> away = role == TeamRole.SUPER_ADMIN ? store.awaySince()
                : store.awaySince(List.of(adminId));
        return away.entrySet().stream().map(e -> new Away(e.getKey(), e.getValue()))
                .sorted(Comparator.comparing(Away::since)).toList();
    }

    /**
     * A support person is away (leave, sick), set by a super admin or by themselves: their open tickets go to the
     * others by the usual rule (what nobody else can take stays), and no new ones come to them until they are back.
     * Back: they take their share of what waits in Unassigned. 400 NOT_SUPPORT when that person isn't in support;
     * 404 for someone else's switch (a support person).
     */
    @Transactional
    public AwayChange setAway(UUID adminId, UUID userId, boolean away) {
        TeamRole role = requireHandles(adminId);
        if (role != TeamRole.SUPER_ADMIN && !adminId.equals(userId)) {
            throw ApiException.notFound("Page");
        }
        assigner.lock();
        // Again, under the team lock: a super admin demoted meanwhile no longer sets anyone else's
        TeamRole roleNow = requireHandles(adminId);
        if (roleNow != TeamRole.SUPER_ADMIN && !adminId.equals(userId)) {
            throw ApiException.notFound("Page");
        }
        boolean marked = store.isAway(userId);
        // Being back always works for someone marked (even if they have become a super admin meanwhile)
        if (users.teamRole(userId) != TeamRole.SUPPORT && (away || !marked)) {
            throw ApiException.badRequest("NOT_SUPPORT", "Only a support person can be away.");
        }
        Instant now = clock.instant();
        if (away) {
            store.setAway(userId, now, adminId);
            int moved = assigner.moveAll(userId, null, adminId);
            return new AwayChange(true, moved, store.notResolvedOf(userId));
        }
        store.clearAway(userId);
        if (users.teamRole(userId) == TeamRole.SUPPORT) {
            assigner.joinedSupport(userId, adminId);
        }
        return new AwayChange(false, 0, store.notResolvedOf(userId));
    }

    /** @param since when they were marked away */
    public record Away(UUID userId, Instant since) {
    }

    /**
     * @param moved  their open tickets given to others (marked away)
     * @param stayed open ones they still hold (nobody else could take them)
     */
    public record AwayChange(boolean away, int moved, long stayed) {
    }

    // ---------- the apps' own requests ----------

    /** "My requests" in the apps: this person's tickets, newest activity first (at most 30). */
    @Transactional(readOnly = true)
    public List<MyTicket> mine(UUID userId) {
        Instant now = clock.instant();
        return store.ofRequester(userId, MINE).stream().map(m -> MyTicket.of(m.ticket(), m.lastReplyAt(), now))
                .toList();
    }

    /**
     * The apps' "add to my open request" picker: every one of this person's requests not resolved (with our team, or
     * we replied), newest first, up to {@value #OPEN_MAX}: never cut off by My requests' 30 latest.
     */
    @Transactional(readOnly = true)
    public List<MyTicket> mineOpen(UUID userId) {
        Instant now = clock.instant();
        return store.openOfRequester(userId, OPEN_MAX).stream().map(m -> MyTicket.of(m.ticket(), m.lastReplyAt(), now))
                .toList();
    }

    /** The most messages "My requests" shows of one ticket: its newest (the support chat pages through them all). */
    static final int MINE_MESSAGES = 500;

    /** One of this person's own tickets with its messages (no internal history). 404 when it isn't theirs. */
    @Transactional(readOnly = true)
    public MyDetail myTicket(UUID userId, UUID ticketId) {
        Ticket t = store.find(ticketId).filter(x -> userId.equals(x.requesterId()))
                .orElseThrow(() -> ApiException.notFound("Ticket"));
        Map<UUID, String> names = new HashMap<>();
        List<TicketMessage> messages = store.messagesBefore(t.id(), Long.MAX_VALUE, MINE_MESSAGES);
        Set<UUID> authors = new HashSet<>();
        messages.forEach(m -> addIfSet(authors, m.authorId()));
        users.find(authors).forEach((id, p) -> {
            if (p.name() != null) {
                names.put(id, p.name());
            }
        });
        Map<UUID, List<TicketStore.MessageFile>> attached = store.filesOf(messages.stream().map(TicketMessage::id)
                .toList());
        FileLinks links = links(attached);
        // Support's newest message (the list's lastReplyAt), from the messages already read
        Instant lastReplyAt = messages.stream().filter(m -> m.direction().equals("OUT"))
                .map(TicketMessage::createdAt).max(Instant::compareTo).orElse(null);
        return new MyDetail(MyTicket.of(t, lastReplyAt, clock.instant()), messages.stream()
                .filter(m -> m.direction().equals("OUT")
                        || (m.direction().equals("IN") && userId.equals(m.authorId())))
                .map(m -> new MyMessage(m.seq(), m.direction().equals("OUT"),
                        m.direction().equals("OUT") ? firstName(names.get(m.authorId())) : null, m.body(),
                        m.attachments(), m.createdAt(), files(attached.get(m.id()), links))).toList(),
                store.movedOut(t.id(), userId));
    }

    public MyDetail addToMine(UUID userId, UUID ticketId, String message, List<UUID> fileIds) {
        return addToMine(userId, ticketId, message, fileIds, null);
    }

    /**
     * Adds to one of this person's own tickets from the app; it waits on us again (reopened if resolved), and the
     * same copy as for a new request goes to them (email, or WhatsApp for a ticket that is answered there). In this
     * order: 400 VALIDATION_FAILED (2 to 5,000 characters, a bad {@code about}); 404 when it isn't theirs; 409
     * TICKET_CLOSED when it was resolved more than 7 days ago (a new request instead); the same send repeated after a
     * lost answer (same words and files, within 2 minutes, still the newest, not resolved since) is kept once; 429
     * TOO_MANY_MESSAGES past 20 an hour, or past a day's messages here and in the support chat together (150; 100
     * without a verified email); 429 TOO_MANY_REOPENS when this resolved ticket was opened again 3 times in
     * the last day.
     * @param about the app screen it was written from (a key such as "bookings"), or null
     */
    @Transactional
    public MyDetail addToMine(UUID userId, UUID ticketId, String message, List<UUID> fileIds, String about) {
        return addToMine(userId, ticketId, message, fileIds, about, null);
    }

    /** As above, with the app it was sent from (CUSTOMER or PARTNER: which app the screen is in; null: unknown). */
    @Transactional
    public MyDetail addToMine(UUID userId, UUID ticketId, String message, List<UUID> fileIds, String about,
                              TicketSource app) {
        List<UUID> sent = checkFiles(fileIds);
        // With files the words may be left out ("here is the photo" is optional)
        String text = MessageText.clean("message", message, sent.isEmpty() ? 2 : 0, MESSAGE_MAX);
        String screen = about(about);
        // Whose it is, before any lock (who asked never changes): someone else's id never waits on the helpdesk lock
        Ticket seen = store.find(ticketId).filter(x -> userId.equals(x.requesterId()))
                .orElseThrow(() -> ApiException.notFound("Ticket"));
        // Many people write at once: only a ticket that may need a new person takes the helpdesk-wide lock; the rest
        // lock just their own ticket (and the team lock shared), so they never wait on each other
        if (assigner.mayReceive(seen.assigneeId())) {
            assigner.lockTeam();
        } else {
            assigner.lock();
        }
        store.lockPerson(userId);   // their sends to several tickets at once are counted one after the other
        if (!users.lockIfActive(userId)) {   // deleted while this waited
            throw new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first.");
        }
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        Instant now = clock.instant();   // after the locks: never earlier than a reply saved while we waited
        if (t.status() == TicketStatus.RESOLVED && t.resolvedAt() != null
                && t.resolvedAt().isBefore(now.minus(CLOSED_AFTER))) {
            throw new ApiException(HttpStatus.CONFLICT, "TICKET_CLOSED",
                    "This request was closed a while ago. Send it as a new request.");
        }
        // The answer to their send was lost and they sent it again: the same words, still the newest message (nobody
        // answered since), within two minutes, and not resolved since. A "yes" after support's question is new.
        // With files: the same files too (each can be sent once, so sending them again means the same send).
        boolean repeated = t.status() != TicketStatus.RESOLVED && store.lastMessage(t.id())
                .filter(m -> m.direction().equals("IN") && userId.equals(m.authorId()) && m.body().equals(text)
                        && m.createdAt().isAfter(now.minus(Duration.ofMinutes(2)))
                        && sameFiles(store.files(t.id()).get(m.id()), sent))
                .isPresent();
        if (repeated) {
            return myTicket(userId, ticketId);
        }
        if (store.messagesBySince(userId, now.minus(Duration.ofHours(1))) >= APP_MESSAGES_PER_HOUR) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_MESSAGES",
                    "You've written a lot in the last hour. We'll read those first.");
        }
        Instant full = chats.fullSince(userId, now.minus(Duration.ofDays(1)), SupportChat.perDay(users, userId));
        if (full != null) {
            throw SupportChat.enoughToday(full, now);
        }
        if (t.status() == TicketStatus.RESOLVED
                && store.reopensSince(t.id(), now.minus(Duration.ofDays(1))) >= REOPENS_PER_DAY) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REOPENS",
                    "This request was opened again several times today. Send it as a new request.");
        }
        incoming(t, userId, text, 0, null, true, screen, now);
        if (screen != null && (app == TicketSource.CUSTOMER || app == TicketSource.PARTNER)) {
            store.aboutApp(t.id(), userId, app.name());
        }
        attach(t, userId, sent);
        acknowledgeReturn(store.find(t.id()).orElse(t), "APP", text, t.status() == TicketStatus.RESOLVED, now);
        return myTicket(userId, ticketId);
    }

    /**
     * The copy of their message that came back to a ticket, by its channel:
     * <ul>
     *   <li>{@code reopened} (a resolved ticket opened again by their message, by email, WhatsApp or the app): always
     *       acknowledged with the new resolve-by day, as a new complaint is. By email where our replies go; a WhatsApp
     *       reopen on WhatsApp (never twice inside one 24-hour window, within the hourly WhatsApp acknowledgement
     *       budget: past it the ticket shows "Not acknowledged").</li>
     *   <li>otherwise (added from the app to an open ticket): the first add after support's latest reply, at most one
     *       an hour, by email, or on WhatsApp for someone with no email (not counted in the new-ticket budget; a
     *       reopen from the app acknowledged there at most once in 24 hours, as on WhatsApp itself): on
     *       WhatsApp only inside the 24-hour window and while the hour's acknowledgements are within the budget, else
     *       skipped (WHATSAPP_SKIPPED, never "Not acknowledged").</li>
     * </ul>
     * Their words are quoted only to their account's current verified email (never to an address someone else may
     * have now), and never on WhatsApp.
     */
    private void acknowledgeReturn(Ticket t, String channel, String text, boolean reopened, Instant now) {
        Instant dueBy = t.dueFrom().plus(Duration.ofDays(DUE_DAYS));
        String app = appOf(t);
        if (channel.equals("WHATSAPP")) {
            String wa = whatsAppReplyTo(t);
            if (wa == null) {
                tellByHand(t, dueBy, "WhatsApp can't reach them from here (off, they asked us to stop, or the "
                        + "number isn't their account's any more)", now);
            } else if (whatsapp.ackSentSince(t.id(), now.minus(ACK_WITHIN))) {
                coveredByEarlierAck(t, dueBy, now);
            } else {
                queueWhatsAppAck(t, wa, WhatsAppTexts.reopened(t.label(), dueBy,
                        whatsAppLanguage(t.requesterId(), text)), dueBy, now);
            }
            return;
        }
        if (!reopened && !copyAllowed(t, now)) {
            return;   // one copy per round of replies, at most one an hour: a run of messages isn't a run of emails
        }
        String to = emailTo(t);
        if (to != null) {
            Language language = emailLanguage(t);
            boolean theirOwn = t.requesterId() != null
                    && users.verifiedEmail(t.requesterId()).filter(to::equalsIgnoreCase).isPresent();
            if (reopened) {
                store.queueEmail(t.id(), to, TicketEmails.reopenedSubject(t, language),
                        TicketEmails.reopenedBody(t, requesterName(t), dueBy, app, language), now);
            } else {
                store.queueEmail(t.id(), to, TicketEmails.addedSubject(t, language),
                        TicketEmails.addedBody(t, requesterName(t), theirOwn ? text : null, dueBy, app, language), now);
            }
            store.addEvent(t.id(), null, "COPY_SENT", reopened ? "Told them by email it opened again"
                    : "A copy of their message emailed to them", now);
            return;
        }
        // A ticket made by hand: only to a phone support confirmed is the sender's own (a number typed in from an email
        // may be anyone's)
        String wa = t.source() == TicketSource.EMAIL_MANUAL && !t.phoneConfirmed() ? null : whatsAppNumber(t);
        if (wa == null) {
            if (reopened) {   // a copy may go untold; an acknowledgement may not
                tellByHand(t, dueBy, "No email or WhatsApp reaches them from here", now);
            }
            return;
        }
        Language language = whatsAppLanguage(t.requesterId(), text);
        String words = WhatsAppTexts.added(t.label(), dueBy, app, language);
        if (reopened) {
            // As a reopen on WhatsApp itself: never two acknowledgements to one ticket inside 24 hours
            if (whatsapp.ackSentSince(t.id(), now.minus(ACK_WITHIN))) {
                coveredByEarlierAck(t, dueBy, now);
            } else {
                queueWhatsAppAck(t, wa, words, dueBy, now);
            }
        } else {
            // A courtesy, not an acknowledgement (the ticket was acknowledged already, and they see the message in
            // the app): only free-form inside Meta's 24-hour window (no template spent on it), and not in a flood
            // (past the hourly acknowledgement budget, which a copy itself never counts toward). Skipped, the ticket
            // isn't marked "Not acknowledged"; the skip counts as this round's copy (see copyAllowed).
            Instant lastIn = store.lastWhatsAppIn(wa);
            String skipped = lastIn == null || !lastIn.plus(WINDOW).isAfter(now)
                    ? "Their WhatsApp window is closed (nothing from them in 24 hours)"
                    : whatsapp.acksSinceUnlocked(now.minus(Duration.ofHours(1))) >= whatsappSettings.acksPerHour()
                    ? "Too many WhatsApp acknowledgements this hour" : null;
            if (skipped != null) {
                store.addEvent(t.id(), null, "WHATSAPP_SKIPPED", skipped + ": no copy of their message sent on "
                        + "WhatsApp (they see it in the app)", now);
                return;
            }
            whatsapp.queue(t.id(), null, wa, "REPLY", words, null, language.code(), t.label(), "PENDING", now);
            store.addEvent(t.id(), null, "COPY_SENT", "A copy of their message sent to them on WhatsApp", now);
        }
    }

    /**
     * They opened it again and nothing can tell them so from here: "Not acknowledged", so it lands in "Tell them
     * yourself" (support tells them by email or a call, and taps "I've sent the acknowledgement").
     */
    private void tellByHand(Ticket t, Instant dueBy, String why, Instant now) {
        tellByHand(t, dueBy, why, "ACK_BY_HAND", now);
    }

    /** As above, recorded as {@code event} (WHATSAPP_SKIPPED for the hourly limit), with the same times. */
    private void tellByHand(Ticket t, Instant dueBy, String why, String event, Instant now) {
        store.notAcknowledged(t.id());
        store.addEvent(t.id(), null, event, why + ": tell them by " + shownTime(t.dueFrom().plus(ACK_WITHIN))
                + " that it's open again and resolved by " + shownTime(dueBy), now);
    }

    /** Opened again inside 24 hours of the acknowledgement we sent: that one covers it (the history says so). */
    private void coveredByEarlierAck(Ticket t, Instant dueBy, Instant now) {
        store.addEvent(t.id(), null, "ACK_COVERED", "Opened again within 24 hours of our last acknowledgement, which "
                + "covers it: none sent again (now resolved by " + shownTime(dueBy) + ")", now);
    }

    /**
     * A WhatsApp acknowledgement within the hourly budget; past it, "Not acknowledged" with the tell-by and
     * resolve-by times, as every case told by hand (the event stays WHATSAPP_SKIPPED, the reason in its words).
     */
    private void queueWhatsAppAck(Ticket t, String wa, String words, Instant dueBy, Instant now) {
        if (whatsapp.acksSince(now.minus(Duration.ofHours(1))) >= whatsappSettings.acksPerHour()) {
            tellByHand(t, dueBy, "Too many WhatsApp acknowledgements this hour (WHATSAPP_SKIPPED): none sent that it "
                    + "opened again", "WHATSAPP_SKIPPED", now);
            return;
        }
        Language language = whatsAppLanguage(t.requesterId(), latestIncomingText(t));
        whatsapp.queue(t.id(), null, wa, "ACK", words, null, language.code(), t.label(), "PENDING", now);
    }

    /**
     * No copy yet since support's latest reply (or ever), and none in the last hour. A WhatsApp copy skipped (window
     * closed, or a flood) counts as that round's copy, so a run of messages isn't a run of skips either.
     */
    private boolean copyAllowed(Ticket t, Instant now) {
        Instant replied = store.lastReplyAt(t.id());
        Instant lastReply = replied == null ? Instant.EPOCH : replied;
        Instant hourAgo = now.minus(Duration.ofHours(1));
        return !store.eventSince(t.id(), "COPY_SENT", lastReply) && !store.eventSince(t.id(), "COPY_SENT", hourAgo)
                && !store.eventSince(t.id(), "WHATSAPP_SKIPPED", lastReply.isAfter(hourAgo) ? lastReply : hourAgo);
    }

    /** The app our reply also shows in: "PARTNER", "CUSTOMER", or null for someone without an account. */
    private String appOf(Ticket t) {
        if (t.requesterId() == null) {
            return null;
        }
        return noticeType(t).equals(PARTNER_REPLIED) ? "PARTNER" : "CUSTOMER";
    }

    /** The app screen a message came from: null when not sent; 400 VALIDATION_FAILED when it isn't a screen key. */
    static String about(String about) {
        if (about == null || about.isBlank()) {
            return null;
        }
        String key = about.strip();
        if (!ABOUT.matcher(key).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("about", "a screen key: lowercase letters, digits and / : _ . - (at most 60)"));
        }
        return key;
    }

    /** Whether a message carries exactly these files (none when there are none). */
    private static boolean sameFiles(List<TicketStore.MessageFile> on, List<UUID> sent) {
        Set<UUID> had = on == null ? Set.of() : on.stream().map(TicketStore.MessageFile::fileId)
                .collect(java.util.stream.Collectors.toSet());
        return had.equals(Set.copyOf(sent));
    }

    /**
     * Their question asked a moment ago with these same words and files (the answer was lost and they sent it
     * again): only with files, which can go with one message each, so a second send can only be the same one.
     */
    private Optional<Ticket> sameQuestion(UUID userId, String text, List<UUID> sent, Instant now) {
        if (sent.isEmpty()) {
            return Optional.empty();
        }
        return store.sentWith(sent.get(0)).flatMap(w -> store.find(w.ticketId())
                .filter(t -> userId.equals(t.requesterId()))
                .flatMap(t -> store.firstIncoming(t.id())
                        .filter(m -> m.id().equals(w.messageId()) && userId.equals(m.authorId())
                                && m.body().equals(text) && m.createdAt().isAfter(now.minus(Duration.ofMinutes(2)))
                                && sameFiles(store.files(t.id()).get(m.id()), sent))
                        .map(m -> t)));
    }

    /** The file ids a message comes with: at most {@value #MAX_FILES}, each once. 400 VALIDATION_FAILED. */
    static List<UUID> checkFiles(List<UUID> fileIds) {
        List<UUID> ids = fileIds == null ? List.of() : List.copyOf(fileIds);
        if (ids.size() > MAX_FILES || new HashSet<>(ids).size() != ids.size()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("fileIds", "at most " + MAX_FILES + " files, each once"));
        }
        return ids;
    }

    /**
     * The files go with the message just added (the ticket's newest): each must be a ticket file this person sent
     * and not on a message yet. It is then kept (taken off the deletion queue). 400 FILE_NOT_FOUND (gone after a
     * day unsent, or someone else's), 409 FILE_ALREADY_SENT, 409 UPLOAD_GONE (deleted at this very moment).
     */
    void attach(Ticket t, UUID authorId, List<UUID> fileIds) {
        if (fileIds.isEmpty()) {
            return;
        }
        TicketMessage message = store.lastMessage(t.id()).orElseThrow();
        int position = 0;
        for (UUID id : fileIds) {
            FileRefs.FileRef f = files.find(id)
                    .filter(x -> "TICKET_FILE".equals(x.purpose()) && x.shopId() == null
                            && authorId.equals(x.uploadedBy()))
                    .orElseThrow(TicketService::fileGone);
            if (store.fileSent(id)) {
                throw alreadySent(f);
            }
            try {
                files.keep(id);
            } catch (ApiException e) {
                if ("UPLOAD_GONE".equals(e.getCode())) {   // deleted (a day unsent) at this very moment
                    throw fileGone();
                }
                throw e;
            }
            if (!store.addFile(id, message.id(), t.id(), position++, f.contentType(), f.sizeBytes(), f.name(), null,
                    f.durationSeconds())) {
                throw alreadySent(f);   // sent with another message at the same moment
            }
        }
    }

    private static ApiException fileGone() {
        return ApiException.badRequest("FILE_NOT_FOUND",
                "A file you added is no longer there (files not sent within a day are deleted). Remove it and add it "
                        + "again.");
    }

    private static ApiException alreadySent(FileRefs.FileRef f) {
        String which = f.name() == null ? "A file you added" : "\"" + f.name() + "\"";
        return new ApiException(HttpStatus.CONFLICT, "FILE_ALREADY_SENT",
                which + " was sent already. Remove it and add it again to send it once more.");
    }

    /** The files of these messages as the apps and the admin website show them, by message. */
    Map<UUID, List<MessageFile>> shownFiles(java.util.Collection<UUID> messageIds) {
        Map<UUID, List<TicketStore.MessageFile>> attached = store.filesOf(messageIds);
        FileLinks links = links(attached);
        Map<UUID, List<MessageFile>> out = new HashMap<>();
        attached.forEach((message, files) -> out.put(message, files(files, links)));
        return out;
    }

    /** For our team: which of the removed ones are locked away. */
    private Map<UUID, List<MessageFile>> withLocks(Map<UUID, List<MessageFile>> attached) {
        List<UUID> removed = attached.values().stream().flatMap(List::stream).filter(MessageFile::removed).map(MessageFile::id).toList();
        Set<UUID> locked = removed.isEmpty() ? Set.of() : locks.locked(removed);
        if (!locked.isEmpty()) {
            attached.replaceAll((message, files) -> files.stream().map(f -> locked.contains(f.id()) ? f.lockedAway() : f).toList());
        }
        return attached;
    }

    /** For our team: pictures under links that no browser keeps and that end soon; one may have to be locked a moment later. */
    private Map<UUID, List<MessageFile>> unkept(Map<UUID, List<MessageFile>> attached) {
        List<UUID> pictures = attached.values().stream().flatMap(List::stream).filter(f -> !f.removed() && f.contentType().startsWith("image/"))
                .map(MessageFile::id).toList();
        if (!pictures.isEmpty()) {
            Map<UUID, String> open = files.teamLinks(pictures, false);
            Map<UUID, String> download = files.teamLinks(pictures, true);
            attached.replaceAll((message, of) -> of.stream().map(f -> open.containsKey(f.id()) ? f.under(open.get(f.id()), download.get(f.id())) : f)
                    .toList());
        }
        return attached;
    }

    /** Links (valid at least 15 minutes) for the files still kept: to open (shown kinds) and to download (all). */
    private FileLinks links(Map<UUID, List<TicketStore.MessageFile>> attached) {
        List<TicketStore.MessageFile> kept = attached.values().stream().flatMap(List::stream)
                .filter(f -> f.removedAt() == null).toList();
        if (kept.isEmpty()) {
            return new FileLinks(Map.of(), Map.of());
        }
        List<UUID> shown = kept.stream().filter(f -> !DOWNLOAD_ONLY.equals(f.contentType()))
                .map(TicketStore.MessageFile::fileId).toList();
        return new FileLinks(shown.isEmpty() ? Map.of() : files.links(shown),
                files.downloadLinks(kept.stream().map(TicketStore.MessageFile::fileId).toList()));
    }

    private record FileLinks(Map<UUID, String> open, Map<UUID, String> download) {
    }

    /** A file of a kind we don't show (TicketFileService.DOWNLOAD_ONLY): it is only ever downloaded. */
    static final String DOWNLOAD_ONLY = "application/octet-stream";

    private static List<MessageFile> files(List<TicketStore.MessageFile> of, FileLinks links) {
        if (of == null) {
            return List.of();
        }
        return of.stream().map(f -> {
            String download = links.download().get(f.fileId());
            String open = DOWNLOAD_ONLY.equals(f.contentType()) ? download : links.open().get(f.fileId());
            return new MessageFile(f.fileId(), f.contentType(), f.sizeBytes(), f.name(), open, download,
                    f.removedAt() != null || download == null, f.durationSeconds(), false);
        }).toList();
    }

    static String firstName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        int space = name.strip().indexOf(' ');
        return space > 0 ? name.strip().substring(0, space) : name.strip();
    }

    /**
     * The counts the admin website shows on its menu: my tickets waiting on us, (super admins) Unassigned, and the
     * grievance promise's: not resolved and due within {@value #DUE_DAYS} days of coming in (due soon after
     * {@value #DUE_SOON_DAYS}, overdue after {@value #DUE_DAYS}): a support person's own, a super admin's everyone's.
     */
    @Transactional(readOnly = true)
    public Counts counts(UUID adminId) {
        TeamRole role = requireHandles(adminId);
        Instant now = clock.instant();
        UUID whose = role == TeamRole.SUPER_ADMIN ? null : adminId;
        Instant overdue = now.minus(Duration.ofDays(DUE_DAYS));
        // Small index lookups (asked every 30 seconds by every open admin page), not a count over every ticket
        Instant dueSoon = now.minus(Duration.ofDays(DUE_SOON_DAYS));
        // Call-backs waiting count in Due soon / Overdue by their own due time (the next 10 AM after asking)
        return new Counts(store.openOf(adminId), role == TeamRole.SUPER_ADMIN ? store.unassignedCount() : 0,
                store.unresolvedCreated(whose, dueSoon, overdue)
                        + store.callbacksWaiting(whose, now, false, dueSoon, overdue),
                store.unresolvedCreated(whose, overdue, null) + store.callbacksWaiting(whose, now, true, overdue, null),
                store.toTellOf(whose),
                store.toTellLateOf(whose, now.minus(ACK_WITHIN)),
                store.callbacks(whose, now, false), store.callbacks(whose, now, true));
    }

    /**
     * The grievance promise (Contact page): resolved within this many days of coming in. 7 since December 2026 (the IT Rules
     * cut it from 15 to 7 on 20 February 2026). Counted when read, so every ticket not resolved has it, older ones too.
     */
    public static final int DUE_DAYS = 7;
    /** Past this many days a ticket not resolved shows as due soon. */
    public static final int DUE_SOON_DAYS = 5;

    /**
     * One ticket with its conversation, history and the person's profile (each module's facts about them). Opening
     * it logs PROFILE_VIEWED (once per person per half hour). 404 for a support person when it isn't theirs.
     */
    @Transactional
    public Detail get(UUID adminId, UUID ticketId) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.find(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        Instant now = clock.instant();
        List<ProfileFacts.Section> profile = List.of();
        if (t.requesterId() != null) {
            profile = facts.stream().map(f -> f.about(t.requesterId())).filter(Objects::nonNull)
                    .sorted(Comparator.comparingInt(ProfileFacts.Section::order)).toList();
            if (!store.viewedSince(t.id(), adminId, now.minus(VIEW_LOGGED_FOR))) {
                store.addEvent(t.id(), adminId, "PROFILE_VIEWED", null, now);
            }
        }
        List<TicketMessage> page = store.messagesBefore(t.id(), Long.MAX_VALUE, ADMIN_PAGE + 1);
        boolean older = page.size() > ADMIN_PAGE;
        List<TicketMessage> messages = older ? page.subList(1, page.size()) : page;
        if (!messages.isEmpty() && (adminId.equals(t.assigneeId())
                || (t.assigneeId() == null && role == TeamRole.SUPER_ADMIN))) {
            // Read by whoever holds it (or a super admin opening an Unassigned one): no longer "New message" in the
            // lists until they write again. Someone else looking in leaves it for the holder.
            store.seenBySupport(t.id(), messages.get(messages.size() - 1).seq(), adminId);
        }
        // Only who was signed in when they wrote: an account found by an email's or a phone's number proves nobody's business
        ProfileFacts.Business shop = t.requesterId() == null || t.source() != TicketSource.CUSTOMER && t.source() != TicketSource.PARTNER ? null
                : facts.stream().map(f -> f.business(t.requesterId())).filter(Objects::nonNull).findFirst().orElse(null);
        Optional<TicketMessage> first = store.firstIncoming(t.id());
        List<TicketEvent> events = store.events(t.id());
        Set<UUID> people = new HashSet<>();
        messages.forEach(m -> addIfSet(people, m.authorId()));
        events.forEach(e -> addIfSet(people, e.actorId()));
        addIfSet(people, t.assigneeId());
        addIfSet(people, t.requesterId());
        Map<UUID, String> names = names(people);
        Map<String, Long> emails = store.emailCounts(t.id());
        // A support person's search by this account shows only their own: the count says the same
        long earlier = t.requesterId() == null ? 0 : Math.max(0, (role == TeamRole.SUPPORT
                ? store.countByRequester(t.requesterId(), adminId) : store.countByRequester(t.requesterId())) - 1);
        List<WhatsAppStore.Delivery> deliveries = whatsapp.deliveries(t.id());
        String via = replyVia(t);
        return new Detail(summary(t, names), t.requesterId(), t.requesterEmail(),
                shown(t, messages, first.map(TicketMessage::seq).orElse(null), names, deliveries),
                events.stream().map(e -> new Event(e.event(), e.actorId() == null ? null
                        : names.getOrDefault(e.actorId(), DELETED), e.detail(), e.at())).toList(),
                profile, earlier, emails.getOrDefault("PENDING", 0L), emails.getOrDefault("FAILED", 0L),
                store.lastIncomingSeq(t.id()), t.version(), t.senderVerified(), users.language(t.requesterId()),
                via, whatsAppView(t, deliveries),
                (t.source() == TicketSource.WHATSAPP || t.source() == TicketSource.EMAIL_MANUAL)
                        && t.requesterId() != null,
                t.source() == TicketSource.EMAIL_MANUAL && t.requesterPhone() != null ? t.phoneConfirmed() : null,
                "BY_HAND".equals(via) || t.source() == TicketSource.EMAIL && t.notAcknowledged() ? manualAck(t, first.map(TicketMessage::body).orElse("")) : null, older, shop);
    }

    /** Messages the ticket screen shows at once: the newest; the older ones a page at a time. */
    static final int ADMIN_PAGE = 100;

    /**
     * The messages before {@code before} (a seq), oldest first, at most {@value #ADMIN_PAGE}: "Show older messages". 404
     * as for the ticket itself.
     */
    @Transactional(readOnly = true)
    public MessagePage olderMessages(UUID adminId, UUID ticketId, long before) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.find(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        List<TicketMessage> page = store.messagesBefore(t.id(), before, ADMIN_PAGE + 1);
        boolean older = page.size() > ADMIN_PAGE;
        List<TicketMessage> messages = older ? page.subList(1, page.size()) : page;
        Set<UUID> people = new HashSet<>();
        messages.forEach(m -> addIfSet(people, m.authorId()));
        addIfSet(people, t.requesterId());
        return new MessagePage(shown(t, messages, store.firstIncoming(t.id()).map(TicketMessage::seq).orElse(null),
                names(people), whatsapp.deliveries(t.id())), older);
    }

    /** These messages as the ticket screen shows them: one read each for their files and the visits named. */
    private List<Message> shown(Ticket t, List<TicketMessage> messages, Long firstIn, Map<UUID, String> names,
                                List<WhatsAppStore.Delivery> deliveries) {
        Map<UUID, List<MessageFile>> attached = unkept(withLocks(shownFiles(messages.stream().map(TicketMessage::id).toList())));
        Map<UUID, List<Delivery>> byMessage = new HashMap<>();
        deliveries.stream().filter(d -> d.messageId() != null).forEach(d -> byMessage
                .computeIfAbsent(d.messageId(), k -> new ArrayList<>()).add(Delivery.of(d)));
        Set<UUID> named = new HashSet<>();
        messages.forEach(m -> addIfSet(named, m.bookingId()));
        Map<UUID, SupportVisits.Visit> visited = named.isEmpty() ? Map.of() : visits.findForTeam(named);
        return messages.stream().map(m -> new Message(m.seq(), m.direction(), m.direction().equals("OUT")
                        ? (m.authorId() == null && m.whatsapp() ? OWNER_ON_PHONE
                        : names.getOrDefault(m.authorId(), "Support"))
                        : m.direction().equals("NOTE") ? names.getOrDefault(m.authorId(), DELETED)
                        : notThem(t, m) && m.senderVerified() ? SOMEONE_ELSE : displayName(t, names),
                        m.body(), m.attachments(), m.senderVerified() && !notThem(t, m), m.createdAt(),
                        attached.getOrDefault(m.id(), List.of()), m.whatsapp(),
                        byMessage.getOrDefault(m.id(), List.of()), m.about(), m.aboutApp(),
                        theirs(t, m) && !Objects.equals(firstIn, m.seq()),
                        theirs(t, m) ? movedVia(t, m) : null, m.topic(),
                        m.bookingId() == null ? null : visited.get(m.bookingId()))).toList();
    }

    /**
     * The acknowledgement support copies and sends themselves (BY_HAND): in English, and in their language too when it
     * is known (their account's, or the Indian script their first message is written in). With the whole complaint: what they
     * wrote, or, for a call, what we wrote down; to an address that isn't proven only the question whether they wrote it.
     */
    private List<AckText> manualAck(Ticket t, String firstWords) {
        Instant dueBy = t.dueFrom().plus(Duration.ofDays(DUE_DAYS));
        Language theirs = t.requesterId() != null ? Language.orEnglish(users.language(t.requesterId()))
                : WhatsAppTexts.fromScript(firstWords);
        List<AckText> texts = new ArrayList<>();
        if (t.source() == TicketSource.EMAIL && !t.senderVerified()) {
            for (Language l : Stream.of(Language.EN, TicketEmails.usable(theirs)).distinct().toList()) {
                String text = TicketEmails.manualAckUnproven(t, dueBy, l);
                texts.add(new AckText(l.code(), text, text));
            }
            return texts;
        }
        texts.add(new AckText(Language.EN.code(), TicketEmails.manualAck(t, dueBy, firstWords, Language.EN),
                TicketEmails.manualAckCall(t, dueBy, firstWords, Language.EN)));
        Language usable = TicketEmails.usable(theirs);
        if (usable != Language.EN) {
            texts.add(new AckText(usable.code(), TicketEmails.manualAck(t, dueBy, firstWords, usable),
                    TicketEmails.manualAckCall(t, dueBy, firstWords, usable)));
        }
        return texts;
    }

    /**
     * The acknowledgement to send by hand, in one language.
     * @param language "en", "hi", ...
     * @param text     to send by email (asks them to reply keeping the ticket number in the subject)
     * @param callText for a call or a letter: the ticket number, the day and what we wrote down, without "reply to this
     *                 email"
     */
    public record AckText(String language, String text, String callText) {
    }

    /** Who a message typed in the WhatsApp Business app (an echo) shows as. */
    static final String OWNER_ON_PHONE = "Owner, from the WhatsApp Business app";

    /**
     * Where a reply would go now, as reply() decides: WHATSAPP, EMAIL, APP (an account with no email copy and not on
     * WhatsApp: only My requests and a push), BY_HAND (a ticket made by hand for someone with no account who can't be
     * reached on WhatsApp: the reply is only kept on the ticket, and support emails or calls them), or null (nowhere:
     * their account is deleted, or WhatsApp is off for a number that wrote on WhatsApp with no account).
     */
    private String movedVia(Ticket t, TicketMessage m) {
        // As tellMoved will decide for the new ticket (whatsAppReplyTo): its newest message from them is this one
        if (whatsAppReplyTo(t, m.whatsapp()) != null) {
            return "WHATSAPP";
        }
        if (emailTo(t) != null) {
            return "EMAIL";
        }
        if (t.requesterId() != null && users.isActive(t.requesterId())) {
            return "APP";
        }
        return "BY_HAND";
    }

    private String replyVia(Ticket t) {
        if (whatsAppReplyTo(t) != null) {
            return "WHATSAPP";
        }
        if (emailTo(t) != null) {
            return "EMAIL";
        }
        if (t.requesterId() != null && users.isActive(t.requesterId())) {
            return "APP";
        }
        return byHand(t) ? "BY_HAND" : null;
    }

    /**
     * The address an emailed reply goes to: an account's current verified email (they may have changed it since
     * asking; a WhatsApp ticket of theirs has none of its own), else the address the ticket came from; null for a
     * ticket made by hand (EMAIL_MANUAL: answered on WhatsApp, in the app or by hand, never to an address typed in
     * that nobody proved), and when there is none (an account deleted: both are gone).
     */
    private String emailTo(Ticket t) {
        if (t.source() == TicketSource.EMAIL_MANUAL) {
            return null;
        }
        if (t.requesterId() != null) {
            return users.verifiedEmail(t.requesterId()).orElse(t.requesterEmail());
        }
        return t.requesterEmail();
    }

    /**
     * Whether support answers this one by hand: a ticket made by hand (EMAIL_MANUAL) for someone with no account,
     * whose address or phone is still on the ticket (to email or call them). Asked only when no WhatsApp reply can go
     * to them.
     */
    private static boolean byHand(Ticket t) {
        return t.source() == TicketSource.EMAIL_MANUAL && t.requesterId() == null
                && (t.requesterEmail() != null || t.requesterPhone() != null);
    }

    /** What the ticket screen shows about WhatsApp; null for a ticket nobody wrote on from WhatsApp. */
    private WhatsApp whatsAppView(Ticket t, List<WhatsAppStore.Delivery> deliveries) {
        if (t.requesterPhone() == null && deliveries.isEmpty()) {
            return null;
        }
        Instant last = t.requesterPhone() == null ? null : store.lastWhatsAppIn(t.requesterPhone());
        Instant until = last == null ? null : last.plus(WINDOW);
        long waiting = deliveries.stream().filter(d -> d.status().equals("PENDING") || d.status().equals("HELD"))
                .count();
        long failed = deliveries.stream().filter(d -> d.status().equals("FAILED")).count();
        return new WhatsApp(t.requesterPhone() == null ? null : shownPhone(t.requesterPhone()),
                t.requesterPhone() != null && whatsapp.optedOut(t.requesterPhone()),
                until != null && until.isAfter(clock.instant()) ? until : null,
                !whatsappSettings.replyTemplate().isEmpty(), waiting, failed,
                deliveries.stream().filter(d -> d.messageId() == null).map(Delivery::of).toList());
    }

    /** The acknowledgement a complaint gets within 24 hours of coming in (or of being opened again by them). */
    static final Duration ACK_WITHIN = Duration.ofHours(24);

    /** Meta's customer-service window: free-form messages for 24 hours after the person's newest message. */
    public static final Duration WINDOW = Duration.ofHours(24);

    /** A wa_id as people read it: "+91 98480 12345" for an Indian mobile, else "+" and the digits. */
    static String shownPhone(String wa) {
        if (wa.length() == 12 && wa.startsWith("91")) {
            return "+91 " + wa.substring(2, 7) + " " + wa.substring(7);
        }
        return "+" + wa;
    }

    /**
     * Answers the person (and keeps the answer on the ticket): the ticket then waits on them, or is resolved. It goes
     * on WhatsApp when their newest message came by WhatsApp (to that number; an account's only while it is still the
     * account's phone), or for a ticket made by hand, when they gave a phone WhatsApp can reach; files go as WhatsApp
     * photos, videos and documents. Otherwise by email as before (an account's verified email, else the address an
     * emailed ticket came from; never for a ticket made by hand), and an account also sees it in the app (My requests,
     * and a push). A ticket made by hand for someone with no account who can't be reached on WhatsApp (BY_HAND): the
     * reply is only kept on the ticket, and support sends it by email or a call themselves. 409 NEW_MESSAGE when they wrote again after {@code seenSeq} (read it first); 409 NOT_YOURS
     * when it was given to someone else meanwhile; 409 REQUESTER_GONE when they deleted their account (nowhere to send
     * to); 409 WHATSAPP_OFF for a WhatsApp number with no account while WhatsApp is switched off; 409
     * WHATSAPP_OPTED_OUT for one that asked not to get WhatsApp messages; 400 FILES_NEED_APP for files to someone with
     * no account who isn't answered on WhatsApp (an email address, or a ticket made by hand); 400 VALIDATION_FAILED (1 to 5,000 characters).
     */
    @Transactional
    public Detail reply(UUID adminId, UUID ticketId, long seenSeq, String body, boolean resolve, List<UUID> fileIds) {
        TeamRole role = requireHandles(adminId);
        List<UUID> sent = checkFiles(fileIds);
        String text = MessageText.clean("body", body, sent.isEmpty() ? 1 : 0, REPLY_MAX);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        requireMayAnswer(role, adminId, t);
        String wa = whatsAppReplyTo(t);
        String to = wa != null ? null : emailTo(t);
        boolean byHand = wa == null && to == null && byHand(t);
        if (!byHand && wa == null && to == null && t.requesterId() == null && t.requesterPhone() != null
                && whatsapp.optedOut(t.requesterPhone())) {
            throw new ApiException(HttpStatus.CONFLICT, "WHATSAPP_OPTED_OUT",
                    "They asked not to get WhatsApp messages from us and have no Clozest app, so call them instead.");
        }
        if (!byHand && wa == null && to == null && t.requesterId() == null && t.requesterPhone() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "WHATSAPP_OFF",
                    "They wrote on WhatsApp, which is switched off on the server, so this reply can't reach them.");
        }
        if (!byHand && wa == null && to == null && (t.requesterId() == null || !users.isActive(t.requesterId()))) {
            throw new ApiException(HttpStatus.CONFLICT, "REQUESTER_GONE",
                    "They deleted their account, so there is no address to send a reply to. Close the ticket instead.");
        }
        if (!sent.isEmpty() && t.requesterId() == null && wa == null) {
            throw ApiException.badRequest("FILES_NEED_APP", t.source() == TicketSource.EMAIL_MANUAL
                    ? "They have no Clozest app and this reply doesn't go on WhatsApp, so files can't reach them from "
                    + "here. Attach them to your own email to them."
                    : "They wrote by email and have no Clozest account, so files can't reach them. Describe it in words.");
        }
        if (store.lastIncomingSeq(t.id()) > seenSeq) {
            throw new ApiException(HttpStatus.CONFLICT, "NEW_MESSAGE",
                    "They wrote again while you were typing. Read their new message, then send your reply.");
        }
        Instant now = clock.instant();
        // A super admin answering Unassigned takes it (never their own question)
        UUID assignee = t.assigneeId() == null && !adminId.equals(t.requesterId()) ? adminId : t.assigneeId();
        store.addMessage(t.id(), "OUT", adminId, text, 0, null, true, now);
        TicketMessage ours = store.lastMessage(t.id()).orElseThrow();
        attach(t, adminId, sent);
        store.update(t.id(), resolve ? TicketStatus.RESOLVED : TicketStatus.WAITING, assignee, now,
                resolve ? now : null, now);
        if (!Objects.equals(assignee, t.assigneeId())) {
            store.addEvent(t.id(), adminId, "ASSIGNED", "Taken by " + name(adminId), now);
        }
        String detail = resolve ? "With a reply" : null;
        if (byHand) {
            detail = resolve ? "With a reply kept here, to send by hand (email or call)"
                    : "Kept here, to send by hand (email or call)";
        }
        store.addEvent(t.id(), adminId, resolve ? "RESOLVED" : "REPLIED", detail, now);
        // A reply never clears "Not acknowledged" by itself: support says so with "I've sent the acknowledgement"
        UserDirectory.Person me = users.find(List.of(adminId)).get(adminId);
        // Signed with the support person's name only (never their phone)
        // The files themselves stay in the app (an email link would expire): the email says where they are
        // In the language their account reads (the support person's own words as typed)
        if (wa != null) {
            queueWhatsAppReply(t, wa, ours.id(), text, sent, resolve, me == null ? null : me.name(), now);
        } else if (to != null) {
            Language language = emailLanguage(t);
            String emailed = sent.isEmpty() ? text : (text.isBlank() ? "" : text + "\n\n")
                    + TicketEmails.filesNote(sent.size(), language);
            // "Tell me when one opens", told now: its title was her own first line and is gone (TicketStore.erasePlaces), so not in this either
            Ticket titled = resolve && t.tellMe() ? store.find(t.id()).orElse(t) : t;
            store.queueEmail(t.id(), to, TicketEmails.replySubject(titled, language), TicketEmails.replyBody(t,
                    requesterName(t), emailed, resolve, me == null ? null : me.name(), lastIncoming(t), language),
                    now);
        }
        notifyReplied(t, resolve, now);
        return get(adminId, ticketId);
    }

    /**
     * The WhatsApp number support's reply goes to, or null (then email or the app): their newest message came by
     * WhatsApp, and {@link #whatsAppNumber} allows it (for an account, still its phone: never to someone who may have
     * the old number now).
     */
    private String whatsAppReplyTo(Ticket t) {
        return whatsAppReplyTo(t, store.lastIncomingByWhatsApp(t.id()));
    }

    /** As above, given whether their newest message on it came by WhatsApp (for a ticket about to be made). */
    private String whatsAppReplyTo(Ticket t, boolean lastInByWhatsApp) {
        // A ticket made by hand with a phone confirmed as the sender's own: always there (the phone is the only
        // way back from here). One not confirmed: only once a WhatsApp message from that number named its CLZ number
        boolean confirmed = t.source() == TicketSource.EMAIL_MANUAL && t.phoneConfirmed();
        if (!confirmed && !lastInByWhatsApp) {
            return null;
        }
        return whatsAppNumber(t);
    }

    /**
     * The WhatsApp number messages on this ticket may go to now, or null: WhatsApp is on, the ticket came by WhatsApp
     * (or was made by hand with this phone), the number didn't ask us to stop, and for an account it is
     * still the account's phone.
     */
    private String whatsAppNumber(Ticket t) {
        if (!whatsappSettings.enabled() || t.requesterPhone() == null
                || (t.source() != TicketSource.WHATSAPP && t.source() != TicketSource.EMAIL_MANUAL)
                || whatsapp.optedOut(t.requesterPhone())) {
            return null;
        }
        if (t.requesterId() != null) {
            UserDirectory.Person p = users.find(List.of(t.requesterId())).get(t.requesterId());
            if (p == null || p.phone() == null || !t.requesterPhone().equals("91" + p.phone())
                    || !users.isActive(t.requesterId())) {
                return null;
            }
        }
        return t.requesterPhone();
    }

    /**
     * Queues support's reply on WhatsApp: the words (signed, with the ticket number), then each file as a photo,
     * video or document in the order attached. When the whole text fits a caption (1,024 characters) it is the first
     * file's caption; otherwise it goes first as a text and the files follow without captions. WhatsAppSendJob sends
     * them in this order, as a template first when the 24-hour window has closed. Words over WhatsApp's 4,096
     * characters go as several messages.
     */
    private void queueWhatsAppReply(Ticket t, String wa, UUID messageId, String text, List<UUID> fileIds,
                                    boolean resolve, String agentName, Instant now) {
        Language language = whatsAppLanguage(t.requesterId(), latestIncomingText(t));
        List<String> parts = WhatsAppTexts.reply(t.label(), text, resolve, agentName, language);
        String body = parts.get(0);
        boolean asCaption = !fileIds.isEmpty() && parts.size() == 1 && body.length() <= WhatsAppTexts.CAPTION_MAX;
        if (!asCaption) {
            for (String part : parts) {   // a long reply goes as several messages, in order
                whatsapp.queue(t.id(), messageId, wa, "REPLY", part, null, language.code(), t.label(), "PENDING",
                        now);
            }
        }
        for (int i = 0; i < fileIds.size(); i++) {
            whatsapp.queue(t.id(), messageId, wa, "FILE", asCaption && i == 0 ? body : "", fileIds.get(i),
                    language.code(), t.label(), "PENDING", now);
        }
    }

    /** The person's newest words on the ticket (the script they write in), or "". */
    private String latestIncomingText(Ticket t) {
        return store.lastIncoming(t.id()).map(TicketMessage::body).orElse("");
    }

    /**
     * Resolves without emailing anyone (spam, a mistaken email, a person who deleted their account). 409 NOT_YOURS
     * as for a reply; 409 NEW_MESSAGE when they wrote after {@code seenSeq} (read it first); already resolved: nothing
     * changes.
     */
    @Transactional
    public Detail close(UUID adminId, UUID ticketId, long seenSeq, Long version) {
        TeamRole role = requireHandles(adminId);
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        requireMayAnswer(role, adminId, t);
        // Changed meanwhile (opened again by someone else, given to another): look again first. Older admin pages
        // send no version and are checked only for new messages.
        if (version != null && t.version() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "TICKET_CHANGED",
                    "This ticket changed meanwhile. Check it again, then choose.");
        }
        if (store.lastIncomingSeq(t.id()) > seenSeq) {
            throw new ApiException(HttpStatus.CONFLICT, "NEW_MESSAGE",
                    "They wrote again. Read their new message before closing the ticket.");
        }
        if (t.status() != TicketStatus.RESOLVED) {
            Instant now = clock.instant();
            store.update(t.id(), TicketStatus.RESOLVED,
                    t.assigneeId() == null && !adminId.equals(t.requesterId()) ? adminId : t.assigneeId(),
                    t.lastMessageAt(), now, now);
            store.addEvent(t.id(), adminId, "RESOLVED", "Closed without a reply", now);
        }
        return get(adminId, ticketId);
    }

    /**
     * Super admins: gives the ticket to another support person or super admin (null = Unassigned). 409
     * TICKET_CHANGED when {@code version} isn't the current one (someone changed it meanwhile); 400 NOT_SUPPORT when
     * that person can't hold tickets.
     */
    @Transactional
    public Detail assign(UUID superAdminId, UUID ticketId, long version, UUID assigneeId) {
        requireSuperAdmin(superAdminId);
        assigner.lock();
        requireSuperAdmin(superAdminId);   // again, under the team lock: demoted meanwhile
        if (assigneeId != null && !assigner.mayHold(assigneeId)) {
            throw ApiException.badRequest("NOT_SUPPORT", "That person isn't in support. Choose a support person.");
        }
        if (assigneeId != null && !assigner.mayReceive(assigneeId)) {
            // It would leave them on the customer's next message anyway: say so now
            throw ApiException.badRequest("AWAY", "That person is away. Choose someone who is here.");
        }
        Ticket t = store.lock(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (assigneeId != null && assigneeId.equals(t.requesterId())) {
            throw ApiException.badRequest("OWN_TICKET", "That's their own question: give it to someone else.");
        }
        if (t.version() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "TICKET_CHANGED",
                    "This ticket changed meanwhile. Check it again, then choose.");
        }
        if (!Objects.equals(t.assigneeId(), assigneeId)) {
            Instant now = clock.instant();
            store.reassign(t.id(), assigneeId, now);
            store.addEvent(t.id(), superAdminId, assigneeId == null ? "UNASSIGNED" : "REASSIGNED",
                    (t.assigneeId() == null ? "From Unassigned" : "From " + name(t.assigneeId()))
                            + (assigneeId == null ? " to Unassigned" : " to " + name(assigneeId)), now);
        }
        return get(superAdminId, ticketId);
    }

    /**
     * Super admins: per person who handles tickets (every support person, and anyone else holding some), how many
     * are open, waiting and resolved; and Unassigned's.
     */
    @Transactional(readOnly = true)
    public Stats stats(UUID superAdminId) {
        requireSuperAdmin(superAdminId);
        Map<UUID, Map<TicketStatus, Long>> all = store.countsByAssignee();
        List<UUID> people = new ArrayList<>(users.supportStaff());
        all.keySet().stream().filter(Objects::nonNull).filter(id -> !people.contains(id)).sorted().forEach(people::add);
        Map<UUID, String> found = names(people);
        Set<UUID> support = new HashSet<>(users.supportStaff());
        List<PersonStats> rows = people.stream().map(id -> {
            Map<TicketStatus, Long> c = all.getOrDefault(id, Map.of());
            return new PersonStats(id, found.getOrDefault(id, DELETED),
                    support.contains(id), c.getOrDefault(TicketStatus.OPEN, 0L),
                    c.getOrDefault(TicketStatus.WAITING, 0L), c.getOrDefault(TicketStatus.RESOLVED, 0L));
        }).toList();
        Map<TicketStatus, Long> nobody = all.getOrDefault(null, Map.of());
        return new Stats(rows, nobody.getOrDefault(TicketStatus.OPEN, 0L) + nobody.getOrDefault(TicketStatus.WAITING, 0L));
    }

    // ---------- helpers ----------

    /** A ticket just made, tagged Pro when its requester is someone (owner, helper, barber) of a salon on Pro. */
    private Ticket tagged(Ticket t) {
        return t.requesterId() != null && fromProSalon(t.requesterId()) ? store.tagPro(t) : t;
    }

    /** Whether this person is someone of a salon on Pro now. */
    public boolean fromProSalon(UUID userId) {
        return memberships.find(userId).filter(m -> "SALON".equals(m.shopType()))
                .map(m -> proSalons.stream().anyMatch(p -> p.pro(m.shopId()))).orElse(false);
    }

    private TeamRole requireHandles(UUID adminId) {
        TeamRole role = users.teamRole(adminId);
        if (!role.handlesTickets()) {
            throw ApiException.notFound("Page");
        }
        return role;
    }

    private void requireSuperAdmin(UUID userId) {
        TeamRole role = requireHandles(userId);
        if (role != TeamRole.SUPER_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
        }
    }

    private static void requireMayAnswer(TeamRole role, UUID adminId, Ticket t) {
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_YOURS",
                    "This ticket was given to someone else meanwhile.");
        }
    }

    private Summary summary(Ticket t, Map<UUID, String> names) {
        return summary(t, names, null);
    }

    private Summary summary(Ticket t, Map<UUID, String> names, TicketStore.Preview preview) {
        return new Summary(t.id(), t.label(), t.subject(), t.status(), t.source(), displayName(t, names),
                t.assigneeId(), t.assigneeId() == null ? null : names.getOrDefault(t.assigneeId(), DELETED),
                t.createdAt(), t.lastMessageAt(), t.requesterPhone() == null ? null : shownPhone(t.requesterPhone()),
                t.status() == TicketStatus.RESOLVED || t.noDay() ? null
                        : t.callbackWaiting() && t.callbackDueAt() != null ? t.callbackDueAt()
                        : t.dueFrom().plus(Duration.ofDays(DUE_DAYS)),
                t.notAcknowledged(), t.reopenedAt(), preview == null ? null : preview.body(),
                preview == null || preview.body() == null ? null : preview.direction(),
                preview != null && preview.unread(),
                preview == null || preview.authorId() == null || !"OUT".equals(preview.direction()) ? null
                        : names.getOrDefault(preview.authorId(), "Support"),
                preview == null || !"OUT".equals(preview.direction()) ? null : preview.authorId(),
                // "Tell them yourself": by when the acknowledgement is due (24 hours from when it came in or was
                // opened again by them), while it isn't sent
                t.notAcknowledged() ? t.dueFrom().plus(ACK_WITHIN) : null, t.pro(), t.callbackAt(), t.callbackDoneAt(),
                callbackDue(t), t.topic());
    }

    /** Summaries for a list page, each with its newest message and unread mark (one query for the page). */
    private List<Summary> summaries(List<Ticket> tickets, Map<UUID, String> names) {
        Map<UUID, TicketStore.Preview> previews = store.previews(tickets.stream().map(Ticket::id).toList(), PREVIEW);
        Set<UUID> authors = new HashSet<>();
        previews.values().forEach(p -> addIfSet(authors, p.authorId()));
        authors.removeAll(names.keySet());
        Map<UUID, String> all = new HashMap<>(names);
        if (!authors.isEmpty()) {
            all.putAll(names(authors));
        }
        return tickets.stream().map(t -> summary(t, all, previews.get(t.id()))).toList();
    }

    /**
     * The account's name; an unknown sender's display name (email, or WhatsApp profile name), address or WhatsApp
     * number; "Deleted account" once forgotten.
     */
    private static String displayName(Ticket t, Map<UUID, String> names) {
        if (t.requesterId() != null) {
            return names.getOrDefault(t.requesterId(), DELETED);
        }
        if (t.requesterName() != null) {
            return t.requesterName();
        }
        if (t.requesterEmail() != null) {
            return t.requesterEmail();
        }
        return t.requesterPhone() == null ? DELETED : shownPhone(t.requesterPhone());
    }

    /**
     * The person's latest message, quoted under our reply so they remember what it was about; null when it came from
     * a sender we couldn't prove (never sent on to the real person's inbox).
     */
    private String lastIncoming(Ticket t) {
        return store.lastIncoming(t.id()).filter(m -> m.senderVerified() && !notThem(t, m)).map(TicketMessage::body)
                .orElse(null);
    }

    /**
     * An email on an account's ticket that isn't written as the account's: from an address they gave up (someone
     * else verified it since), or one we couldn't prove. Never shown or quoted as theirs.
     */
    private static boolean notThem(Ticket t, TicketMessage m) {
        return m.direction().equals("IN") && t.requesterId() != null && m.authorId() == null;
    }

    /** The language of our emails to them: their account's (users.language); English with none or no account. */
    private Language emailLanguage(Ticket t) {
        return t.requesterId() == null ? Language.EN : Language.orEnglish(users.language(t.requesterId()));
    }

    /** The name to greet the person with in our emails (null: just "Hi,"). */
    private String requesterName(Ticket t) {
        if (t.requesterId() != null) {
            UserDirectory.Person p = users.find(List.of(t.requesterId())).get(t.requesterId());
            return p == null ? null : p.name();
        }
        return t.requesterName();
    }

    private Map<UUID, String> names(List<Ticket> tickets) {
        Set<UUID> ids = new HashSet<>();
        tickets.forEach(t -> {
            addIfSet(ids, t.assigneeId());
            addIfSet(ids, t.requesterId());
        });
        return names(ids);
    }

    /** Name (or phone) of each live person; a deleted account (no name, no phone) is left out: shown as DELETED. */
    private Map<UUID, String> names(java.util.Collection<UUID> ids) {
        Map<UUID, String> out = new HashMap<>();
        users.find(ids).forEach((id, p) -> {
            String shown = p.name() != null ? p.name() : p.phone();
            if (shown != null) {
                out.put(id, shown);
            }
        });
        return out;
    }

    private String name(UUID userId) {
        return names(List.of(userId)).getOrDefault(userId, DELETED);
    }

    private static void addIfSet(Set<UUID> ids, UUID id) {
        if (id != null) {
            ids.add(id);
        }
    }

    /** What happened to a support email. */
    public enum Received {
        CREATED, ADDED, DUPLICATE, IGNORED
    }

    /** @param sentTo the verified email the acknowledgement goes to */
    public record Created(UUID id, String number, String sentTo) {
    }

    /**
     * @param requester who asked: the account's name, an unknown sender's name or address, or "Deleted account"
     * @param assigneeName null when Unassigned
     * @param requesterPhone the WhatsApp number it came from ("+91 98480 12345"), or null
     * @param dueBy        when the grievance promise says it is resolved by ({@value #DUE_DAYS} days after it came);
     *                     null once resolved, and for a "Tell me when one opens" we answered ({@link Ticket#noDay})
     * @param notAcknowledged the "we've got it" (email or WhatsApp) was skipped, cancelled or not delivered
     * @param reopenedAt   when it was last opened again after a resolve (its dueBy counts from here); null: never
     * @param preview      the newest message's first {@value #PREVIEW} characters (lists and search; null on a
     *                     ticket's own page and when it has none)
     * @param previewFrom  who wrote that message: IN (them), OUT (support) or NOTE; null with no preview
     * @param unread       they wrote after the person holding it last opened it (or a super admin opened an
     *                     Unassigned one); nobody has yet
     * @param previewBy    who wrote support's newest message (their name); null when the newest isn't ours
     * @param previewById  that support person's id (the admin shows "You:" for one's own)
     * @param pro          it came from someone of a salon on Pro (priority support: "We reply to Pro salons first")
     * @param callbackAt   a "Call me back": when they asked (call their sign-in number); null for other tickets
     * @param callbackDoneAt when support marked it called; null while it waits
     * @param callbackDueAt when the call-back is due (the stored due time, the next 10 AM after asking; an older one
     *                      without it: when asked, so due at once, as CallbackService and the counts take it); null
     *                      for other tickets
     * @param topic        the quick choice last tapped in the support chat; null for none
     */
    public record Summary(UUID id, String number, String subject, TicketStatus status, TicketSource source,
                          String requester, UUID assigneeId, String assigneeName, Instant createdAt,
                          Instant lastMessageAt, String requesterPhone, Instant dueBy, boolean notAcknowledged,
                          Instant reopenedAt, String preview, String previewFrom, boolean unread, String previewBy,
                          UUID previewById, Instant tellBy, boolean pro, Instant callbackAt, Instant callbackDoneAt,
                          Instant callbackDueAt, SupportTopic topic) {
    }

    /** A call-back's due time as the backend takes it: its stored one, else when asked (due at once). */
    static Instant callbackDue(Ticket t) {
        return t.callbackAt() == null ? null : t.callbackDueAt() != null ? t.callbackDueAt() : t.callbackAt();
    }

    /**
     * @param requesterId    their account (null for an unknown sender)
     * @param requesterEmail where replies go (null once they deleted their account)
     * @param profile        what each module knows about them (empty for an unknown sender)
     * @param earlierTickets other tickets from the same account
     * @param emailsWaiting  our emails not sent yet (tried again for a while)
     * @param emailsFailed   our emails that could not be sent (tell them some other way)
     * @param lastIncomingSeq send it back with a reply (409 NEW_MESSAGE if they wrote after it)
     * @param version        send it back with an assignment
     * @param senderVerified false when the first email's From couldn't be proven: confirm who it is before acting
     * @param requesterLanguage the language their account reads ("hi", "te", ...: users.language); null when they
     *                       chose none (English) or have no account
     * @param replyVia       where a reply goes now: WHATSAPP (their newest message came by WhatsApp, or a ticket made
     *                       by hand gave a phone WhatsApp can reach), EMAIL, APP (only in their app), BY_HAND
     *                       (kept on the ticket only: support emails or calls them), or null (nowhere: close it)
     * @param whatsapp       the WhatsApp side (the number, the 24-hour window, what wasn't delivered); null when
     *                       nobody wrote on it from WhatsApp
     * @param matchedByWhatsApp the profile shown is the account with this phone number: matched by the number alone
     *                       (the person never signed in to ask): the WhatsApp number they wrote from, or the phone
     *                       given in an email support made into a ticket
     * @param phoneConfirmed for a ticket made by hand with a phone: whether support confirmed it is the sender's
     *                       own (false: not linked to any account, nothing sent to it until a WhatsApp from it
     *                       names the ticket's CLZ number); null otherwise
     * @param olderMessages  there are messages before the ones here (GET /{id}/messages?before= the first one's seq)
     * @param manualAck      for BY_HAND, and for an email from an address that isn't proven until it is acknowledged: the acknowledgement to copy and send (English first, then their language
     *                       when known); null otherwise
     * @param requesterShop  the business of who wrote, signed in to an app of ours; null for a customer without one, for an email, WhatsApp
     *                       or a ticket made by hand. Links and decisions about a salon go by this, never by the profile's text
     */
    public record Detail(Summary ticket, UUID requesterId, String requesterEmail, List<Message> messages,
                         List<Event> events, List<ProfileFacts.Section> profile, long earlierTickets,
                         long emailsWaiting, long emailsFailed, long lastIncomingSeq, long version,
                         boolean senderVerified, String requesterLanguage, String replyVia, WhatsApp whatsapp,
                         boolean matchedByWhatsApp, Boolean phoneConfirmed, List<AckText> manualAck,
                         boolean olderMessages, ProfileFacts.Business requesterShop) {
        public Detail {
            manualAck = manualAck == null ? null : List.copyOf(manualAck);
            messages = List.copyOf(messages);
            events = List.copyOf(events);
            profile = List.copyOf(profile);
        }
    }

    /** A page of older messages, oldest first. @param olderMessages there are more before them */
    public record MessagePage(List<Message> messages, boolean olderMessages) {
        public MessagePage {
            messages = List.copyOf(messages);
        }
    }

    /**
     * @param direction IN (from the person), OUT (our reply) or NOTE (support's internal note: an email from another
     *                  address about this ticket; never shown to them nor sent)
     * @param senderVerified false for an email whose From couldn't be proven (it may not be from them)
     * @param about     the app screen it was written from (a key such as "bookings"; the admin shows "Opened from:
     *                  bookings"); null otherwise
     * @param movable   "Move to a new ticket" may be offered: their own message (an account's, or proven), not the
     *                  first one
     * @param topic     the quick choice tapped in the support chat; null for none
     * @param visit     the visit they picked with it (their own booking); null for none
     * @param moveVia   how they'd be told it moved: WHATSAPP, EMAIL (and their app), APP or BY_HAND; null when not theirs
     */
    public record Message(long seq, String direction, String author, String body, int attachments,
                          boolean senderVerified, Instant at, List<MessageFile> files, boolean whatsapp,
                          List<Delivery> whatsappDeliveries, String about, String aboutApp, boolean movable,
                          String moveVia, SupportTopic topic, SupportVisits.Visit visit) {
        public Message {
            files = List.copyOf(files);
            whatsappDeliveries = List.copyOf(whatsappDeliveries);
        }
    }

    /**
     * A ticket's WhatsApp side, for the ticket screen.
     * @param phone           the number they wrote from ("+91 98480 12345"), shown for every WhatsApp ticket; null
     *                        once their account was deleted
     * @param optedOut        the number asked not to get WhatsApp messages from us (STOP, or support set it)
     * @param windowOpenUntil until when a reply goes as a normal message (Meta's 24 hours from their newest WhatsApp
     *                        message); null: closed, so the template goes first and the reply when they answer it
     * @param templateReady   the template for replies outside the window is set (WHATSAPP_TEMPLATE_REPLY)
     * @param waiting         WhatsApp messages not sent yet (queued, or held until they write again)
     * @param failed          not delivered (each has Try again)
     * @param other           the messages not tied to a reply (the "Got it" acknowledgement)
     */
    public record WhatsApp(String phone, boolean optedOut, Instant windowOpenUntil, boolean templateReady,
                           long waiting, long failed, List<Delivery> other) {
        public WhatsApp {
            other = List.copyOf(other);
        }
    }

    /**
     * One WhatsApp message we sent or will send.
     * @param kind   ACK ("Got it"), REPLY (the words) or FILE
     * @param status PENDING, HELD (waiting for them to answer the template), SENT, DELIVERED, READ, FAILED (Try
     *               again: POST .../whatsapp/{id}/retry) or CANCELLED
     * @param error  why it failed: META_ and Meta's code, HTTP_ and a status, NO_ANSWER, TEMPLATE_MISSING...
     */
    public record Delivery(UUID id, String kind, UUID fileId, String status, String error, Instant sentAt) {
        static Delivery of(WhatsAppStore.Delivery d) {
            return new Delivery(d.id(), d.kind(), d.fileId(), d.status(), d.error(), d.sentAt());
        }
    }

    /**
     * A file on a message: a photo, video or PDF (shown), or any other kind ({@code application/octet-stream}: only
     * downloaded).
     * @param url         a link that opens it for at least 15 minutes (for a file of a kind we don't show, the
     *                    download link); null once removed
     * @param downloadUrl a link that saves it under its name; null once removed
     * @param removed     deleted (6 months after the ticket was resolved or last written on, or the account deleted)
     * @param durationSeconds how long a voice message plays; null for every other file
     * @param locked      for our team only: removed because nobody may see it any more, and kept
     */
    public record MessageFile(UUID id, String contentType, long sizeBytes, String name, String url, String downloadUrl,
                              boolean removed, Integer durationSeconds, boolean locked) {

        MessageFile under(String link, String download) {
            return new MessageFile(id, contentType, sizeBytes, name, link, download, removed, durationSeconds, locked);
        }

        MessageFile lockedAway() {
            return new MessageFile(id, contentType, sizeBytes, name, null, null, true, durationSeconds, true);
        }
    }

    /** @param actor null for the system */
    public record Event(String event, String actor, String detail, Instant at) {
    }

    /**
     * @param dueSoon not resolved, in {@value #DUE_SOON_DAYS} to {@value #DUE_DAYS} days of coming in
     * @param overdue not resolved after {@value #DUE_DAYS} days
     * @param toTell  with something support must still tell them by hand (not acknowledged, or nothing reaches them
     *                to say their message moved), resolved ones too until support says they did, or the person is
     *                forgotten: the "Tell them yourself" view
     * @param toTellLate of toTell, those past their 24 hours from coming in or being opened again by the person,
     *                   resolved ones included (the admin's count turns red)
     */
    /**
     * @param callbacksWaiting call-backs not marked called, on tickets not resolved (the same people's as the rest)
     * @param callbacksOverdue those of them due by now (callbackDueAt: an older one without a stored due time is due
     *                         at once)
     */
    public record Counts(long mineOpen, long unassigned, long dueSoon, long overdue, long toTell, long toTellLate,
                         long callbacksWaiting, long callbacksOverdue) {
    }

    /**
     * @param moved  how many went to someone else
     * @param stayed how many open ones they still hold (nobody else could take them: their own question, or nobody
     *               else is in support)
     */
    public record Moved(int moved, long stayed) {
    }

    /**
     * A ticket as the person who asked sees it.
     * @param status      OPEN (with us), WAITING (we answered), RESOLVED
     * @param lastReplyAt when support last wrote on it (null: not yet). A reply that also resolved the ticket counts:
     *                    the apps mark a request answered when this is newer than what the person has read, as the
     *                    status alone (WAITING) misses a reply-and-resolve. The person's own messages never change it.
     * @param source where it came from: CUSTOMER or PARTNER (that app), WHATSAPP, EMAIL or EMAIL_MANUAL (by hand);
     *               the apps preselect only their own app's (added after lastReplyAt: older apps ignore it)
     * @param dueBy  when the grievance promise says it is resolved by ({@value #DUE_DAYS} days after it came in, or after it was last
     *               opened again); null once resolved
     */
    public record MyTicket(UUID id, String number, String subject, TicketStatus status, Instant createdAt,
                           Instant lastMessageAt, Instant lastReplyAt, TicketSource source, Instant dueBy,
                           Instant resolvedAt, boolean canAdd) {
        /**
         * @param now for {@code canAdd}: open, or resolved within {@link #CLOSED_AFTER} (writing opens it again);
         *            later a new request instead (409 TICKET_CLOSED). The 3-a-day reopen limit is only known on the
         *            add itself (429 TOO_MANY_REOPENS).
         */
        static MyTicket of(Ticket t, Instant lastReplyAt, Instant now) {
            boolean resolved = t.status() == TicketStatus.RESOLVED;
            return new MyTicket(t.id(), t.label(), t.subject(), t.status(), t.createdAt(), t.lastMessageAt(),
                    lastReplyAt, t.source(), resolved || t.noDay() ? null : t.dueFrom().plus(Duration.ofDays(DUE_DAYS)),
                    resolved ? t.resolvedAt() : null,
                    !resolved || (t.resolvedAt() != null && !t.resolvedAt().isBefore(now.minus(CLOSED_AFTER))));
        }
    }

    /**
     * @param movedTo where some of their messages on it were moved (new tickets of theirs), oldest first: the app
     *                shows "Moved to CLZ-…" in the conversation at that time
     */
    public record MyDetail(MyTicket ticket, List<MyMessage> messages, List<TicketStore.MovedOut> movedTo) {
        public MyDetail {
            messages = List.copyOf(messages);
            movedTo = List.copyOf(movedTo);
        }
    }

    /**
     * @param fromSupport our reply (true) or theirs
     * @param supportName the support person's first name on our replies (null when unknown)
     */
    public record MyMessage(long seq, boolean fromSupport, String supportName, String body, int attachments,
                            Instant at, List<MessageFile> files) {
        public MyMessage {
            files = List.copyOf(files);
        }
    }

    public record Stats(List<PersonStats> people, long unassigned) {
        public Stats {
            people = List.copyOf(people);
        }
    }

    /** @param support false for a super admin holding tickets */
    public record PersonStats(UUID userId, String name, boolean support, long open, long waiting, long resolved) {
    }
}
