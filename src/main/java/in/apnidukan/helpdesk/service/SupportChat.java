package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.SupportVisits;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.helpdesk.domain.SupportTopic;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.domain.TicketStatus;
import in.apnidukan.helpdesk.repo.SupportChatStore;
import in.apnidukan.helpdesk.repo.SupportChatStore.ChatRow;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.service.TicketService.MessageFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * "Chat with Clozest support", one conversation per person in both apps, over the helpdesk's tickets: the person never
 * picks or sees a ticket to write. The first message makes one by itself; while it isn't resolved every message goes
 * into it; resolved, a message within 7 days opens it again, and a later one makes a new one, all in the same
 * conversation. Our team answers as any ticket on the admin website, and a person reads every case: nothing here decides
 * anything about a salon. Nobody needs an email or a name to write.
 *
 * <p><b>Two messages at the same moment</b> (two phones, a double tap, two servers): which ticket a message goes to is
 * decided under the person's lock, so they can never start two; the app's own id of a message makes the same send
 * twice one message (also a unique index, V258). The locks are the helpdesk's, in its order (TicketAssigner): a message
 * on a ticket somebody in support holds takes only shared ones, so people writing never wait on each other.
 */
@Service
public class SupportChat {

    /** So many open "Tell me when one opens" of one person; one more is added to the newest. */
    static final int TELL_ME_OPEN = 3;
    /** Messages one person may write in an hour, here and on "My requests" together: a fast talker, not a script. */
    static final int PER_HOUR = 60;
    /** ...and in 24 hours; fewer for someone whose email we don't know (a number alone costs a script little). */
    static final int PER_DAY = 150;
    static final int PER_DAY_NO_EMAIL = 100;
    /** Calls a minute, reading and writing together (an open chat asks for what is new every few seconds). */
    static final int CALLS_PER_MINUTE = 120;
    /** A page of the conversation; and the most a screen that stayed open is given at once. */
    static final int PAGE = 30;
    static final int NEWER_PAGE = 100;
    /**
     * A screen asking for what is new gets the last few of this person's own conversation again: a message that took
     * its number a moment earlier than another can become visible a moment after it. Counted in their messages, never
     * in numbers (everybody's messages share those). The app keeps each number once.
     */
    static final int OVERLAP = 5;
    /** The most lines between the messages of one page. */
    static final int TURNS = 200;
    /** Unread answers are counted up to this ("99+" in the apps). */
    static final int UNREAD_MAX = 100;
    static final int PREVIEW = 120;
    private static final Instant ALWAYS = Instant.parse("9999-01-01T00:00:00Z");
    private static final Logger log = LoggerFactory.getLogger(SupportChat.class);

    private final SupportChatStore chat;
    private final TicketStore store;
    private final TicketService tickets;
    private final TicketAssigner assigner;
    private final UserDirectory users;
    private final SupportVisits visits;
    private final RateLimiter limits;
    private final Clock clock;

    public SupportChat(SupportChatStore chat, TicketStore store, TicketService tickets, TicketAssigner assigner,
                       UserDirectory users, SupportVisits visits, RateLimiter limits, Clock clock) {
        this.chat = chat;
        this.store = store;
        this.tickets = tickets;
        this.assigner = assigner;
        this.users = users;
        this.visits = visits;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * 429 TOO_MANY_REQUESTS past {@value #CALLS_PER_MINUTE} calls a minute (reading one of "My requests" counts too).
     * Called before any transaction. While Redis doesn't answer everyone is let through, as the salons' pages do:
     * someone who needs help is never turned away for it, and what they may write is limited in the database anyway.
     */
    public void requireCalm(UUID userId) {
        String key = "support-chat:" + userId;
        try {
            if (!limits.tryHit(key, CALLS_PER_MINUTE, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many tries. Wait a few seconds and try again.").retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the support chat's count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    /**
     * A page of the conversation, oldest message first.
     * @param before the 30 before this number; null: the newest 30
     * @param after  at most 100 after this number, for a screen that stays open (a few already given may come again);
     *               not with before (400 VALIDATION_FAILED)
     */
    @Transactional(readOnly = true)
    public ChatView read(UUID userId, Long before, Long after) {
        if (before != null && after != null) {
            throw invalid("after", "send before or after, not both");
        }
        int page = after == null ? PAGE : NEWER_PAGE;
        // One more than the page: whether there is another
        List<ChatRow> rows = after != null ? chat.after(userId, after, page + 1)
                : chat.before(userId, before == null ? Long.MAX_VALUE : before, page + 1);
        boolean more = rows.size() > page;
        if (more) {
            rows = after != null ? rows.subList(0, page) : rows.subList(1, rows.size());
        }
        if (after != null && after < Long.MAX_VALUE) {
            rows = Stream.concat(chat.before(userId, after + 1, OVERLAP).stream(), rows.stream()).toList();
        }
        Instant now = clock.instant();
        return new ChatView(shown(rows), more, request(userId, now), turns(userId, rows, before, after != null && more));
    }

    private RequestView request(UUID userId, Instant now) {
        return chat.current(userId, Instant.EPOCH).flatMap(store::find).map(t -> RequestView.of(t, now)).orElse(null);
    }

    /**
     * The lines between the messages of this page ("Solved", "Opened again", "A new request"): from its first message up
     * to the one after its last. Every turn belongs to one page when reading back; a screen that stays open may be given
     * one again, placed anew.
     * @param cut more messages follow this page: what happened after its last one comes with them
     */
    private List<EventView> turns(UUID userId, List<ChatRow> rows, Long before, boolean cut) {
        if (rows.isEmpty()) {
            return List.of();
        }
        ChatRow next = before == null ? null : chat.after(userId, before - 1, 1).stream().findFirst().orElse(null);
        ChatRow last = rows.get(rows.size() - 1);
        Instant to = cut ? last.at() : next == null ? ALWAYS : next.at();
        List<ChatRow> placed = new ArrayList<>(rows);
        if (next != null) {
            placed.add(next);
        }
        return chat.turns(userId, rows.get(0).at(), to, TURNS).stream().filter(e -> !e.theFirst()).map(e -> {
            boolean solved = e.event().equals("RESOLVED");
            // What opened a request is the message of that moment: the line stands above it. A solve stands below the answer
            Long above = placed.stream().filter(r -> solved ? r.at().isAfter(e.at()) : !r.at().isBefore(e.at()))
                    .findFirst().map(ChatRow::seq).orElse(null);
            return new EventView(e.id(), solved ? EventType.SOLVED : e.event().equals("CREATED") ? EventType.NEW_REQUEST
                    : EventType.REOPENED, Ticket.label(e.number()), e.at(), above);
        }).toList();
    }

    /**
     * The chat in short, for the home page and the "Help" page: how many of support's answers they haven't read, the
     * newest one, and the request. Who never opened the chat since this is kept: only answers of the last 7 days count.
     */
    @Transactional(readOnly = true)
    public StateView state(UUID userId) {
        Instant now = clock.instant();
        SupportChatStore.Read read = chat.read(userId);
        int unread = chat.unread(userId, read.seq(), read.said() ? Instant.EPOCH : now.minus(TicketService.CLOSED_AFTER),
                UNREAD_MAX);
        LastReply last = chat.lastReply(userId).map(r -> shown(List.of(r)).get(0)).map(m -> new LastReply(m.seq(),
                m.supportName(), MessageText.subjectFrom(m.body(), PREVIEW), m.at(), !m.files().isEmpty())).orElse(null);
        return new StateView(unread, read.seq(), last, request(userId, now));
    }

    /**
     * They have read up to this message, on any of their phones. Never moves back; past their newest message it is that
     * one (an answer that comes later is never read before it exists).
     */
    @Transactional
    public StateView markRead(UUID userId, long seq) {
        List<ChatRow> newest = chat.before(userId, Long.MAX_VALUE, 1);
        if (!newest.isEmpty() && seq > 0) {
            chat.markRead(userId, Math.min(seq, newest.get(0).seq()), clock.instant());
        }
        return state(userId);
    }

    /**
     * Writes a message (see the class). In this order: 400 VALIDATION_FAILED; 404 BOOKING_NOT_FOUND (not their own
     * booking, whether or not it exists); the same send again: the message already saved ({@code REPEATED}); 429
     * TOO_MANY_MESSAGES with Retry-After past 60 an hour or 150 a day (100 without a verified email); 400 FILE_NOT_FOUND, 409 FILE_ALREADY_SENT.
     */
    @Transactional
    public Sent write(UUID userId, Message in) {
        if (in.app() != TicketSource.CUSTOMER && in.app() != TicketSource.PARTNER) {
            throw invalid("app", "must be CUSTOMER or PARTNER");
        }
        List<UUID> files = TicketService.checkFiles(in.fileIds());
        String screen = TicketService.about(in.about());
        // With files the words may be left out (a voice message says it itself)
        String text = MessageText.clean("message", in.message(), files.isEmpty() ? 1 : 0, TicketService.MESSAGE_MAX);
        requireTopicOfTheApp(in);
        requireVisitAllowed(in);
        if (in.bookingId() != null && visits.ofCustomer(userId, in.bookingId()).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND", "No such booking.");
        }
        // Before any lock: a repeated send and a script past its limits never wait on, or hold up, anyone. Both are
        // looked at again under the person's lock, where they are decided
        Optional<ChatRow> saved = chat.byClientId(userId, in.clientMessageId());
        if (saved.isPresent()) {
            return sent(Outcome.REPEATED, saved.get(), clock.instant());
        }
        int perDay = perDay(users, userId);
        requireRoom(userId, perDay, clock.instant());
        // Only a message that may need somebody given to it takes the helpdesk-wide lock (as TicketService.addToMine)
        boolean tellMe = in.app() == TicketSource.CUSTOMER && TicketService.TELL_ME.equals(screen);
        // Nothing in it to answer: the app has said that we write when a salon opens
        boolean noAnswer = tellMe && in.readyWords() && files.isEmpty();
        Optional<Ticket> seen = goesTo(userId, tellMe, clock.instant());
        boolean mayAssign = seen.isEmpty() || !assigner.mayReceive(seen.get().assigneeId());
        if (mayAssign) {
            assigner.lock();
        } else {
            assigner.lockTeam();
        }
        store.lockPerson(userId);
        Instant now = clock.instant();   // after the locks: never earlier than a message saved while we waited
        Optional<ChatRow> again = chat.byClientId(userId, in.clientMessageId());
        if (again.isPresent()) {
            return sent(Outcome.REPEATED, again.get(), now);
        }
        // Asked of the database again, not of what this transaction read before it waited: deleted meanwhile
        if (!users.lockIfActive(userId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first.");
        }
        requireRoom(userId, perDay, now);
        Ticket t = goesTo(userId, tellMe, now).flatMap(x -> store.lock(x.id())).orElse(null);
        Outcome outcome;
        if (t == null) {
            if (!mayAssign) {
                // Its ticket went a moment ago (its 7 days ran out while we waited): sent again, it starts a new one
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                        "We're having a short problem. Try again in a few seconds.").retryAfter(1);
            }
            String email = users.verifiedEmail(userId).orElse(null);
            // Its title is her first line: the place stands further down
            t = noAnswer ? tickets.openAnswered(title(in, firstLine(text)), userId, email, text, screen, now)
                    : tickets.open(in.app(), title(in, tellMe ? firstLine(text) : text), userId, email, null, text, 0, null, true, screen, now);
            if (tellMe) {
                store.tellMe(t.id(), noAnswer);
            }
            outcome = Outcome.STARTED;
        } else {
            outcome = t.status() == TicketStatus.RESOLVED ? Outcome.REOPENED : Outcome.ADDED;
            tickets.addFromChat(t, userId, text, screen, now);
            if (noAnswer && t.noDay()) {
                store.tellMe(t.id(), true);   // another place: still nothing to answer
            }
        }
        UUID message = store.lastMessage(t.id()).orElseThrow().id();
        chat.describe(t.id(), message, in.clientMessageId(), in.app().name(), in.topic(), in.bookingId());
        tickets.attach(t, userId, files);
        return sent(outcome, chat.byClientId(userId, in.clientMessageId()).orElseThrow(), now);
    }

    private static String firstLine(String text) {
        int end = text.indexOf('\n');
        return end <= 0 ? text : text.substring(0, end);
    }

    /** "Tell me when one opens" is a request of its own (up to {@link #TELL_ME_OPEN} open ones); anything else goes on as before. */
    private Optional<Ticket> goesTo(UUID userId, boolean tellMe, Instant now) {
        return tellMe ? chat.tellMeToAddTo(userId, TELL_ME_OPEN).flatMap(store::find) : current(userId, now);
    }

    /** Not resolved, or resolved within 7 days. */
    private Optional<Ticket> current(UUID userId, Instant now) {
        return chat.current(userId, now.minus(TicketService.CLOSED_AFTER)).flatMap(store::find);
    }

    /** "Problem with a salon" is a customer's choice, "My salon or plan" a salon's. */
    private static void requireTopicOfTheApp(Message in) {
        if (in.topic() == SupportTopic.SALON_PROBLEM && in.app() != TicketSource.CUSTOMER
                || in.topic() == SupportTopic.MY_SALON && in.app() != TicketSource.PARTNER) {
            throw invalid("topic", "SALON_PROBLEM only from the customer app, MY_SALON only from the partner app");
        }
    }

    /** A visit goes with "My booking" or "Problem with a salon", from the app people book in. */
    private static void requireVisitAllowed(Message in) {
        if (in.bookingId() != null && (in.app() != TicketSource.CUSTOMER
                || (in.topic() != SupportTopic.BOOKING && in.topic() != SupportTopic.SALON_PROBLEM))) {
            throw invalid("bookingId", "only with the topic BOOKING or SALON_PROBLEM, from the customer app");
        }
    }

    private void requireRoom(UUID userId, int perDay, Instant now) {
        Instant hour = chat.fullSince(userId, now.minus(Duration.ofHours(1)), PER_HOUR);
        if (hour != null) {
            throw enough("You've written a lot in the last hour. We'll read those first.", hour.plus(Duration.ofHours(1)),
                    now);
        }
        Instant day = chat.fullSince(userId, now.minus(Duration.ofDays(1)), perDay);
        if (day != null) {
            throw enoughToday(day, now);
        }
    }

    /** The messages this person may write in 24 hours, here and on "My requests" together. */
    static int perDay(UserDirectory users, UUID userId) {
        return users.verifiedEmail(userId).isPresent() ? PER_DAY : PER_DAY_NO_EMAIL;
    }

    /** @param first the message that has to be a day old before they may write again */
    static ApiException enoughToday(Instant first, Instant now) {
        return enough("You've written a lot today. We'll read those first.", first.plus(Duration.ofDays(1)), now);
    }

    private static ApiException enough(String words, Instant again, Instant now) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_MESSAGES", words)
                .retryAfter(Math.max(1, Duration.between(now, again).toSeconds() + 1));
    }

    /** The team's title for a new ticket: the first words, else what was tapped, else that it is a voice message or file. */
    private static String title(Message in, String text) {
        if (text.length() >= 2) {
            return MessageText.subjectFrom(text, TicketService.SUBJECT_MAX);
        }
        return in.topic() != null ? in.topic().label() : "A message from the app";
    }

    private Sent sent(Outcome outcome, ChatRow row, Instant now) {
        Ticket t = store.find(row.ticketId()).orElseThrow();
        return new Sent(outcome, RequestView.of(t, now), shown(List.of(row)).get(0));
    }

    /** The rows as the apps show them: one read each for the files, the team's names and the visits named. */
    private List<MessageView> shown(List<ChatRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<MessageFile>> files = tickets.shownFiles(rows.stream().map(ChatRow::id).toList());
        Set<UUID> team = rows.stream().filter(ChatRow::fromSupport).map(ChatRow::authorId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, String> names = new HashMap<>();
        if (!team.isEmpty()) {
            users.find(team).forEach((id, p) -> names.put(id, TicketService.firstName(p.name())));
        }
        Set<UUID> booked = rows.stream().map(ChatRow::bookingId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, SupportVisits.Visit> named = booked.isEmpty() ? Map.of() : visits.find(booked);
        return rows.stream().map(r -> new MessageView(r.seq(), r.fromSupport(),
                r.fromSupport() && r.authorId() != null ? names.get(r.authorId()) : null, r.body(), r.at(),
                files.getOrDefault(r.id(), List.of()), Ticket.label(r.number()), r.topic(),
                r.bookingId() == null ? null : named.get(r.bookingId()), !r.fromSupport() && r.seen())).toList();
    }

    private static ApiException invalid(String field, String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, problem));
    }

    /** A message to write. See SupportChatController.Write for its fields. */
    public record Message(TicketSource app, UUID clientMessageId, String message, List<UUID> fileIds,
                          SupportTopic topic, UUID bookingId, String about, boolean readyWords) {

        public Message {
            fileIds = fileIds == null ? List.of() : List.copyOf(fileIds);
        }
    }

    /** What a message did: started a request, was added to the open one, opened a resolved one again, or was there. */
    public enum Outcome { STARTED, ADDED, REOPENED, REPEATED }

    /**
     * The answer to a message.
     * @param request the request it is on now
     */
    public record Sent(Outcome outcome, RequestView request, MessageView message) {
    }

    /**
     * A page of the conversation.
     * @param messages oldest first
     * @param hasMore  there are more, further in the direction asked
     * @param request  the request the next message goes to, or the last one; null when nothing was written in an app yet
     * @param events   the lines between these messages, oldest first
     */
    public record ChatView(List<MessageView> messages, boolean hasMore, RequestView request, List<EventView> events) {
        public ChatView {
            messages = List.copyOf(messages);
            events = List.copyOf(events);
        }
    }

    /** A request was solved, opened again, or a new one began (the very first has no line). */
    public enum EventType { SOLVED, REOPENED, NEW_REQUEST }

    /**
     * A line between two messages.
     * @param id        its own; the same one given again (a screen that stays open) replaces the earlier
     * @param number    the request it is about ("CLZ-1042")
     * @param beforeSeq the message it stands above; null: below the newest
     */
    public record EventView(long id, EventType type, String number, Instant at, Long beforeSeq) {
    }

    /**
     * The chat in short.
     * @param unread    support's answers they haven't read, up to {@value #UNREAD_MAX}
     * @param readSeq   how far they have read: the "New" line stands above the first answer after it; 0: nothing yet
     * @param lastReply support's newest answer; null for none
     * @param request   as in {@link ChatView}
     */
    public record StateView(int unread, long readSeq, LastReply lastReply, RequestView request) {
    }

    /** @param preview its first words, at most {@value #PREVIEW} characters; empty when it is only files */
    public record LastReply(long seq, String supportName, String preview, Instant at, boolean hasFiles) {
    }

    /**
     * One message.
     * @param seq           its place in the conversation (for before and after)
     * @param supportName   the first name of who answered; null on their own messages and when unknown
     * @param requestNumber the request it is on ("CLZ-1042")
     * @param visit         the visit they picked with it; null for none
     * @param seen          their own message, and support has opened the request since (never who); false on ours
     */
    public record MessageView(long seq, boolean fromSupport, String supportName, String body, Instant at,
                              List<MessageFile> files, String requestNumber, SupportTopic topic,
                              SupportVisits.Visit visit, boolean seen) {
        public MessageView {
            files = List.copyOf(files);
        }
    }

    /**
     * A request behind the conversation.
     * @param dueBy          by when it is resolved, as we promise; null once it is, and while nobody can say (Ticket.noDay)
     * @param writingReopens resolved less than 7 days ago: the next message opens it again (later: a new one)
     */
    public record RequestView(UUID id, String number, TicketStatus status, Instant dueBy, Instant resolvedAt,
                              boolean writingReopens) {
        static RequestView of(Ticket t, Instant now) {
            boolean resolved = t.status() == TicketStatus.RESOLVED;
            return new RequestView(t.id(), t.label(), t.status(),
                    resolved || t.noDay() ? null : t.dueFrom().plus(Duration.ofDays(TicketService.DUE_DAYS)),
                    resolved ? t.resolvedAt() : null, resolved && t.resolvedAt() != null
                    && !t.resolvedAt().isBefore(now.minus(TicketService.CLOSED_AFTER)));
        }
    }
}
