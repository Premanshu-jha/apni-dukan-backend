package in.apnidukan.salon.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * How busy a salon is over part of one day, as customers see it before they open the salon (BookMyShow-style): many
 * free times, filling fast, or full. Pure arithmetic, no database: the barbers' days come from SalonCalendar.
 *
 * Breaks, leave and closed days take a barber's time out of his day rather than count as taken (a closed day has no
 * bookable time at all). Only the bookable part of the day counts ({@code from}, {@code until}: from now plus the salon's lead time to the
 * end of the day or of its booking window), so a salon whose morning is over isn't "filling fast" because of it.
 * Customers are never told how few bookings a salon has: an empty salon reads "Many free times".
 */
public final class DayLoad {

    /**
     * From this share of the bookable working time taken, the day is FILLING ("Filling fast"): little is left, so the words are true.
     * Half of it wasn't (dark patterns: false urgency).
     */
    public static final double FILLING_FROM = 0.75;

    public enum Level {
        /** Less than three quarters of the bookable working time is taken, and a start is free. */
        MANY,
        /** Three quarters or more is taken, and a start is still free. */
        FILLING,
        /** No start is free for even the shortest service. */
        FULL
    }

    /**
     * One barber's chair: his day, and the shortest visit he can take (the shortest service he does, or the length of
     * the services the customer chose).
     */
    public record Chair(Availability.BarberDay day, Duration length) {
    }

    /**
     * @param level     how busy the day is
     * @param firstFree the first free start in [from, until) on some chair; null when FULL
     */
    public record Result(Level level, Instant firstFree) {
    }

    private DayLoad() {
    }

    /**
     * The day's load over [from, until); empty when no chair has working time left in it (closed that day, or the
     * day's hours are over).
     */
    public static Optional<Result> of(List<Chair> chairs, Instant from, Instant until) {
        if (!until.isAfter(from)) {
            return Optional.empty();
        }
        Interval part = new Interval(from, until);
        long openMinutes = 0;
        long takenMinutes = 0;
        Instant firstFree = null;
        for (Chair c : chairs) {
            // His working time in the part, less his breaks, leave and closed days (not working then); what
            // customers took is the rest of his busy time inside it
            List<Interval> open = without(clip(c.day().working(), part), merge(c.day().blocks()));
            openMinutes += minutes(open);
            takenMinutes += taken(merge(c.day().busy()), open);
            Optional<Instant> first = Availability.firstStart(List.of(c.day()), c.length(), from, until);
            if (first.isPresent() && (firstFree == null || first.get().isBefore(firstFree))) {
                firstFree = first.get();
            }
        }
        if (openMinutes == 0) {
            return Optional.empty();
        }
        if (firstFree == null) {
            return Optional.of(new Result(Level.FULL, null));
        }
        boolean filling = takenMinutes >= Math.ceil(openMinutes * FILLING_FROM);
        return Optional.of(new Result(filling ? Level.FILLING : Level.MANY, firstFree));
    }

    /** The parts of these blocks inside {@code part}. */
    static List<Interval> clip(List<Interval> blocks, Interval part) {
        List<Interval> out = new ArrayList<>();
        for (Interval b : blocks) {
            Instant s = b.start().isAfter(part.start()) ? b.start() : part.start();
            Instant e = b.end().isBefore(part.end()) ? b.end() : part.end();
            if (e.isAfter(s)) {
                out.add(new Interval(s, e));
            }
        }
        return out;
    }

    /** Overlapping or touching stretches joined, so time held twice (a block over a booking) counts once. */
    static List<Interval> merge(List<Interval> busy) {
        List<Interval> sorted = busy.stream().sorted(Comparator.comparing(Interval::start)).toList();
        List<Interval> out = new ArrayList<>();
        for (Interval b : sorted) {
            if (!out.isEmpty() && !b.start().isAfter(out.get(out.size() - 1).end())) {
                Interval last = out.remove(out.size() - 1);
                out.add(new Interval(last.start(), b.end().isAfter(last.end()) ? b.end() : last.end()));
            } else {
                out.add(b);
            }
        }
        return out;
    }

    /** These blocks with the {@code holes} cut out of them (both sorted, holes merged). */
    static List<Interval> without(List<Interval> blocks, List<Interval> holes) {
        List<Interval> out = new ArrayList<>();
        for (Interval b : blocks) {
            Instant s = b.start();
            for (Interval h : holes) {
                if (!h.end().isAfter(s) || !h.start().isBefore(b.end())) {
                    continue;
                }
                if (h.start().isAfter(s)) {
                    out.add(new Interval(s, h.start()));
                }
                s = h.end().isAfter(s) ? h.end() : s;
                if (!s.isBefore(b.end())) {
                    break;
                }
            }
            if (s.isBefore(b.end())) {
                out.add(new Interval(s, b.end()));
            }
        }
        return out;
    }

    private static long taken(List<Interval> busy, List<Interval> open) {
        long sum = 0;
        for (Interval o : open) {
            sum += minutes(clip(busy, o));
        }
        return sum;
    }

    private static long minutes(List<Interval> blocks) {
        return blocks.stream().mapToLong(b -> b.length().toMinutes()).sum();
    }
}
