package in.apnidukan.salon.service;

import in.apnidukan.salon.api.SalonDashboardResponses.BusyWindow;
import in.apnidukan.salon.api.SalonDashboardResponses.FreeDay;
import in.apnidukan.salon.api.SalonDashboardResponses.FreeDayKind;
import in.apnidukan.salon.api.SalonDashboardResponses.FreeDays;
import in.apnidukan.salon.api.SalonDashboardResponses.QuietView;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.DayLoad;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.Shift;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.SalonOpenDayRepository;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The Dashboard's "Fill my empty hours": the next date of the salon's emptiest time (BusyHours), and the days whose free
 * times are worth sharing. Read fresh each time: a day closed or an offer published a moment ago counts.
 */
@Component
public class QuietTime {

    private final SalonSetups setups;
    private final SalonLoads loads;
    private final SalonOpenDayRepository openDays;
    private final AppointmentStore appointments;

    public QuietTime(SalonSetups setups, SalonLoads loads, SalonOpenDayRepository openDays,
                     AppointmentStore appointments) {
        this.setups = setups;
        this.loads = loads;
        this.openDays = openDays;
        this.appointments = appointments;
    }

    /**
     * The next time this window comes: its weekday, from today (only while it hasn't started), leaving out closed days,
     * as far ahead as customers can book; empty when there is none, or the salon doesn't open then any more.
     */
    public Optional<QuietView> next(UUID shopId, BusyWindow window, Instant now) {
        Optional<Shift> open = openDays.findByShopIdOrderByWeekdayAsc(shopId).stream().map(d -> d.day())
                .filter(d -> d.weekday() == window.weekday()).findFirst();
        if (open.isEmpty()) {
            return Optional.empty();
        }
        // Whole hours in the strip; an offer must lie inside the opening hours
        int from = Math.max(window.from() * 60, open.get().startMin());
        int until = Math.min(window.to() * 60, open.get().endMin());
        if (from >= until) {
            return Optional.empty();
        }
        SalonSetups.Setup setup = setups.of(shopId);
        LocalDate today = day(now);
        LocalDate d = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.of(window.weekday())));
        if (d.equals(today) && LocalTime.ofInstant(now, SalonTime.ZONE).toSecondOfDay() / 60 >= from) {
            d = d.plusWeeks(1);
        }
        Set<LocalDate> closed = appointments.closures(shopId, now).stream()
                .map(c -> LocalDate.ofInstant(c.startsAt(), SalonTime.ZONE)).collect(Collectors.toSet());
        LocalDate first = d;
        while (closed.contains(d)) {
            d = d.plusWeeks(1);
        }
        if (d.isAfter(today.plusDays(setup.maxDaysAhead()))) {
            return Optional.empty();
        }
        LocalDate date = d;
        UUID offer = setup.offersFrom(date).stream().filter(o -> !o.startsOn().isAfter(date) && meets(o, from, until))
                .map(SalonOffer::id).findFirst().orElse(null);
        return Optional.of(new QuietView(date, SalonTime.format(from), SalonTime.format(until),
                d.equals(first) ? null : first, offer));
    }

    private static boolean meets(SalonOffer o, int from, int until) {
        return o.fromMin() == null || (o.fromMin() < until && from < o.toMin());
    }

    /**
     * Today, tomorrow and that next time, each with whether a start is still free for the first service that can be booked:
     * the one whose times the salon's web page shows for a shared day (SalonWebPageReads.day). A day with no opening time left
     * is left out. Empty while the salon takes no online bookings.
     */
    public FreeDays days(UUID shopId, QuietView next, Instant now) {
        SalonSetups.Current current = setups.current(shopId);
        List<FreeDay> out = new ArrayList<>();
        if (current.closedAt(now)) {
            return new FreeDays(false, out);
        }
        Set<UUID> first = current.setup().bookable().stream().limit(1).map(BookedService::serviceId).collect(Collectors.toSet());
        LocalDate today = day(now);
        for (LocalDate d : List.of(today, today.plusDays(1))) {
            loads.part(current, first, d, null, null, now).ifPresent(r -> out.add(new FreeDay(d.equals(today)
                    ? FreeDayKind.TODAY : FreeDayKind.TOMORROW, d, null, null, free(r), link(shopId, d))));
        }
        if (next != null) {
            boolean free = loads.part(current, first, next.date(), SalonTime.minutes("from", next.from()),
                    SalonTime.minutes("until", next.until()), now).map(QuietTime::free).orElse(false);
            out.add(new FreeDay(FreeDayKind.EMPTIEST, next.date(), next.from(), next.until(), free,
                    link(shopId, next.date())));
        }
        return new FreeDays(true, out);
    }

    private static boolean free(DayLoad.Result r) {
        return r.firstFree() != null;
    }

    /** The salon's page opened on a day: the same path on clozest.in and in the customer app. */
    static String link(UUID shopId, LocalDate day) {
        return "/salons/" + shopId + "?day=" + day;
    }

    private static LocalDate day(Instant now) {
        return LocalDate.ofInstant(now, SalonTime.ZONE);
    }
}
