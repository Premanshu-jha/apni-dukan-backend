package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.PrivateTotal;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the Dashboard endpoints return (SalonDashboardController). Dates are India dates (YYYY-MM-DD), months
 * YYYY-MM, money in paise. A section the salon's plan doesn't include is null (START: visits and busy; GROW adds
 * customers, due and back; PRO adds income and month).
 */
public final class SalonDashboardResponses {

    private SalonDashboardResponses() {
    }

    /** Whether the app shows the Dashboard tab (the owner only), and the salon's plan. */
    public record DashboardStatus(boolean enabled, String plan) {
    }

    /**
     * The whole Dashboard.
     * @param plan        START, GROW or PRO (a salon without its own has the default plan, see SalonDashboard)
     * @param readAt      when these numbers were read (the heavier sections may be up to 5 minutes older)
     * @param approvedOn  the day the salon was first approved (null if never)
     * @param hasAny      any visit or booking still to come at all (false: the app's empty state)
     * @param default14   every active service still has the default "come back after 14 days" (V34)
     * @param saved       how many people saved the salon (every plan)
     * @param newOnClozest who booked it on Clozest for the first time, and came (every plan)
     * @param customersOnClozest how many of its customers book in the app (every plan)
     * @param registrationWaiting the owner is asked about the business's registration (GET /salon/registration)
     */
    public record DashboardView(String plan, Instant readAt, LocalDate approvedOn, boolean hasAny, boolean default14,
                                VisitsView visits, BusyView busy, RingView customers, DueView due, BackView back,
                                IncomeView income, MonthView month, SavedBy saved,
                                NewOnClozest newOnClozest, OnClozest customersOnClozest,
                                boolean registrationWaiting) {
    }

    /**
     * People whose first online booking here that was done is in the month (India), its own staff and deleted accounts
     * left out. Some may have come before without the app.
     * @param lastMonth null while it is the salon's first month
     * @param since     the day it was approved, only in its first month
     */
    public record NewOnClozest(int thisMonth, Integer lastMonth, LocalDate since) {
    }

    /**
     * "12 of your 80 customers use Clozest": the customers of the Customers page, and those of them who booked in the
     * app. A walk-in whose number has an account isn't counted: the salon isn't told that.
     */
    public record OnClozest(SalonOfferResponses.Few onClozest, int customers) {
    }

    /**
     * A page of the people of NewOnClozest, the latest first.
     * @param month the month shown; {@code thisMonth} and the one before can be asked for
     * @param more  another page: ask with the last one's at and id
     */
    public record NewCustomers(String month, String thisMonth, boolean more, List<NewCustomer> customers) {

        public NewCustomers {
            customers = List.copyOf(customers);
        }
    }

    /**
     * @param id       the customer's, as on Customers
     * @param at       that first visit's start
     * @param services its services, in the order chosen
     */
    public record NewCustomer(UUID id, String name, Instant at, List<String> services) {

        public NewCustomer {
            services = List.copyOf(services);
        }
    }

    /**
     * The next time the emptiest window comes.
     * @param from      "HH:mm", inside the opening hours
     * @param closedOn  the date it would have been, had the salon not closed that day; null: it is the very next one
     * @param offerId   the salon's offer running then; null for none
     */
    public record QuietView(LocalDate date, String from, String until, LocalDate closedOn, UUID offerId) {
    }

    public enum FreeDayKind { TODAY, TOMORROW, EMPTIEST }

    /**
     * A day to share.
     * @param from  EMPTIEST only: the part of the day
     * @param free  a time is still free in it
     * @param link  the page to share, after https://clozest.in
     */
    public record FreeDay(FreeDayKind kind, LocalDate date, String from, String until, boolean free, String link) {
    }

    /** @param takingBookings false while bookings are paused or the subscription lapsed: nothing to share */
    public record FreeDays(boolean takingBookings, List<FreeDay> days) {

        public FreeDays {
            days = List.copyOf(days);
        }
    }

    /**
     * How many people saved the salon, its own staff left out; never who, nor the exact number.
     * @param count       rounded down to a step (PrivateTotal: 5, 10, 20, 30...); null while there are fewer than 5, 0
     *                    included
     * @param fewerThan5  "Fewer than 5 people saved your salon"
     */
    public record SavedBy(Integer count, boolean fewerThan5) {

        public static SavedBy of(int people) {
            int step = PrivateTotal.step(people);
            return step == 0 ? new SavedBy(null, true) : new SavedBy(step, false);
        }
    }

    /**
     * One week's visits, Monday to Sunday.
     * @param week         its Monday
     * @param thisWeek     this week's Monday (› stops here)
     * @param earliestWeek the furthest week back (‹ stops here): 12 weeks, or the week of approval if nearer
     */
    public record VisitsView(LocalDate week, LocalDate thisWeek, LocalDate earliestWeek, List<VisitsDay> days) {

        public VisitsView {
            days = List.copyOf(days);
        }
    }

    /**
     * @param done           completed visits that day
     * @param booked         this week only: bookings and walk-ins kept for later still to come (else 0)
     * @param closed         a weekly off (the salon's hours now), a closed day, or a "Closed" block
     * @param beforeApproval before the salon was approved
     */
    public record VisitsDay(LocalDate date, int done, int booked, boolean closed, boolean beforeApproval) {
    }

    /**
     * Busy hours over each weekday's last 4 open days (up to 8 weeks back).
     * @param ready   4 weeks since approval and at least 100 visits on those days; else the app shows the wait line
     * @param visits  the visits on those days
     * @param fromHour the first column (null: no hours set)
     * @param days    7 rows, Monday first; one cell per hour from fromHour to toHour, null where closed
     * @param even    the open hours are about equally busy (no emptiest time to name, no offer button)
     * @param next    the next time the emptiest window comes; null unless ready and not even, or when none comes while
     *                customers can book
     */
    public record BusyView(boolean ready, int visits, Integer fromHour, Integer toHour, List<List<Integer>> days,
                           BusyWindow emptiest, BusyWindow busiest, boolean even, QuietView next) {

        public BusyView {
            days = List.copyOf(days);
        }

        public BusyView withNext(QuietView at) {
            return new BusyView(ready, visits, fromHour, toHour, days, emptiest, busiest, even, at);
        }
    }

    /** weekday: 1 = Monday; from and to: hours of the day, [from, to). */
    public record BusyWindow(int weekday, int from, int to, int visits) {
    }

    /**
     * The customers, each in one group: new, then haven't come lately, then regulars, then the rest.
     * @param ready at least 10 customers (else the wait line with the total)
     */
    public record RingView(boolean ready, int total, int fresh, int away, int regular, int other) {
    }

    /**
     * Customers due today to 6 days ahead, soonest first: how many, the first 4.
     * @param auto always 0, for older apps (they then say nothing): how many Clozest reminds would show who stopped the
     *             salon as soon as one more customer is due
     */
    public record DueView(int count, int auto, List<DueItem> items) {

        public DueView {
            items = List.copyOf(items);
        }
    }

    /**
     * id: their id as on Customers (GET /salon/customers/{id}). name: null when there is none (the app says
     * "Customer"). No per-customer reminder flag: it would show that a customer turned come-back reminders off
     * (DueView.auto counts them instead).
     */
    public record DueItem(UUID id, String name, String service, LocalDate dueOn) {
    }

    /**
     * New customers of the latest 3 months whose 60 days have passed, latest first.
     * @param ready at least 10 of them in all
     */
    public record BackView(boolean ready, List<BackMonth> months) {

        public BackView {
            months = List.copyOf(months);
        }
    }

    public record BackMonth(String month, int back, int total) {
    }

    /**
     * This month and the 5 before, oldest first.
     * @param lastMonthByNowPaise last month from the 1st to this day and time (capped at its end); null until the
     *                            whole of last month was after approval
     */
    public record IncomeView(List<IncomeMonth> months, Long lastMonthByNowPaise) {

        public IncomeView {
            months = List.copyOf(months);
        }
    }

    /**
     * A calendar year's recorded income (Pro), by the same rule as IncomeView: the booked prices of completed visits,
     * on the India day each started.
     * @param thisYear     this year (the pager stops here)
     * @param earliestYear the furthest year back: 5 years, or the year of approval if nearer
     * @param totalPaise   the months' sum
     * @param comparedWithYearBefore the same full months of the year before; null when they have none in common
     * @param months       January to December; of this year, up to this month
     * @param readAt       when it was read (up to 5 minutes ago)
     */
    public record IncomeYearView(int year, int thisYear, int earliestYear, long totalPaise, List<IncomeMonth> months,
                                 Instant readAt, YearCompared comparedWithYearBefore) {

        public IncomeYearView {
            months = List.copyOf(months);
        }
    }

    /**
     * This year's full months beside the same months a year before: only months that are over, and that the salon was
     * here for from their first day in both years. They always follow one another.
     * @param fromMonth       the first of them, 1 to 12 ({@code toMonth}: the last)
     * @param paise           their sum this year; {@code yearBeforePaise}: the same months' a year before
     * @param differencePaise {@code paise} less {@code yearBeforePaise}: negative when it was less
     */
    public record YearCompared(int fromMonth, int toMonth, long paise, long yearBeforePaise, long differencePaise) {
    }

    /** soFar: this month (not over yet); beforeApproval: the whole month was before approval. */
    public record IncomeMonth(String month, long paise, boolean soFar, boolean beforeApproval) {
    }

    /**
     * Best services and Each barber for one month.
     * @param ready  at least 10 visits done that month (else the wait line)
     */
    public record MonthView(String month, String thisMonth, String earliestMonth, boolean ready, int visits,
                            List<ServiceItem> services, ServiceItem other, List<BarberItem> barbers) {

        public MonthView {
            services = List.copyOf(services);
            barbers = List.copyOf(barbers);
        }
    }

    /** A service (its name now) or "Other services" (name null): times done and recorded income. */
    public record ServiceItem(String name, int count, long paise) {
    }

    /** from: the day the barber was added, when inside the month shown. */
    public record BarberItem(String name, int visits, long paise, LocalDate from) {
    }
}
