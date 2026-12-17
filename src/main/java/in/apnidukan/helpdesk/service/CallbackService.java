package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.ShopMemberships.Membership;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketStatus;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.repo.CallbackStore;
import in.apnidukan.helpdesk.repo.TicketStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Priority support's "Call me back" (Pro, P01-P04): the owner of a Pro salon asks once, from Help; it is a ticket
 * ("Call me back", their sign-in number in it, tagged Pro) that support sees, and calls them on that number. One
 * waiting at a time (409 CALLBACK_WAITING) until support marks it called; then they may ask again. No hour is
 * promised (M9): the answer only says whether it was asked in call hours (10 AM to 7 PM India time), so the app says
 * "in call hours" or "after 10 AM".
 */
@Service
public class CallbackService {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    /** Call hours, India time: from 10 AM until 7 PM. */
    static final LocalTime CALLS_FROM = LocalTime.of(10, 0);
    static final LocalTime CALLS_UNTIL = LocalTime.of(19, 0);
    static final String SUBJECT = "Call me back";

    /**
     * A call-back asked for.
     * @param phone       their sign-in number, as "98480 12345" (support calls it)
     * @param inCallHours asked between 10 AM and 7 PM India time; false from 7 PM to 10 AM ("after 10 AM")
     */
    public record Callback(Instant askedAt, String phone, boolean inCallHours) {
    }

    /**
     * A call-back waiting, as the admin "Call-backs waiting" view lists it.
     * @param dueAt     by when to call (the next 10 AM after asking; before V143 its ask time)
     * @param overdue   due by now
     * @param salonName the salon the person owns now (null when they no longer own one)
     * @param phone     their sign-in number, as "98480 12345" (null for a deleted account)
     * @param requester their name (or "Deleted account")
     */
    public record Waiting(UUID ticketId, String number, TicketStatus status, Instant askedAt, Instant dueAt,
                          boolean overdue, UUID shopId, String salonName, String phone, String requester,
                          UUID assigneeId, String assigneeName, int attempts, Instant lastAttemptAt) {
    }

    /** The waiting list's length at most (the oldest due first). */
    static final int WAITING_MAX = 200;

    private final TicketService tickets;
    private final CallbackStore store;
    private final TicketStore ticketStore;
    private final ShopMemberships memberships;
    private final UserDirectory users;
    private final ShopDirectory shops;
    private final Clock clock;

    public CallbackService(TicketService tickets, CallbackStore store, TicketStore ticketStore,
                           ShopMemberships memberships, UserDirectory users, ShopDirectory shops, Clock clock) {
        this.tickets = tickets;
        this.store = store;
        this.ticketStore = ticketStore;
        this.memberships = memberships;
        this.users = users;
        this.shops = shops;
        this.clock = clock;
    }

    /**
     * The admin "Call-backs waiting" view: call-backs asked and not called yet, oldest due first, at most 200, with
     * the salon's name and the number to call. Support people and super admins (404 for anyone else); a support
     * person sees the ones they hold, as in the ticket list. Four reads however many: the tickets, the people, their
     * salons, the salons' names.
     */
    @Transactional(readOnly = true)
    public List<Waiting> waitingList(UUID adminId) {
        return waitingList(adminId, null, null);
    }

    /**
     * One page of it (L7): after the previous page's last item ({@code afterDue}: its dueAt, {@code afterId}: its
     * ticketId; both or neither, else 400 VALIDATION_FAILED). A full page (200) means there may be more.
     */
    @Transactional(readOnly = true)
    public List<Waiting> waitingList(UUID adminId, Instant afterDue, UUID afterId) {
        TeamRole role = users.teamRole(adminId);
        if (!role.handlesTickets()) {
            throw ApiException.notFound("Page");
        }
        if ((afterDue == null) != (afterId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterId", "send afterDue and afterId together"));
        }
        List<Ticket> waiting = ticketStore.callbacksWaitingList(role == TeamRole.SUPPORT ? adminId : null, afterDue,
                afterId, WAITING_MAX);
        if (waiting.isEmpty()) {
            return List.of();
        }
        java.util.Set<UUID> people = new java.util.HashSet<>();
        for (Ticket t : waiting) {
            if (t.requesterId() != null) {
                people.add(t.requesterId());
            }
            if (t.assigneeId() != null) {
                people.add(t.assigneeId());
            }
        }
        Map<UUID, UserDirectory.Person> persons = users.find(people);
        Map<UUID, ShopMemberships.Membership> owned = memberships.findAll(waiting.stream()
                .map(Ticket::requesterId).filter(java.util.Objects::nonNull).distinct().toList());
        Map<UUID, ShopDirectory.ShopCard> cards = shops.findAll(owned.values().stream()
                .map(ShopMemberships.Membership::shopId).distinct().toList());
        Instant now = clock.instant();
        Map<UUID, CallbackStore.Attempts> attempts = store.attempts(waiting.stream().map(Ticket::id).toList());
        List<Waiting> out = new java.util.ArrayList<>();
        for (Ticket t : waiting) {
            UserDirectory.Person p = t.requesterId() == null ? null : persons.get(t.requesterId());
            ShopMemberships.Membership m = t.requesterId() == null ? null : owned.get(t.requesterId());
            UUID shopId = m != null && "OWNER".equals(m.role()) ? m.shopId() : null;
            ShopDirectory.ShopCard card = shopId == null ? null : cards.get(shopId);
            Instant due = t.callbackDueAt() != null ? t.callbackDueAt() : t.callbackAt();
            UserDirectory.Person a = t.assigneeId() == null ? null : persons.get(t.assigneeId());
            CallbackStore.Attempts tried = attempts.get(t.id());
            out.add(new Waiting(t.id(), t.label(), t.status(), t.callbackAt(), due, !due.isAfter(now), shopId,
                    card == null ? null : card.name(), p == null || p.phone() == null ? null : spaced(p.phone()),
                    p == null ? "Deleted account" : p.name() != null ? p.name() : spaced(p.phone()), t.assigneeId(),
                    a == null ? null : a.name() != null ? a.name() : a.phone(), tried == null ? 0 : tried.count(),
                    tried == null ? null : tried.lastAt()));
        }
        return out;
    }

    /**
     * Asks for a call-back: the owner of a Pro salon (403 OWNER_ONLY for helpers and barbers, 409 PLAN_FEATURE below
     * Pro or without a salon), once while one waits (409 CALLBACK_WAITING, details: the waiting one). The ticket is
     * made as Need help makes one (403 PROFILE_INCOMPLETE without a verified email, 429 TOO_MANY_TICKETS).
     */
    @Transactional
    public Callback ask(UUID userId) {
        Optional<Membership> m = memberships.find(userId).filter(x -> "SALON".equals(x.shopType()));
        if (m.isEmpty()) {
            throw planFeature();
        }
        if (!"OWNER".equals(m.get().role())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
        }
        if (!tickets.fromProSalon(userId)) {
            throw planFeature();
        }
        store.lock(userId);
        String phone = phone(userId);
        Optional<CallbackStore.Waiting> waiting = store.waiting(userId);
        if (waiting.isPresent()) {
            Callback w = callback(waiting.get().askedAt(), phone);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("askedAt", w.askedAt().toString());
            details.put("phone", w.phone());
            details.put("inCallHours", w.inCallHours());
            throw new ApiException(HttpStatus.CONFLICT, "CALLBACK_WAITING",
                    "You've asked us to call you back already. We'll call you soon.", details);
        }
        Instant now = clock.instant();
        TicketService.Created made = tickets.ask(userId, TicketSource.PARTNER, SUBJECT,
                "Please call me back on " + phone + ".", List.of());
        store.asked(made.id(), now, dueBy(now));
        return callback(now, phone);
    }

    /** The person's waiting call-back, or empty (anyone signed in). */
    @Transactional(readOnly = true)
    public Optional<Callback> waiting(UUID userId) {
        return store.waiting(userId).map(w -> callback(w.askedAt(), phone(userId)));
    }

    /** A second No answer on the same ticket within this long is the same try (a double tap): ignored. */
    static final java.time.Duration NO_ANSWER_TWICE = java.time.Duration.ofSeconds(60);

    /**
     * Deepak's 6: support rang and nobody answered (whoever may open the ticket; 404 otherwise): the try is counted
     * and shown in the waiting list, and the call-back stays waiting. Another within 60 seconds (a double tap) is
     * ignored: the ticket is answered unchanged (Sneha). 409 WRONG_STATUS when it isn't one waiting. Answers the
     * ticket.
     */
    @Transactional
    public TicketService.Detail noAnswer(UUID adminId, UUID ticketId) {
        tickets.get(adminId, ticketId);   // may this person open it (404 otherwise)
        Instant now = clock.instant();
        switch (store.noAnswer(ticketId, now, now.minus(NO_ANSWER_TWICE))) {
            case NOT_WAITING -> throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS",
                    "This isn't a call-back waiting.");
            case COUNTED -> ticketStore.addEvent(ticketId, adminId, "CALLBACK_NO_ANSWER", null, now);
            case TOO_SOON -> {
                // the same try tapped twice: nothing more
            }
        }
        return tickets.get(adminId, ticketId);
    }

    /**
     * Support called them back (whoever may open the ticket: its holder, a super admin; 404 otherwise); 409
     * WRONG_STATUS when it isn't a call-back waiting. Answers the ticket.
     */
    @Transactional
    public TicketService.Detail called(UUID adminId, UUID ticketId) {
        tickets.get(adminId, ticketId);   // may this person open it (404 otherwise)
        Instant now = clock.instant();
        if (!store.called(ticketId, now)) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS", "This isn't a call-back waiting.");
        }
        ticketStore.addEvent(ticketId, adminId, "CALLED_BACK", null, now);
        return tickets.get(adminId, ticketId);
    }

    /** By when support should call: the next 10 AM India time after it was asked (the next call-hours morning). */
    static Instant dueBy(Instant asked) {
        java.time.ZonedDateTime t = asked.atZone(INDIA);
        java.time.ZonedDateTime ten = t.toLocalDate().atTime(CALLS_FROM).atZone(INDIA);
        return (t.isBefore(ten) ? ten : ten.plusDays(1)).toInstant();
    }

    static boolean inCallHours(Instant at) {
        LocalTime t = LocalTime.ofInstant(at, INDIA);
        return !t.isBefore(CALLS_FROM) && t.isBefore(CALLS_UNTIL);
    }

    private static Callback callback(Instant askedAt, String phone) {
        return new Callback(askedAt, phone, inCallHours(askedAt));
    }

    /** Their sign-in number as "98480 12345". */
    private String phone(UUID userId) {
        UserDirectory.Person p = users.find(List.of(userId)).get(userId);
        return spaced(p == null || p.phone() == null ? "" : p.phone());
    }

    /** A 10-digit number as "98480 12345"; anything else as it is. */
    private static String spaced(String digits) {
        return digits != null && digits.length() == 10 ? digits.substring(0, 5) + " " + digits.substring(5) : digits;
    }

    private static ApiException planFeature() {
        return new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Pro.");
    }
}
