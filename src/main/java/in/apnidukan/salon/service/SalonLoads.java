package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.Availability.BarberDay;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.DayLoad;
import in.apnidukan.salon.domain.Interval;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.AppointmentStore;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * How busy salons are, for customers deciding where and when to book: the label on each salon card ("Many free
 * times · Next free 11:30 AM", "Filling fast", "Full today") and the colour of each day button in "Pick a time".
 *
 * Everything comes from what free-time checks already keep in memory per server (SalonSetups: the setup under its
 * setup_version; SalonCalendar: each salon's busy time per day under its change counter), so it is never out of date
 * and costs nothing while the salons are unchanged: a page of cards is one query for all its salons' counters, plus
 * one for the busy time of the salons that changed since this server last read them.
 */
@Component
public class SalonLoads {

    /** A card looks this many days past today for the next free time (and for the next day the salon works). */
    static final int CARD_DAYS_AHEAD = 7;

    /**
     * A salon card's load.
     * @param date     the day the level is about: today while it still has bookable time, else the next day the
     *                 salon works within its booking window
     * @param level    how busy that day is
     * @param nextFree the first free start from now on (that day or later, at most CARD_DAYS_AHEAD days ahead and
     *                 inside the salon's booking window); null if there is none
     */
    public record CardLoad(LocalDate date, DayLoad.Level level, Instant nextFree) {
    }

    /**
     * A day button's colour for the chosen services.
     * @param level null when the salon can't be booked that day at all (closed, nobody works, the day is over, or
     *              outside the booking window)
     */
    public record DayStatus(LocalDate date, DayLoad.Level level) {
    }

    private final SalonCalendar calendar;

    public SalonLoads(SalonCalendar calendar) {
        this.calendar = calendar;
    }

    /**
     * Each salon's card load (a salon with no barber doing any service, or no working time in its window this week,
     * has none). The page's counters are one statement; setups this server doesn't hold yet are read together (one
     * statement per table for the whole page, SalonSetups.currentAll); today's and tomorrow's busy time of the salons
     * that changed is one statement, and a later day is read only for the salons not settled yet (full or closed until
     * then). While the salons are unchanged: the counters only.
     * @param salons the page's setups and counters (SalonSetups.currentAll), which its offers are read from too
     */
    public Map<UUID, CardLoad> forCards(Collection<SalonSetups.Current> salons, Instant now) {
        Map<UUID, CardLoad> out = new HashMap<>();
        if (salons.isEmpty()) {
            return out;
        }
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        List<Pending> pending = new ArrayList<>();
        for (SalonSetups.Current c : salons) {
            List<SalonSetups.Barber> barbers = new ArrayList<>();
            Map<UUID, Duration> shortest = shortestByBarber(c.setup(), barbers);
            if (barbers.isEmpty()) {
                continue;
            }
            Interval window = calendar.window(c.setup(), now);
            LocalDate last = LocalDate.ofInstant(window.end().minusNanos(1), SalonTime.ZONE);
            if (last.isAfter(today.plusDays(CARD_DAYS_AHEAD))) {
                last = today.plusDays(CARD_DAYS_AHEAD);
            }
            pending.add(new Pending(c, barbers, shortest, window, last));
        }
        calendar.preload(pending.stream().map(Pending::current).toList(), today, today.plusDays(1));
        for (LocalDate d = today; !pending.isEmpty() && !d.isAfter(today.plusDays(CARD_DAYS_AHEAD));
             d = d.plusDays(1)) {
            LocalDate date = d;
            // A salon past the end of its booking window: settled. One that was full (or closed) every day of it keeps
            // its label, with no next free time (a window shorter than CARD_DAYS_AHEAD ends here)
            for (java.util.Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
                Pending p = it.next();
                if (p.last().isBefore(date)) {
                    if (p.date != null) {
                        out.put(p.current().shopId(), new CardLoad(p.date, p.level, null));
                    }
                    it.remove();
                }
            }
            if (date.isAfter(today.plusDays(1))) {
                calendar.preload(pending.stream().map(Pending::current).toList(), date, date);
            }
            List<Pending> settled = new ArrayList<>();
            for (Pending p : pending) {
                List<BarberDay> days = calendar.setupDays(p.current(), p.barbers(), date);
                Optional<DayLoad.Result> r = DayLoad.of(chairs(days, p.shortest()), from(p.window(), date),
                        until(p.window(), date));
                if (r.isEmpty()) {
                    continue;
                }
                if (p.date == null) {
                    p.date = date;
                    p.level = r.get().level();
                }
                if (r.get().firstFree() != null) {
                    out.put(p.current().shopId(), new CardLoad(p.date, p.level, r.get().firstFree()));
                    settled.add(p);
                }
            }
            pending.removeAll(settled);
        }
        // Full (or closed) for the rest of the week: the label, without a next free time
        for (Pending p : pending) {
            if (p.date != null) {
                out.put(p.current().shopId(), new CardLoad(p.date, p.level, null));
            }
        }
        return out;
    }

    /**
     * The day buttons' colours for these services and barbers, from today to colouredUntil (the end of the booking
     * window, at most DAYS_COLOURED days ahead): one read for those days (none while the salon is unchanged), which
     * also serves the day whose free times are being checked when it is one of them.
     * @param movingRows a booking being moved: the window's busy time already read without it (its own time counts
     *                   as free); null otherwise
     */
    public List<DayStatus> days(SalonSetups.Current current, List<SalonSetups.Barber> barbers, Duration length,
                                Instant now, List<AppointmentStore.Busy> movingRows) {
        Interval window = calendar.window(current.setup(), now);
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        LocalDate last = colouredUntil(current, now);
        if (movingRows == null) {
            calendar.preload(List.of(current), today, last);
        }
        List<DayStatus> out = new ArrayList<>();
        for (LocalDate d = today; !d.isAfter(last); d = d.plusDays(1)) {
            List<BarberDay> days = movingRows == null ? calendar.setupDays(current, barbers, d)
                    : SalonCalendar.daysFrom(barbers, d, movingRows);
            List<DayLoad.Chair> chairs = days.stream().map(b -> new DayLoad.Chair(b, length)).toList();
            out.add(new DayStatus(d, DayLoad.of(chairs, from(window, d), until(window, d))
                    .map(DayLoad.Result::level).orElse(null)));
        }
        return out;
    }

    /**
     * The last day the day buttons are coloured: the end of the booking window, at most DAYS_COLOURED days ahead (a
     * salon taking bookings 30 days ahead isn't read and kept in memory for a month of days on every change; later
     * days have buttons without a colour).
     */
    public LocalDate colouredUntil(SalonSetups.Current current, Instant now) {
        Interval window = calendar.window(current.setup(), now);
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        LocalDate last = LocalDate.ofInstant(window.end().minusNanos(1), SalonTime.ZONE);
        return last.isAfter(today.plusDays(DAYS_COLOURED)) ? today.plusDays(DAYS_COLOURED) : last;
    }

    /** Day buttons coloured at most this many days past today. */
    static final int DAYS_COLOURED = 14;

    /**
     * How busy part of one day is for whoever does one of these services: his chair with the shortest of them. Empty when
     * nobody of them works in it, or it is over or past the booking window.
     * @param services null for any
     * @param fromMin  the part of the day, minutes after midnight; both null: all of it
     */
    public Optional<DayLoad.Result> part(SalonSetups.Current current, java.util.Set<UUID> services, LocalDate date,
                                         Integer fromMin, Integer toMin, Instant now) {
        List<DayLoad.Chair> chairs = new ArrayList<>();
        Map<UUID, Duration> shortest = new HashMap<>();
        List<SalonSetups.Barber> barbers = new ArrayList<>();
        for (SalonSetups.Barber b : current.setup().barbers()) {
            current.setup().services().stream()
                    .filter(s -> b.serviceIds().contains(s.serviceId())
                            && (services == null || services.contains(s.serviceId())))
                    .mapToInt(BookedService::durationMin).min().ifPresent(min -> {
                        shortest.put(b.id(), Duration.ofMinutes(min));
                        barbers.add(b);
                    });
        }
        if (barbers.isEmpty()) {
            return Optional.empty();
        }
        for (BarberDay d : calendar.setupDays(current, barbers, date)) {
            chairs.add(new DayLoad.Chair(d, shortest.get(d.staffId())));
        }
        Interval window = calendar.window(current.setup(), now);
        Instant midnight = Availability.dayStart(date);
        Instant from = from(window, date);
        Instant until = until(window, date);
        if (fromMin != null && midnight.plusSeconds(60L * fromMin).isAfter(from)) {
            from = midnight.plusSeconds(60L * fromMin);
        }
        if (toMin != null && midnight.plusSeconds(60L * toMin).isBefore(until)) {
            until = midnight.plusSeconds(60L * toMin);
        }
        return DayLoad.of(chairs, from, until);
    }

    /** The active barbers who do at least one active service, each with the shortest of them. */
    private static Map<UUID, Duration> shortestByBarber(SalonSetups.Setup setup, List<SalonSetups.Barber> doing) {
        Map<UUID, Duration> shortest = new HashMap<>();
        for (SalonSetups.Barber b : setup.barbers()) {
            setup.services().stream()
                    .filter(s -> b.serviceIds().contains(s.serviceId()))
                    .mapToInt(BookedService::durationMin)
                    .min()
                    .ifPresent(min -> {
                        shortest.put(b.id(), Duration.ofMinutes(min));
                        doing.add(b);
                    });
        }
        return shortest;
    }

    private static List<DayLoad.Chair> chairs(List<BarberDay> days, Map<UUID, Duration> shortest) {
        return days.stream().map(d -> new DayLoad.Chair(d, shortest.get(d.staffId()))).toList();
    }

    private static Instant from(Interval window, LocalDate date) {
        Instant start = Availability.dayStart(date);
        return window.start().isAfter(start) ? window.start() : start;
    }

    private static Instant until(Interval window, LocalDate date) {
        Instant end = Availability.dayStart(date.plusDays(1));
        return window.end().isBefore(end) ? window.end() : end;
    }

    /** A salon still being worked out: the first day with bookable time, then the first free start. */
    private static final class Pending {
        private final SalonSetups.Current current;
        private final List<SalonSetups.Barber> barbers;
        private final Map<UUID, Duration> shortest;
        private final Interval window;
        private final LocalDate last;
        private LocalDate date;
        private DayLoad.Level level;

        Pending(SalonSetups.Current current, List<SalonSetups.Barber> barbers, Map<UUID, Duration> shortest,
                Interval window, LocalDate last) {
            this.current = current;
            this.barbers = barbers;
            this.shortest = shortest;
            this.window = window;
            this.last = last;
        }

        SalonSetups.Current current() {
            return current;
        }

        List<SalonSetups.Barber> barbers() {
            return barbers;
        }

        Map<UUID, Duration> shortest() {
            return shortest;
        }

        Interval window() {
            return window;
        }

        LocalDate last() {
            return last;
        }
    }
}
