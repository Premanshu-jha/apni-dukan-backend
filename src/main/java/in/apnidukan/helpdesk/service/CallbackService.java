package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.ShopMemberships.Membership;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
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

    private final TicketService tickets;
    private final CallbackStore store;
    private final TicketStore ticketStore;
    private final ShopMemberships memberships;
    private final UserDirectory users;
    private final Clock clock;

    public CallbackService(TicketService tickets, CallbackStore store, TicketStore ticketStore,
                           ShopMemberships memberships, UserDirectory users, Clock clock) {
        this.tickets = tickets;
        this.store = store;
        this.ticketStore = ticketStore;
        this.memberships = memberships;
        this.users = users;
        this.clock = clock;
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
        String digits = p == null || p.phone() == null ? "" : p.phone();
        return digits.length() == 10 ? digits.substring(0, 5) + " " + digits.substring(5) : digits;
    }

    private static ApiException planFeature() {
        return new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Pro.");
    }
}
