package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.BusyHours;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.Shift;
import in.apnidukan.salon.repo.DashboardStore;
import in.apnidukan.salon.repo.LeaveRequestStore;
import in.apnidukan.salon.repo.LeaveRequestStore.WeekBlock;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Barbers' week (Grow and Pro; docs/grow-pro/api.md §3.1): owner and helpers see, for the 7 days from a Monday (India
 * time), each active barber's hours, whether he is off or on leave, and his breaks; the salon's weekly closed day and
 * holidays; the waiting leave requests; and one busy-hour line.
 *
 * <ul>
 *   <li>Weeks: this week (from Monday 00:00 India time) back 12 weeks and forward to the week of today + 90 days.</li>
 *   <li>Hours come from the barbers' weekly hours, which keep no history: a past week shows {@code hours} and
 *       {@code off} null (only leave, breaks and holidays, all dated), and its days are closed only by dated holidays,
 *       never by today's weekly closed day (as the Dashboard's Visits).</li>
 *   <li>Leave and breaks are the dated blocks (BREAK, LEAVE) overlapping each day; a removed one isn't shown.</li>
 *   <li>The busy line: the Dashboard's busiest 2-hour window (the same counting: SalonDashboard's busy hours, from
 *       the weeks before this one, shown once they are ready), on its weekday in the week shown, with how many of the
 *       listed barbers work all of it (hours covering it, no leave in it). Only when fewer than all of them do, the
 *       salon is open that day and the week isn't past.</li>
 * </ul>
 *
 * <p><b>Load:</b> a week is four small reads by the salon and dates (the salon's hours, holidays, blocks of the week
 * through ix_appointments_shop_time, the waiting requests), plus the setup from memory (SalonSetups). The busy window
 * reads 8 weeks of visits by hour, so it is kept 5 minutes per salon and India week on each server. Read copy for the
 * Dashboard's reads (DashboardStore), as the Dashboard.
 */
@Service
public class BarbersWeek {

    /** Weeks back (‹ stops there), and days ahead the latest week may reach (as leave). */
    static final int WEEKS_BACK = 12;
    static final int AHEAD_DAYS = LeaveRequests.AHEAD_DAYS;
    /** How long a salon's busy window is kept. */
    static final Duration KEPT = Duration.ofMinutes(5);

    public record WeekView(LocalDate monday, LocalDate sunday, LocalDate earliestMonday, LocalDate latestMonday,
                           boolean past, List<DayView> days, BusyLine busy, List<LeaveRequests.View> requests) {

        public WeekView {
            days = List.copyOf(days);
            requests = List.copyOf(requests);
        }
    }

    /** @param closedReason WEEKLY_OFF or HOLIDAY when closed, else null */
    public record DayView(LocalDate day, boolean closed, String closedReason, List<BarberLine> barbers) {

        public DayView {
            barbers = List.copyOf(barbers);
        }
    }

    /**
     * @param hours his hours that day ([] when off); null in a past week
     * @param off   no hours that day; null in a past week (weekly hours keep no history: not known)
     */
    public record BarberLine(UUID staffId, String name, List<Hours> hours, Boolean off, boolean leave, int breaks) {

        public BarberLine {
            hours = hours == null ? null : List.copyOf(hours);
        }
    }

    public record Hours(String from, String to) {
    }

    /** @param day MONDAY..SUNDAY; from and to "HH:MM" */
    public record BusyLine(String day, String from, String to, int working, int total) {
    }

    /** The Dashboard's busiest window, by weekday (1 = Monday) and hours [from, to). */
    private record Busiest(int weekday, int fromHour, int toHour) {
    }

    private record BusyKey(UUID shopId, LocalDate thisMonday) {
    }

    private final SalonAccess access;
    private final SalonFeatures features;
    private final SalonSetups setups;
    private final DashboardStore dashboard;
    private final LeaveRequestStore blocks;
    private final LeaveRequests requests;
    private final Clock clock;
    /** Read once per key at a time, never holding back another salon's (OneLoad). */
    private final OneLoad<BusyKey, Optional<Busiest>> busiest;

    public BarbersWeek(SalonAccess access, SalonFeatures features, SalonSetups setups, DashboardStore dashboard,
                       LeaveRequestStore blocks, LeaveRequests requests, Clock clock,
                       @Value("${app.dashboard.cache-salons:5000}") long cacheSalons) {
        this.access = access;
        this.features = features;
        this.setups = setups;
        this.dashboard = dashboard;
        this.blocks = blocks;
        this.requests = requests;
        this.clock = clock;
        this.busiest = new OneLoad<>(Caffeine.newBuilder().maximumSize(Math.max(1, cacheSalons)).expireAfterWrite(KEPT)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis())).<BusyKey, Optional<Busiest>>build());
    }

    /**
     * The week. 403 NOT_ALLOWED for barbers; 409 PLAN_FEATURE on Start; 400 VALIDATION_FAILED (monday) for anything
     * but a Monday from 12 weeks back to the week of today + 90 days.
     * @param monday YYYY-MM-DD, or null for this week
     */
    public WeekView week(UUID userId, String monday) {
        Caller c = access.ownerOrHelper(userId);
        UUID shopId = c.shopId();
        if (!features.grow(shopId)) {
            throw new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Grow and Pro.");
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        LocalDate thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate earliest = thisMonday.minusWeeks(WEEKS_BACK);
        LocalDate latest = today.plusDays(AHEAD_DAYS).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate shown = monday == null ? thisMonday : parse(monday, earliest, latest);
        if (shown.getDayOfWeek() != DayOfWeek.MONDAY || shown.isBefore(earliest) || shown.isAfter(latest)) {
            throw invalid(earliest, latest);
        }
        boolean past = shown.isBefore(thisMonday);
        LocalDate sunday = shown.plusDays(6);
        Instant from = Availability.dayStart(shown);
        Instant to = Availability.dayStart(sunday.plusDays(1));

        List<SalonSetups.Barber> barbers = setups.of(shopId).barbers();
        Set<Integer> open = new HashSet<>();
        dashboard.hours(shopId).forEach(h -> open.add(h.weekday()));
        Set<LocalDate> holidays = dashboard.closedDays(shopId, shown, sunday, from, to);
        Map<UUID, List<WeekBlock>> byBarber = new HashMap<>();
        for (WeekBlock b : blocks.blocks(shopId, from, to)) {
            byBarber.computeIfAbsent(b.staffId(), k -> new ArrayList<>()).add(b);
        }

        List<DayView> days = new ArrayList<>(7);
        for (LocalDate d = shown; !d.isAfter(sunday); d = d.plusDays(1)) {
            int weekday = d.getDayOfWeek().getValue();
            Instant dayFrom = Availability.dayStart(d);
            Instant dayTo = Availability.dayStart(d.plusDays(1));
            // The weekly closed day is today's hours: never put on a past week (no history), nor when none are set
            boolean weeklyOff = !past && !open.isEmpty() && !open.contains(weekday);
            String reason = weeklyOff ? "WEEKLY_OFF" : holidays.contains(d) ? "HOLIDAY" : null;
            List<BarberLine> lines = new ArrayList<>(barbers.size());
            for (SalonSetups.Barber b : barbers) {
                List<Hours> hours = hours(b.week(), weekday);
                List<WeekBlock> mine = byBarber.getOrDefault(b.id(), List.of());
                boolean leave = mine.stream().anyMatch(x -> "LEAVE".equals(x.type()) && overlaps(x, dayFrom, dayTo));
                int breaks = (int) mine.stream().filter(x -> "BREAK".equals(x.type()) && overlaps(x, dayFrom, dayTo))
                        .count();
                lines.add(new BarberLine(b.id(), b.name(), past ? null : hours, past ? null : hours.isEmpty(), leave,
                        breaks));
            }
            days.add(new DayView(d, reason != null, reason, lines));
        }

        BusyLine busy = past || barbers.isEmpty() ? null
                : busiest(shopId, thisMonday).map(w -> line(w, shown, days, byBarber, barbers)).orElse(null);
        return new WeekView(shown, sunday, earliest, latest, past, days, busy,
                requests.waiting(shopId, today));
    }

    /** The busy line for the window on its weekday of the week shown, or null (closed, or everyone works it). */
    private static BusyLine line(Busiest w, LocalDate monday, List<DayView> days,
                                 Map<UUID, List<WeekBlock>> byBarber, List<SalonSetups.Barber> barbers) {
        DayView day = days.get(w.weekday() - 1);
        if (day.closed()) {
            return null;
        }
        LocalDate date = monday.plusDays(w.weekday() - 1L);
        Instant start = Availability.dayStart(date).plus(Duration.ofHours(w.fromHour()));
        Instant end = Availability.dayStart(date).plus(Duration.ofHours(w.toHour()));
        int startMin = w.fromHour() * 60;
        int endMin = w.toHour() * 60;
        int working = 0;
        for (SalonSetups.Barber b : barbers) {
            boolean covers = b.week().stream().anyMatch(s -> s.weekday() == w.weekday()
                    && s.startMin() <= startMin && s.endMin() >= endMin);
            boolean onLeave = byBarber.getOrDefault(b.id(), List.of()).stream()
                    .anyMatch(x -> "LEAVE".equals(x.type()) && overlaps(x, start, end));
            if (covers && !onLeave) {
                working++;
            }
        }
        if (working >= barbers.size()) {
            return null;
        }
        return new BusyLine(DayOfWeek.of(w.weekday()).name(), SalonTime.format(startMin), SalonTime.format(endMin),
                working, barbers.size());
    }

    /**
     * The Dashboard's busiest window, counted exactly as SalonDashboard's busy hours: each open weekday's last
     * {@link SalonDashboard#BUSY_DAYS} open days before this week (looking back up to
     * {@link SalonDashboard#BUSY_WEEKS_LOOKED} weeks; closed days and days before approval aren't counted), and only
     * once ready (approved at least {@link SalonDashboard#BUSY_MIN_DAYS} days before this week, at least
     * {@link SalonDashboard#BUSY_MIN_VISITS} visits counted, hours set).
     */
    private Optional<Busiest> busiest(UUID shopId, LocalDate thisMonday) {
        return busiest.get(new BusyKey(shopId, thisMonday), () -> readBusiest(shopId, thisMonday));
    }

    private Optional<Busiest> readBusiest(UUID shopId, LocalDate thisMonday) {
        LocalDate approvedOn = dashboard.firstApproved(shopId).map(a -> LocalDate.ofInstant(a, SalonTime.ZONE))
                .orElse(null);
        if (approvedOn == null || approvedOn.isAfter(thisMonday.minusDays(SalonDashboard.BUSY_MIN_DAYS))) {
            return Optional.empty();
        }
        Map<Integer, BusyHours.Open> hours = new HashMap<>();
        for (DashboardStore.Hours h : dashboard.hours(shopId)) {
            hours.put(h.weekday(), new BusyHours.Open(h.openMin(), h.closeMin()));
        }
        if (hours.isEmpty()) {
            return Optional.empty();
        }
        LocalDate first = thisMonday.minusWeeks(SalonDashboard.BUSY_WEEKS_LOOKED);
        Instant from = Availability.dayStart(first);
        Instant to = Availability.dayStart(thisMonday);
        Set<LocalDate> closed = dashboard.closedDays(shopId, first, thisMonday.minusDays(1), from, to);
        Map<LocalDate, int[]> byDay = dashboard.visitsPerDayHour(shopId, from, to);
        Map<Integer, int[]> byWeekday = new HashMap<>();
        int visits = 0;
        for (int weekday = 1; weekday <= 7; weekday++) {
            if (!hours.containsKey(weekday)) {
                continue;
            }
            int[] sum = new int[24];
            int counted = 0;
            for (LocalDate d = thisMonday.minusDays(8L - weekday);
                 counted < SalonDashboard.BUSY_DAYS && !d.isBefore(first); d = d.minusWeeks(1)) {
                if (closed.contains(d) || d.isBefore(approvedOn)) {
                    continue;
                }
                counted++;
                int[] day = byDay.get(d);
                if (day != null) {
                    for (int h = 0; h < 24; h++) {
                        sum[h] += day[h];
                        visits += day[h];
                    }
                }
            }
            byWeekday.put(weekday, sum);
        }
        BusyHours.Strip strip = BusyHours.of(hours, byWeekday);
        if (visits < SalonDashboard.BUSY_MIN_VISITS || strip.busiest() == null) {
            return Optional.empty();
        }
        BusyHours.Window w = strip.busiest();
        return Optional.of(new Busiest(w.weekday(), w.from(), w.to()));
    }

    /** A barber's hours on this weekday, earliest first. */
    private static List<Hours> hours(List<Shift> week, int weekday) {
        return week.stream().filter(s -> s.weekday() == weekday).sorted(Comparator.comparingInt(Shift::startMin))
                .map(s -> new Hours(SalonTime.format(s.startMin()), SalonTime.format(s.endMin()))).toList();
    }

    private static boolean overlaps(WeekBlock b, Instant from, Instant to) {
        return b.startsAt().isBefore(to) && b.endsAt().isAfter(from);
    }

    private static LocalDate parse(String monday, LocalDate earliest, LocalDate latest) {
        try {
            return LocalDate.parse(monday);
        } catch (DateTimeParseException e) {
            throw invalid(earliest, latest);
        }
    }

    private static ApiException invalid(LocalDate earliest, LocalDate latest) {
        return SalonCalendar.invalid("monday", "a Monday from " + earliest + " to " + latest);
    }
}
