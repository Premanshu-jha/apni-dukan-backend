package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Day;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.api.BookingResponses.AppointmentView;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.LeaveRequestStore;
import in.apnidukan.salon.repo.LeaveRequestStore.Row;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A barber's leave requests (Grow and Pro; docs/grow-pro/api.md §3.2). A barber with his own sign-in asks for whole
 * days off (no reason asked), one request at a time, and may take it back while it waits. The owner (whoever may add
 * leave today: SalonDayService.addBlock's OWNER_ONLY) approves, which makes exactly today's leave for those days
 * through SalonDayService.addLeaveForRequest (409 BLOCK_CONFLICTS when bookings are in the way, nothing saved), or says
 * no. Customers can still book him while it waits.
 *
 * <p>A request still waiting after its last day ended (India time) LAPSES and the barber is told it wasn't answered in
 * time; one waiting when
 * the salon drops to Start is CLOSED and he is told (LeaveRequestJob, every few minutes). Until the job gets to it, one
 * past its last day is answered as LAPSED (approve, decline, take back: 409 WRONG_STATUS; his own: status LAPSED), is
 * not listed on Barbers' week, and lapses at once when he asks again, so it never blocks a new request.
 *
 * <p>When the profile becomes somebody else's, or gets another name while it has no sign-in (SalonSetupService.updateStaff), a
 * waiting request of the one before is CLOSED and nobody is told; whoever has the profile now never sees it.
 *
 * <p>Each change of status is one UPDATE naming the status it expects (LeaveRequestStore), so an approve and a take-back
 * at the same moment can't both win; approve, decline and take back also lock the row first.
 *
 * <p>Messages (inbox and push, no SMS): SALON_LEAVE_REQUESTED to the owner (opens /salon/week), SALON_LEAVE_APPROVED,
 * SALON_LEAVE_DECLINED, SALON_LEAVE_LAPSED and SALON_LEAVE_CLOSED to the barber (open /salon/leave).
 */
@Service
public class LeaveRequests {

    /** Longest request, as today's leave (SalonDayService.MAX_LEAVE). */
    static final int MAX_DAYS = 30;
    /** Latest last day, days from today (as leave and Barbers' week). */
    static final int AHEAD_DAYS = 90;

    static final String OWNER_URL = "/salon/week";
    static final String BARBER_URL = "/salon/leave";
    private static final String DAY_PATTERN = "d MMM";
    /** A lapsed request: never "got a no" (nobody said no; decided 17 Dec 2026). */
    static final String LAPSED_TITLE = "Leave request not answered";
    static final String DECLINED_TITLE = "Your leave request wasn't approved";
    static final String CLOSED_TITLE = "Leave request closed";
    /** After the days in the body of a closed or lapsed request. */
    private static final String ASK_THE_OWNER = ". Ask the owner.";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern(DAY_PATTERN, Locale.ENGLISH);

    /** A request as the apps get it. */
    public record View(UUID id, UUID staffId, String name, LocalDate from, LocalDate to, int days, String status,
                       Instant askedAt, Instant decidedAt) {
    }

    private final SalonAccess access;
    private final SalonFeatures features;
    private final LeaveRequestStore store;
    private final SalonStaffRepository staff;
    private final SalonDayService day;
    private final ShopMemberships memberships;
    private final Notifications notifications;
    private final Clock clock;

    public LeaveRequests(SalonAccess access, SalonFeatures features, LeaveRequestStore store,
                         SalonStaffRepository staff, SalonDayService day, ShopMemberships memberships,
                         Notifications notifications, Clock clock) {
        this.access = access;
        this.features = features;
        this.store = store;
        this.staff = staff;
        this.day = day;
        this.memberships = memberships;
        this.notifications = notifications;
        this.clock = clock;
    }

    /**
     * The barber asks. 403 NOT_ALLOWED unless the caller is a barber with his own sign-in; 409 PLAN_FEATURE on Start;
     * 400 VALIDATION_FAILED ({@code to} before {@code from}, {@code from} in the past, {@code to} over 90 days
     * ahead); 409 LEAVE_TOO_LONG over 30 days; 409 LEAVE_REQUEST_WAITING with details.id while one waits.
     */
    @Transactional
    public View ask(UUID userId, LocalDate from, LocalDate to) {
        Caller c = barber(userId);
        requireGrow(c.shopId());
        Instant now = now();
        LocalDate today = today(now);
        if (from == null) {
            throw SalonCalendar.invalid("from", "is required");
        }
        if (to == null) {
            throw SalonCalendar.invalid("to", "is required");
        }
        if (from.isBefore(today)) {
            throw SalonCalendar.invalid("from", "is in the past");
        }
        if (to.isBefore(from)) {
            throw SalonCalendar.invalid("to", "is before the first day");
        }
        if (to.isAfter(today.plusDays(AHEAD_DAYS))) {
            throw SalonCalendar.invalid("to", "is more than " + AHEAD_DAYS + " days ahead");
        }
        if (days(from, to) > MAX_DAYS) {
            throw new ApiException(HttpStatus.CONFLICT, "LEAVE_TOO_LONG",
                    "Leave can be at most " + MAX_DAYS + " days.", Map.of("days", MAX_DAYS));
        }
        SalonStaff barber = staff.findByIdAndShopId(c.staffId(), c.shopId()).orElseThrow(SalonAccess::notAllowed);
        // One whose last day ended while waiting lapses now, so it never stands in the way of a new one
        Optional<Row> old = store.waiting(barber.getId());
        if (old.isPresent() && old.get().to().isBefore(today) && store.end(old.get().id(), "LAPSED", null, now)) {
            told(old.get(), "SALON_LEAVE_LAPSED", LAPSED_TITLE, ASK_THE_OWNER, barber.getUserId(), now);
        }
        if (!store.stillHas(barber.getId(), userId)) {
            throw SalonAccess.notAllowed();   // unlinked, or the profile is somebody else's, this very moment
        }
        Row r = new Row(UUID.randomUUID(), c.shopId(), barber.getId(), from, to, "WAITING", userId, now, null, null,
                null);
        if (!store.insert(r)) {
            UUID waiting = store.waiting(barber.getId()).map(Row::id).orElse(null);
            throw new ApiException(HttpStatus.CONFLICT, "LEAVE_REQUEST_WAITING",
                    "You have a leave request waiting. Take it back to ask for other days.",
                    waiting == null ? Map.of() : Map.of("id", waiting.toString()));
        }
        String when = english(from, to);
        for (var m : memberships.members(c.shopId())) {
            if ("OWNER".equals(m.role()) && !m.userId().equals(userId)) {
                notifications.queue(new Notice(m.userId(), "SALON_LEAVE_REQUESTED", null, now,
                        barber.getName() + " asked for leave", when + ". Open Staff week to answer.", OWNER_URL,
                        Map.of())
                        .in("SALON_LEAVE_REQUESTED", Map.of("name", barber.getName(), "when", when(from, to))));
            }
        }
        return view(r, barber.getName());
    }

    /**
     * The barber's latest request, or null (any plan: a closed one still shows what happened). One still waiting after
     * its last day says LAPSED at once, before the job gets to it.
     */
    @Transactional(readOnly = true)
    public View mine(UUID userId) {
        Caller c = barber(userId);
        LocalDate today = today(now());
        return store.latest(c.staffId(), userId).map(r -> {
            View v = view(r, name(r.staffId()));
            return "WAITING".equals(r.status()) && r.to().isBefore(today)
                    ? new View(v.id(), v.staffId(), v.name(), v.from(), v.to(), v.days(), "LAPSED", v.askedAt(), null)
                    : v;
        }).orElse(null);
    }

    /** The barber takes his waiting request back. 404 NOT_FOUND if not his; 409 WRONG_STATUS (details.status). */
    @Transactional
    public void takeBack(UUID userId, UUID id) {
        Caller c = barber(userId);
        Row r = store.lock(id).filter(x -> x.staffId().equals(c.staffId())).orElseThrow(LeaveRequests::notFound);
        Instant now = now();
        if (!"WAITING".equals(r.status())) {
            throw wrongStatus(r.status());
        }
        if (r.to().isBefore(today(now))) {
            throw wrongStatus("LAPSED");   // LeaveRequestJob lapses it and tells him (an error here rolls back)
        }
        store.end(r.id(), "TAKEN_BACK", userId, now);
    }

    /**
     * The owner approves: today's leave for those whole days. 403 OWNER_ONLY; 409 PLAN_FEATURE; 404 NOT_FOUND;
     * 409 WRONG_STATUS (details.status: TAKEN_BACK, LAPSED...); 409 BLOCK_CONFLICTS as today's leave (nothing saved).
     */
    @Transactional
    public View approve(UUID userId, UUID id) {
        Caller c = access.owner(userId);
        requireGrow(c.shopId());
        Row r = waitingOf(c, id);
        Instant now = now();
        AppointmentView block = day.addLeaveForRequest(userId, r.staffId(), r.from(), r.to());
        store.approve(r.id(), userId, block.id(), now);   // the row is locked and waiting: it changes
        Row done = store.find(r.id()).orElseThrow();
        told(done, "SALON_LEAVE_APPROVED", "Your leave is approved", "", login(r.staffId()), now);
        return view(done, name(r.staffId()));
    }

    /** The owner says no. 403 OWNER_ONLY; 409 PLAN_FEATURE; 404 NOT_FOUND; 409 WRONG_STATUS. */
    @Transactional
    public View decline(UUID userId, UUID id) {
        Caller c = access.owner(userId);
        requireGrow(c.shopId());
        Row r = waitingOf(c, id);
        Instant now = now();
        store.end(r.id(), "DECLINED", userId, now);
        Row done = store.find(r.id()).orElseThrow();
        told(done, "SALON_LEAVE_DECLINED", DECLINED_TITLE, "", login(r.staffId()), now);
        return view(done, name(r.staffId()));
    }

    /** The salon's waiting requests (Barbers' week), oldest first; those past their last day aren't listed. */
    public List<View> waiting(UUID shopId, LocalDate today) {
        List<Row> rows = store.waitingIn(shopId, today);
        Map<UUID, String> names = names(rows.stream().map(Row::staffId).toList());
        return rows.stream().map(r -> view(r, names.get(r.staffId()))).toList();
    }

    // ---------- the job's part (LeaveRequestJob) ----------

    /** Requests whose last day ended while waiting lapse, up to {@code limit}; each barber is told. */
    @Transactional
    public int lapseEnded(Instant now, int limit) {
        List<Row> lapsed = store.lapse(today(now), now, limit);
        Map<UUID, UUID> logins = logins(lapsed.stream().map(Row::staffId).toList());
        for (Row r : lapsed) {
            told(r, "SALON_LEAVE_LAPSED", LAPSED_TITLE, ASK_THE_OWNER, logins.get(r.staffId()), now);
        }
        return lapsed.size();
    }

    /** The salon's waiting requests close (it dropped to Start); each barber is told. */
    @Transactional
    public int close(UUID shopId, Instant now) {
        List<Row> closed = store.close(shopId, now);
        Map<UUID, UUID> logins = logins(closed.stream().map(Row::staffId).toList());
        for (Row r : closed) {
            told(r, "SALON_LEAVE_CLOSED", CLOSED_TITLE, ASK_THE_OWNER, logins.get(r.staffId()), now);
        }
        return closed.size();
    }

    // ---------- helpers ----------

    /** The caller as a barber with his own sign-in: 403 NOT_ALLOWED for the owner and helpers. */
    private Caller barber(UUID userId) {
        Caller c = access.caller(userId);
        if (!c.isBarber() || c.staffId() == null) {
            throw SalonAccess.notAllowed();
        }
        return c;
    }

    private void requireGrow(UUID shopId) {
        if (!features.grow(shopId)) {
            throw new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Grow and Pro.");
        }
    }

    /** The salon's request, locked and still waiting (one past its last day: WRONG_STATUS LAPSED). */
    private Row waitingOf(Caller c, UUID id) {
        Row r = store.lock(id).filter(x -> x.shopId().equals(c.shopId())).orElseThrow(LeaveRequests::notFound);
        if (!"WAITING".equals(r.status())) {
            throw wrongStatus(r.status());
        }
        if (r.to().isBefore(today(now()))) {
            throw wrongStatus("LAPSED");   // LeaveRequestJob lapses it and tells him (an error here rolls back)
        }
        return r;
    }

    /** @param after the English body's words after the days ("" or ". Ask the owner.") */
    private void told(Row r, String type, String title, String after, UUID login, Instant now) {
        if (login == null) {
            return;   // no sign-in any more: nobody to tell
        }
        notifications.queue(new Notice(login, type, r.id(), now, title, english(r.from(), r.to()) + after, BARBER_URL,
                Map.of()).in(type, Map.of("when", when(r.from(), r.to()))));
    }

    private static Object when(LocalDate from, LocalDate to) {
        return from.equals(to) ? new Day(from, DAY_PATTERN)
                : Text.of("offer.days", Map.of("from", new Day(from, DAY_PATTERN), "to", new Day(to, DAY_PATTERN)));
    }

    private static String english(LocalDate from, LocalDate to) {
        return from.equals(to) ? DAY.format(from) : DAY.format(from) + " – " + DAY.format(to);
    }

    static int days(LocalDate from, LocalDate to) {
        return (int) ChronoUnit.DAYS.between(from, to) + 1;
    }

    private static View view(Row r, String name) {
        return new View(r.id(), r.staffId(), name, r.from(), r.to(), days(r.from(), r.to()), r.status(), r.askedAt(),
                r.decidedAt());
    }

    private String name(UUID staffId) {
        return staff.findById(staffId).map(SalonStaff::getName).orElse(null);
    }

    private UUID login(UUID staffId) {
        return staff.findById(staffId).map(SalonStaff::getUserId).orElse(null);
    }

    private Map<UUID, String> names(Collection<UUID> staffIds) {
        Map<UUID, String> out = new HashMap<>();
        staff.findAllById(new ArrayList<>(staffIds)).forEach(s -> out.put(s.getId(), s.getName()));
        return out;
    }

    private Map<UUID, UUID> logins(Collection<UUID> staffIds) {
        Map<UUID, UUID> out = new HashMap<>();
        staff.findAllById(new ArrayList<>(staffIds)).stream().filter(s -> s.getUserId() != null)
                .forEach(s -> out.put(s.getId(), s.getUserId()));
        return out;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static LocalDate today(Instant now) {
        return LocalDate.ofInstant(now, SalonTime.ZONE);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such leave request.");
    }

    private static ApiException wrongStatus(String status) {
        return new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS", "This leave request isn't waiting any more.",
                Map.of("status", status));
    }
}
