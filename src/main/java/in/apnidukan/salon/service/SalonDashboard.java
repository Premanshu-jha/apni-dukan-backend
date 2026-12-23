package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.SalonDashboardResponses.BackMonth;
import in.apnidukan.salon.api.SalonDashboardResponses.BackView;
import in.apnidukan.salon.api.SalonDashboardResponses.BarberItem;
import in.apnidukan.salon.api.SalonDashboardResponses.BusyView;
import in.apnidukan.salon.api.SalonDashboardResponses.BusyWindow;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardStatus;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardView;
import in.apnidukan.salon.api.SalonDashboardResponses.DueItem;
import in.apnidukan.salon.api.SalonDashboardResponses.DueView;
import in.apnidukan.salon.api.SalonDashboardResponses.FreeDays;
import in.apnidukan.salon.api.SalonDashboardResponses.IncomeMonth;
import in.apnidukan.salon.api.SalonDashboardResponses.IncomeView;
import in.apnidukan.salon.api.SalonDashboardResponses.IncomeYearView;
import in.apnidukan.salon.api.SalonDashboardResponses.MonthView;
import in.apnidukan.salon.api.SalonDashboardResponses.NewCustomer;
import in.apnidukan.salon.api.SalonDashboardResponses.NewCustomers;
import in.apnidukan.salon.api.SalonDashboardResponses.NewOnClozest;
import in.apnidukan.salon.api.SalonDashboardResponses.OnClozest;
import in.apnidukan.salon.api.SalonDashboardResponses.QuietView;
import in.apnidukan.salon.api.SalonDashboardResponses.RingView;
import in.apnidukan.salon.api.SalonDashboardResponses.SavedBy;
import in.apnidukan.salon.api.SalonDashboardResponses.ServiceItem;
import in.apnidukan.salon.api.SalonDashboardResponses.VisitsDay;
import in.apnidukan.salon.api.SalonDashboardResponses.VisitsView;
import in.apnidukan.salon.api.SalonDashboardResponses.YearCompared;
import in.apnidukan.salon.api.SalonOfferResponses.Few;
import in.apnidukan.salon.domain.AppointmentCursor;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.BusyHours;
import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.DashboardStore;
import in.apnidukan.salon.repo.SalonPlanStore;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The Dashboard (the salon owner only; anyone else gets 403 NOT_ALLOWED): graphs of the salon's visits, busy hours,
 * customers, income, services and barbers. The definitions are in the README's "Dashboard" section; the numbers
 * are read from DashboardStore (and CustomerStore's people).
 *
 * <p><b>The salon's plan</b> decides which sections are sent: the one in effect from its subscription (SalonPlanStore:
 * the trial's Pro, the plan paid for, Start when unpaid). A salon without a subscription yet (not approved) and
 * without a salon_plans row (V120) has Start.
 *
 * <p><b>Fresh or cached:</b> this week's Visits is read every time (a walk-in added a moment ago shows at once). Every
 * other section is kept 5 minutes per salon on this server: busy hours, customers, due, who comes back and income
 * (with the salon's hours and approval day) together; who saved it, New on Clozest and how many use it; each
 * month's services and barbers; each past week's visits.
 * Changing the week re-reads only Visits, and changing the month only services and barbers.
 *
 * <p><b>Load:</b> the heavy part is the customers' statements (each one pass over the salon's completed visits, as the
 * Customers list: 7 ms for 1,500 visits, up to a second for 60,000), at most once in 5 minutes per salon and plan. Two
 * bulkheads per server, so the heavy reads can never hold up the light ones: at most
 * {@code app.dashboard.heavy-reads-at-once} (1) of those core reads at the same moment, and at most
 * {@code app.dashboard.light-reads-at-once} (5, well below the read copy's pool of 10) of the rest (this week, a past week,
 * a month's services and barbers). One more of either is 503 SERVICE_BUSY with Retry-After, which the apps wait out.
 * At most
 * {@code app.dashboard.reads-per-minute} (60) calls a minute per person (429 TOO_MANY_REQUESTS). All of it from the
 * read copy (ReadCopy).
 */
@Service
public class SalonDashboard {

    private static final Logger log = LoggerFactory.getLogger(SalonDashboard.class);

    /** Weeks back on Visits (‹ stops there, or at the week of approval if nearer). */
    static final int WEEKS_BACK = 12;
    /** Months back on income, services and barbers. */
    static final int MONTHS_BACK = 5;
    /** Years back on the yearly income. */
    static final int YEARS_BACK = 5;
    /** Busy hours: each weekday's last open days counted, and how far back they are looked for. */
    static final int BUSY_DAYS = 4;
    static final int BUSY_WEEKS_LOOKED = 8;
    /** Busy hours show after this many days since approval and this many visits on the days counted. */
    static final int BUSY_MIN_DAYS = 28;
    static final int BUSY_MIN_VISITS = 100;
    /** Your customers and Who comes back show from this many customers (new ones, for Who comes back). */
    static final int MIN_CUSTOMERS = 10;
    /** Best services and Each barber show from this many visits in the month. */
    static final int MIN_MONTH_VISITS = 10;
    /** Due this week: the days ahead (today and 6 more) and the customers listed. */
    static final int DUE_DAYS = CustomerFilter.DUE_DAYS;   // the same days as the Customers list's DUE
    static final int DUE_SHOWN = 4;
    /** Best services: the services named (the rest are "Other services"). */
    static final int SERVICES_SHOWN = 5;
    /** How long the heavier sections are kept. */
    static final Duration KEPT = Duration.ofMinutes(5);

    private final SalonAccess access;
    private final DashboardStore store;
    private final SalonPlanStore plans;
    private final QuietTime quiet;
    private final SalonRegistrations registrations;
    private final RateLimiter limits;
    private final Clock clock;
    private final int readsPerMinute;
    /** Reads running on this server now (the bulkhead). */
    /** The core reads (busy hours, customers, due, who comes back, income): the heavy ones. */
    private final Semaphore heavy;
    /** This week, a past week, a month's services and barbers: small reads by key. */
    private final Semaphore light;
    /** Each read once per key at a time, never holding back another salon's (OneLoad). */
    private final OneLoad<CoreKey, Core> cores;
    private final OneLoad<PeopleKey, People> people;
    private final OneLoad<MonthKey, MonthView> months;
    private final OneLoad<WeekKey, List<VisitsDay>> pastWeeks;
    private final OneLoad<YearKey, IncomeYearView> years;

    /** The cached sections are per salon, plan and India day (Due runs from today). */
    private record CoreKey(UUID shopId, SalonPlan plan, LocalDate today) {
    }

    private record MonthKey(UUID shopId, YearMonth month, LocalDate today) {
    }

    private record WeekKey(UUID shopId, LocalDate monday) {
    }

    private record YearKey(UUID shopId, int year, LocalDate today) {
    }

    /**
     * Who saved the salon and who came through the app, kept as long. Light reads of their own: on the biggest salons they
     * take up to half a second, and must not hold the one heavy place while another owner opens his Dashboard.
     */
    private record People(SavedBy saved, NewOnClozest fresh, OnClozest onClozest) {
    }

    private record PeopleKey(UUID shopId, LocalDate today) {
    }

    /** What the 5-minute cache keeps for a salon: the facts Visits needs too, and the heavier sections. */
    private record Core(LocalDate approvedOn, Map<Integer, BusyHours.Open> hours, boolean hasAny, boolean default14,
                        BusyView busy, RingView customers, DueView due, BackView back, IncomeView income) {

        Core {
            hours = Map.copyOf(hours);
        }
    }

    public SalonDashboard(SalonAccess access, DashboardStore store, SalonPlanStore plans,
                          QuietTime quiet,
                          SalonRegistrations registrations, RateLimiter limits, Clock clock,
                          @Value("${app.dashboard.reads-per-minute:60}") int readsPerMinute,
                          @Value("${app.dashboard.heavy-reads-at-once:1}") int heavyAtOnce,
                          @Value("${app.dashboard.light-reads-at-once:5}") int lightAtOnce,
                          @Value("${app.dashboard.cache-salons:5000}") long cacheSalons) {
        this.access = access;
        this.store = store;
        this.plans = plans;
        this.quiet = quiet;
        this.registrations = registrations;
        this.limits = limits;
        this.clock = clock;
        this.readsPerMinute = readsPerMinute;
        // At least one (0 would refuse every read); never thrown from here (SpotBugs CT_CONSTRUCTOR_THROW)
        this.heavy = new Semaphore(Math.max(1, heavyAtOnce));
        this.light = new Semaphore(Math.max(1, lightAtOnce));
        long size = Math.max(1, cacheSalons);
        // Kept by the app's clock, so tests can move time on
        this.cores = new OneLoad<>(Caffeine.newBuilder().maximumSize(size).expireAfterWrite(KEPT).ticker(this::nanos)
                .<CoreKey, Core>build());
        this.people = new OneLoad<>(Caffeine.newBuilder().maximumSize(size).expireAfterWrite(KEPT).ticker(this::nanos)
                .<PeopleKey, People>build());
        this.months = new OneLoad<>(Caffeine.newBuilder().maximumSize(size).expireAfterWrite(KEPT).ticker(this::nanos)
                .<MonthKey, MonthView>build());
        this.pastWeeks = new OneLoad<>(Caffeine.newBuilder().maximumSize(size).expireAfterWrite(KEPT)
                .ticker(this::nanos).<WeekKey, List<VisitsDay>>build());
        this.years = new OneLoad<>(Caffeine.newBuilder().maximumSize(size).expireAfterWrite(KEPT).ticker(this::nanos)
                .<YearKey, IncomeYearView>build());
    }

    private long nanos() {
        return TimeUnit.MILLISECONDS.toNanos(clock.millis());
    }

    /** Whether the app shows the tab: the caller owns the salon. */
    public DashboardStatus status(UUID userId) {
        Caller c = access.caller(userId);
        if (!c.isOwner()) {
            return new DashboardStatus(false, null);
        }
        return new DashboardStatus(true, planOf(c.shopId()).name());
    }

    /**
     * The Dashboard.
     * @param week  the Monday of the week on Visits (YYYY-MM-DD; null: this week), 0 to 12 weeks back and not
     *              before the week of approval; else 400 VALIDATION_FAILED
     * @param month the month of Best services and Each barber (YYYY-MM; null: this month), 0 to 5 months back
     */
    public DashboardView dashboard(UUID userId, String week, String month) {
        Caller c = access.caller(userId);
        if (!c.isOwner()) {
            throw SalonAccess.notAllowed();
        }
        LocalDate askedWeek = parseWeek(week);
        YearMonth askedMonth = parseMonth(month);
        requireReadsLeft(userId);

        UUID shopId = c.shopId();
        SalonPlan plan = planOf(shopId);
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        LocalDate thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        YearMonth thisMonth = YearMonth.from(today);

        // The ranges that need nothing from the database are checked first, so a request out of them never reads or
        // caches anything; only "not before the week of approval" needs the salon's approval day
        LocalDate shownWeek = askedWeek == null ? thisMonday : askedWeek;
        LocalDate furthestWeek = thisMonday.minusWeeks(WEEKS_BACK);
        if (shownWeek.isAfter(thisMonday) || shownWeek.isBefore(furthestWeek)) {
            throw invalid("week", "a Monday from " + furthestWeek + " to " + thisMonday);
        }
        YearMonth earliestMonth = thisMonth.minusMonths(MONTHS_BACK);
        YearMonth shownMonth = askedMonth == null ? thisMonth : askedMonth;
        if (shownMonth.isAfter(thisMonth) || shownMonth.isBefore(earliestMonth)) {
            throw invalid("month", "a month from " + earliestMonth + " to " + thisMonth);
        }

        Core core = coreOf(shopId, plan, now);
        LocalDate approvedOn = core.approvedOn();
        People who = people.get(new PeopleKey(shopId, today), () -> guarded(light, () -> new People(
                SavedBy.of(store.savedBy(shopId)), fresh(shopId, today, approvedOn), onClozest(shopId))));
        LocalDate earliestWeek = earliestWeek(thisMonday, approvedOn);
        if (shownWeek.isBefore(earliestWeek)) {
            throw invalid("week", "a Monday from " + earliestWeek + " to " + thisMonday);
        }

        List<VisitsDay> days = shownWeek.equals(thisMonday)
                ? guarded(light, () -> weekDays(shopId, shownWeek, true, now, approvedOn, core.hours()))
                : pastWeeks.get(new WeekKey(shopId, shownWeek),
                        () -> guarded(light, () -> weekDays(shopId, shownWeek, false, now, approvedOn, core.hours())));
        // A first walk-in added a moment ago ends the empty state at once, even while the rest is cached
        boolean hasAny = core.hasAny()
                || days.stream().anyMatch(d -> d.done() > 0 || d.booked() > 0);
        MonthView monthView = plan.includes(SalonPlan.PRO)
                ? months.get(new MonthKey(shopId, shownMonth, today),
                        () -> guarded(light, () -> month(shopId, shownMonth, thisMonth, earliestMonth, today)))
                : null;
        return new DashboardView(plan.name(), now, approvedOn, hasAny, core.default14(),
                new VisitsView(shownWeek, thisMonday, earliestWeek, days), core.busy().withNext(next(shopId, core, now)),
                core.customers(), core.due(), core.back(), core.income(), monthView, who.saved(), who.fresh(),
                who.onClozest(), registrations.waiting(shopId, now));   // read every time: gone once he answered
    }

    /** The next time the emptiest window comes, never cached (its day may have been closed a moment ago); or null. */
    private QuietView next(UUID shopId, Core core, Instant now) {
        BusyView busy = core.busy();
        return !busy.ready() || busy.even() || busy.emptiest() == null ? null
                : quiet.next(shopId, busy.emptiest(), now).orElse(null);
    }

    /** What "Share free times" offers: today, tomorrow and the next emptiest time, each with whether any is free. */
    public FreeDays freeDays(UUID userId) {
        Caller c = access.caller(userId);
        if (!c.isOwner()) {
            throw SalonAccess.notAllowed();
        }
        requireReadsLeft(userId);
        UUID shopId = c.shopId();
        Instant now = clock.instant();
        Core core = coreOf(shopId, planOf(shopId), now);
        return guarded(light, () -> quiet.days(shopId, next(shopId, core, now), now));
    }

    /** People on a page of New on Clozest. */
    static final int NEW_PAGE = 30;

    /**
     * Who booked the salon on Clozest for the first time, and came: this month (the default) or the one before (400
     * VALIDATION_FAILED otherwise), the latest first.
     */
    public NewCustomers newCustomers(UUID userId, String month, AppointmentCursor after) {
        Caller c = access.caller(userId);
        if (!c.isOwner()) {
            throw SalonAccess.notAllowed();
        }
        YearMonth thisMonth = YearMonth.from(LocalDate.ofInstant(clock.instant(), SalonTime.ZONE));
        YearMonth asked = parseMonth(month);
        YearMonth shown = asked == null ? thisMonth : asked;
        if (shown.isAfter(thisMonth) || shown.isBefore(thisMonth.minusMonths(1))) {
            throw invalid("month", thisMonth.minusMonths(1) + " or " + thisMonth);
        }
        requireReadsLeft(userId);
        List<DashboardStore.FirstVisit> rows = guarded(light, () -> store.firstOnlinePage(c.shopId(),
                Availability.dayStart(shown.atDay(1)), Availability.dayStart(shown.plusMonths(1).atDay(1)), after,
                NEW_PAGE + 1));
        return new NewCustomers(shown.toString(), thisMonth.toString(), rows.size() > NEW_PAGE, rows.stream()
                .limit(NEW_PAGE).map(v -> new NewCustomer(v.id(), v.name(), v.at(), v.services())).toList());
    }

    private Core coreOf(UUID shopId, SalonPlan plan, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        return cores.get(new CoreKey(shopId, plan, today), () -> guarded(heavy, () -> core(shopId, plan, now, today)));
    }

    /**
     * A calendar year's recorded income, month by month: Pro (409 PLAN_FEATURE otherwise), the owner only. The months
     * come from the same statement as the Dashboard's income (DashboardStore.incomeByMonth), so the two always agree.
     * At most a year of one salon's visits, by its index; counted as one of the heavy reads (a big salon's year is as
     * much as its customers' parts) and kept 5 minutes, a year at a time.
     * @param asked null: this year; else from the year of approval, at most 5 back, to this year
     */
    public IncomeYearView incomeYear(UUID userId, Integer asked) {
        Caller c = access.caller(userId);
        if (!c.isOwner()) {
            throw SalonAccess.notAllowed();
        }
        requireReadsLeft(userId);
        UUID shopId = c.shopId();
        if (!planOf(shopId).includes(SalonPlan.PRO)) {
            throw new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Pro.");
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        int year = asked == null ? today.getYear() : asked;
        requireYear(year, today.getYear() - YEARS_BACK, today.getYear());   // before anything is read
        return years.get(new YearKey(shopId, year, today), () -> guarded(heavy, () -> year(shopId, year, now, today)));
    }

    private static void requireYear(int year, int earliest, int latest) {
        if (year < earliest || year > latest) {
            throw invalid("year", "a year from " + earliest + " to " + latest);
        }
    }

    // ---------- the sections ----------

    private Core core(UUID shopId, SalonPlan plan, Instant now, LocalDate today) {
        LocalDate approvedOn = store.firstApproved(shopId).map(a -> LocalDate.ofInstant(a, SalonTime.ZONE))
                .orElse(null);
        Map<Integer, BusyHours.Open> hours = new HashMap<>();
        for (DashboardStore.Hours h : store.hours(shopId)) {
            hours.put(h.weekday(), new BusyHours.Open(h.openMin(), h.closeMin()));
        }
        boolean hasAny = store.hasAny(shopId, now);
        boolean default14 = plan.includes(SalonPlan.GROW) && store.allDefault14(shopId);
        LocalDate thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        BusyView busy = busy(shopId, thisMonday, approvedOn, hours);
        RingView ring = null;
        DueView due = null;
        BackView back = null;
        if (plan.includes(SalonPlan.GROW)) {
            DashboardStore.Ring r = store.ring(shopId, now);
            ring = new RingView(r.total() >= MIN_CUSTOMERS, r.total(), r.fresh(), r.away(), r.regular(), r.other());
            DashboardStore.DueList d = store.due(shopId, now, today, today.plusDays(DUE_DAYS - 1L), DUE_SHOWN);
            due = new DueView(d.count(), autoShown(d.count(), d.auto()), d.items().stream()
                    .map(i -> new DueItem(i.id(), i.name(), i.service(), i.dueOn())).toList());
            List<DashboardStore.Cohort> cohorts = store.back(shopId, now, today);
            int newOnes = cohorts.stream().mapToInt(DashboardStore.Cohort::total).sum();
            back = new BackView(newOnes >= MIN_CUSTOMERS, cohorts.stream()
                    .map(m -> new BackMonth(YearMonth.from(m.month()).toString(), m.back(), m.total())).toList());
        }
        IncomeView income = plan.includes(SalonPlan.PRO) ? income(shopId, now, today, approvedOn) : null;
        return new Core(approvedOn, hours, hasAny, default14, busy, ring, due, back, income);
    }

    /**
     * How many of those due Clozest reminds, for older apps (the new ones say it without a number): only when 5 or more
     * are, and nobody or 5 or more aren't; 0 otherwise, which they don't show. One due customer and a 0 would tell the
     * owner that this customer stopped him.
     */
    static int autoShown(int due, int auto) {
        int others = due - auto;
        return auto >= 5 && (others == 0 || others >= 5) ? auto : 0;
    }

    private NewOnClozest fresh(UUID shopId, LocalDate today, LocalDate approvedOn) {
        YearMonth month = YearMonth.from(today);
        int[] n = store.firstOnline(shopId, Availability.dayStart(month.minusMonths(1).atDay(1)),
                Availability.dayStart(month.atDay(1)));
        boolean first = approvedOn == null || !YearMonth.from(approvedOn).isBefore(month);
        return new NewOnClozest(n[1], first ? null : n[0], first ? approvedOn : null);
    }

    private OnClozest onClozest(UUID shopId) {
        int[] n = store.onClozest(shopId);
        return new OnClozest(Few.of(n[1]), n[0]);
    }

    /**
     * Visits Monday to Sunday: completed visits each day; on this week also what is still to come. A day is closed
     * on a closed day or under a "Closed" block (both dated, so true for any week), and on this week also on a weekly
     * off (by the hours now; none when no hours are set at all). The weekly hours keep no history, so a past week is
     * never marked closed by today's hours: its days show the visits as they were.
     */
    private List<VisitsDay> weekDays(UUID shopId, LocalDate monday, boolean thisWeek, Instant now,
                                     LocalDate approvedOn, Map<Integer, BusyHours.Open> hours) {
        LocalDate sunday = monday.plusDays(6);
        Instant from = Availability.dayStart(monday);
        Instant to = Availability.dayStart(sunday.plusDays(1));
        Map<LocalDate, Integer> done = store.visitsPerDay(shopId, from, to);
        Map<LocalDate, Integer> booked = thisWeek ? store.bookedPerDay(shopId, now, to) : Map.of();
        Set<LocalDate> closed = store.closedDays(shopId, monday, sunday, from, to);
        List<VisitsDay> days = new ArrayList<>(7);
        for (LocalDate d = monday; !d.isAfter(sunday); d = d.plusDays(1)) {
            boolean weeklyOff = thisWeek && !hours.isEmpty() && !hours.containsKey(d.getDayOfWeek().getValue());
            days.add(new VisitsDay(d, done.getOrDefault(d, 0), booked.getOrDefault(d, 0),
                    weeklyOff || closed.contains(d), approvedOn == null || d.isBefore(approvedOn)));
        }
        return List.copyOf(days);
    }

    /**
     * Busy hours: for each weekday, its last 4 open days before this week (going back up to 8 weeks; a weekly off, a
     * closed day, a "Closed" block and a day before approval are never counted as an empty day), whole visits by hour.
     */
    private BusyView busy(UUID shopId, LocalDate thisMonday, LocalDate approvedOn, Map<Integer, BusyHours.Open> hours) {
        LocalDate first = thisMonday.minusWeeks(BUSY_WEEKS_LOOKED);
        Instant from = Availability.dayStart(first);
        Instant to = Availability.dayStart(thisMonday);
        Set<LocalDate> closed = store.closedDays(shopId, first, thisMonday.minusDays(1), from, to);
        Map<LocalDate, int[]> byDay = store.visitsPerDayHour(shopId, from, to);
        Map<Integer, int[]> byWeekday = new HashMap<>();
        int visits = 0;
        for (int weekday = 1; weekday <= 7; weekday++) {
            if (!hours.containsKey(weekday)) {
                continue;
            }
            int[] sum = new int[24];
            int counted = 0;
            LocalDate d = thisMonday.minusDays(8L - weekday);   // the last such weekday before this week
            for (; counted < BUSY_DAYS && !d.isBefore(first); d = d.minusWeeks(1)) {
                if (closed.contains(d) || approvedOn == null || d.isBefore(approvedOn)) {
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
        boolean ready = approvedOn != null && !approvedOn.isAfter(thisMonday.minusDays(BUSY_MIN_DAYS))
                && visits >= BUSY_MIN_VISITS && strip.fromHour() != null;
        return new BusyView(ready, visits, strip.fromHour(), strip.toHour(), strip.days(), window(strip.emptiest()),
                window(strip.busiest()), strip.even(), null);
    }

    private static BusyWindow window(BusyHours.Window w) {
        return w == null ? null : new BusyWindow(w.weekday(), w.from(), w.to(), w.visits());
    }

    /**
     * Recorded income for this month (so far) and the 5 before, and last month by this day and time: from its 1st
     * to the same day and clock time, or to its end when it is shorter (31 March compares with all of February).
     */
    private IncomeView income(UUID shopId, Instant now, LocalDate today, LocalDate approvedOn) {
        YearMonth thisMonth = YearMonth.from(today);
        YearMonth first = thisMonth.minusMonths(MONTHS_BACK);
        Map<YearMonth, Long> paise = new HashMap<>();
        for (DashboardStore.MonthIncome m : store.incomeByMonth(shopId, Availability.dayStart(first.atDay(1)), now)) {
            paise.put(YearMonth.from(m.month()), m.paise());
        }
        YearMonth approvedIn = approvedOn == null ? null : YearMonth.from(approvedOn);
        List<IncomeMonth> rows = new ArrayList<>();
        for (YearMonth m = first; !m.isAfter(thisMonth); m = m.plusMonths(1)) {
            rows.add(new IncomeMonth(m.toString(), paise.getOrDefault(m, 0L), m.equals(thisMonth),
                    approvedIn == null || m.isBefore(approvedIn)));
        }
        YearMonth last = thisMonth.minusMonths(1);
        Long lastByNow = null;
        if (approvedOn != null && !approvedOn.isAfter(last.atDay(1))) {
            Instant start = Availability.dayStart(last.atDay(1));
            Instant end;
            if (today.getDayOfMonth() > last.lengthOfMonth()) {
                end = Availability.dayStart(thisMonth.atDay(1));
            } else {
                LocalDateTime clockTime = LocalDateTime.ofInstant(now, SalonTime.ZONE);
                end = last.atDay(today.getDayOfMonth()).atTime(clockTime.toLocalTime()).atZone(SalonTime.ZONE)
                        .toInstant();
            }
            lastByNow = store.incomeBetween(shopId, start, end);
        }
        return new IncomeView(rows, lastByNow);
    }

    private IncomeYearView year(UUID shopId, int year, Instant now, LocalDate today) {
        LocalDate approvedOn = store.firstApproved(shopId).map(a -> LocalDate.ofInstant(a, SalonTime.ZONE))
                .orElse(null);
        int thisYear = today.getYear();
        int earliest = approvedOn == null ? thisYear
                : Math.max(thisYear - YEARS_BACK, Math.min(thisYear, approvedOn.getYear()));
        requireYear(year, earliest, thisYear);
        YearMonth thisMonth = YearMonth.from(today);
        YearMonth first = YearMonth.of(year, 1);
        YearMonth last = year == thisYear ? thisMonth : YearMonth.of(year, 12);
        // This year up to now; a past year to its end in India; with the year before, for the comparison, in one read
        Instant to = year == thisYear ? now : Availability.dayStart(last.plusMonths(1).atDay(1));
        Map<YearMonth, Long> paise = new HashMap<>();
        for (DashboardStore.MonthIncome m : store.incomeByMonth(shopId,
                Availability.dayStart((year > earliest ? first.minusYears(1) : first).atDay(1)), to)) {
            paise.put(YearMonth.from(m.month()), m.paise());
        }
        YearMonth approvedIn = approvedOn == null ? null : YearMonth.from(approvedOn);
        List<IncomeMonth> rows = new ArrayList<>(12);
        long total = 0;
        for (YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1)) {
            long p = paise.getOrDefault(m, 0L);
            total += p;
            rows.add(new IncomeMonth(m.toString(), p, m.equals(thisMonth),
                    approvedIn == null || m.isBefore(approvedIn)));
        }
        return new IncomeYearView(year, thisYear, earliest, total, rows, now,
                year == earliest ? null : compared(first, last, thisMonth, approvedOn, paise));
    }

    /** The months of this year that are over and were whole months here a year before too; null when there are none. */
    private static YearCompared compared(YearMonth first, YearMonth last, YearMonth thisMonth, LocalDate approvedOn,
                                         Map<YearMonth, Long> paise) {
        if (approvedOn == null) {
            return null;
        }
        YearMonth whole = approvedOn.getDayOfMonth() == 1 ? YearMonth.from(approvedOn)
                : YearMonth.from(approvedOn).plusMonths(1);
        YearMonth from = whole.plusYears(1).isAfter(first) ? whole.plusYears(1) : first;
        YearMonth to = last.equals(thisMonth) ? last.minusMonths(1) : last;
        if (from.isAfter(to)) {
            return null;
        }
        long now = 0;
        long before = 0;
        for (YearMonth m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            now += paise.getOrDefault(m, 0L);
            before += paise.getOrDefault(m.minusYears(1), 0L);
        }
        return new YearCompared(from.getMonthValue(), to.getMonthValue(), now, before, now - before);
    }

    /** Best services (the top 5 by income, then "Other services") and Each barber, for one month. */
    private MonthView month(UUID shopId, YearMonth month, YearMonth thisMonth, YearMonth earliest, LocalDate today) {
        Instant from = Availability.dayStart(month.atDay(1));
        Instant to = Availability.dayStart(month.plusMonths(1).atDay(1));
        int visits = store.visitsBetween(shopId, from, to);
        List<DashboardStore.ServiceRow> rows = store.services(shopId, from, to);
        List<ServiceItem> top = rows.stream().limit(SERVICES_SHOWN)
                .map(s -> new ServiceItem(s.name(), s.times(), s.paise())).toList();
        ServiceItem other = null;
        if (rows.size() > SERVICES_SHOWN) {
            int times = 0;
            long paise = 0;
            for (DashboardStore.ServiceRow s : rows.subList(SERVICES_SHOWN, rows.size())) {
                times += s.times();
                paise += s.paise();
            }
            other = new ServiceItem(null, times, paise);
        }
        List<BarberItem> barbers = store.barbers(shopId, from, to).stream().map(b -> {
            LocalDate added = b.createdAt() == null ? null : LocalDate.ofInstant(b.createdAt(), SalonTime.ZONE);
            boolean inside = added != null && YearMonth.from(added).equals(month);
            return new BarberItem(b.name(), b.visits(), b.paise(), inside ? added : null);
        }).toList();
        return new MonthView(month.toString(), thisMonth.toString(), earliest.toString(),
                visits >= MIN_MONTH_VISITS, visits, top, other, barbers);
    }

    // ---------- checks ----------

    private SalonPlan planOf(UUID shopId) {
        return plans.planOf(shopId).orElse(SalonPlan.START);
    }

    /** ‹ stops 12 weeks back, or at the week of approval if that is nearer (this week when never approved). */
    static LocalDate earliestWeek(LocalDate thisMonday, LocalDate approvedOn) {
        LocalDate twelveBack = thisMonday.minusWeeks(WEEKS_BACK);
        if (approvedOn == null) {
            return thisMonday;
        }
        LocalDate approvedWeek = approvedOn.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate earliest = approvedWeek.isAfter(twelveBack) ? approvedWeek : twelveBack;
        return earliest.isAfter(thisMonday) ? thisMonday : earliest;
    }

    private static LocalDate parseWeek(String week) {
        if (week == null || week.isBlank()) {
            return null;
        }
        try {
            LocalDate d = LocalDate.parse(week.strip());
            if (d.getDayOfWeek() != DayOfWeek.MONDAY) {
                throw invalid("week", "a Monday (YYYY-MM-DD)");
            }
            return d;
        } catch (DateTimeParseException e) {
            throw invalid("week", "a Monday (YYYY-MM-DD)");
        }
    }

    private static YearMonth parseMonth(String month) {
        if (month == null || month.isBlank()) {
            return null;
        }
        try {
            return YearMonth.parse(month.strip());
        } catch (DateTimeParseException e) {
            throw invalid("month", "a month (YYYY-MM)");
        }
    }

    private static ApiException invalid(String field, String what) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, what));
    }

    /** One read at a time per permit of that pool: 503 SERVICE_BUSY with Retry-After when its permits are taken. */
    private static <T> T guarded(Semaphore reads, Supplier<T> read) {
        if (!reads.tryAcquire()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(2);
        }
        try {
            return read.get();
        } finally {
            reads.release();
        }
    }

    /** 429 TOO_MANY_REQUESTS past the per-minute reads (Redis down: let through, as Customers does). */
    private void requireReadsLeft(UUID userId) {
        String key = "salon-dashboard:" + userId;
        try {
            if (!limits.tryHit(key, readsPerMinute, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        // The salon pages' own words: the partner app has them in every language (server.json)
                        "Too many salon pages at once. Wait a few seconds and try again.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the dashboard-read count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }
}
