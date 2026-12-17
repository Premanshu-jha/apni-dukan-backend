package in.apnidukan.salon.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The Dashboard's Busy hours strip, worked out from whole visits (never averages): for each weekday, the visits
 * starting in each hour over its last few open days (SalonDashboard picks them), and the salon's opening hours.
 *
 * <ul>
 *   <li>Columns: each hour from the earliest opening to the latest closing in the week. A cell is open when any part
 *       of its hour is inside that day's hours; else it is closed (null). A weekday without hours is closed all day.
 *   <li>Emptiest: the open window of 2 to 4 hours in a row on one day with the fewest visits per hour; a tie goes to
 *       the longer window, then the earlier one (Monday first, then the earlier hour).
 *   <li>Busiest: the open 2-hour window with the most visits; a tie goes to the earlier one.
 *   <li>Even: the emptiest window is not under half the salon's average open hour (then the app says "Your open hours
 *       are about equally busy" and shows no offer button).
 * </ul>
 */
public final class BusyHours {

    /** The shortest and longest emptiest window, in hours; the busiest window is the shortest. */
    static final int MIN_WINDOW = 2;
    static final int MAX_WINDOW = 4;

    private BusyHours() {
    }

    /** A day's opening hours (minutes after midnight; close may be 1440). */
    public record Open(int openMin, int closeMin) {
    }

    /** A window of hours on one weekday (1 = Monday), [from, to) as hours of the day, with its visits. */
    public record Window(int weekday, int from, int to, int visits) {
    }

    /**
     * The strip.
     * @param fromHour the first column's hour (null: the salon has no hours set, so there is no strip)
     * @param toHour   the hour after the last column
     * @param days     7 rows, Monday first, each with one cell per column (null: closed)
     */
    public record Strip(Integer fromHour, Integer toHour, List<List<Integer>> days, Window emptiest, Window busiest,
                        boolean even) {

        public Strip {
            days = List.copyOf(days);
        }
    }

    /**
     * @param hours  each open weekday's hours (1 = Monday; a weekday not in the map is closed)
     * @param visits each weekday's visits by the hour of their start (24 numbers; a weekday may be missing)
     */
    public static Strip of(Map<Integer, Open> hours, Map<Integer, int[]> visits) {
        if (hours.isEmpty()) {
            return new Strip(null, null, List.of(), null, null, false);
        }
        int from = 24;
        int to = 0;
        for (Open o : hours.values()) {
            from = Math.min(from, o.openMin() / 60);
            to = Math.max(to, (o.closeMin() + 59) / 60);
        }
        List<List<Integer>> days = new ArrayList<>(7);
        Window emptiest = null;
        Window busiest = null;
        long openCells = 0;
        long openVisits = 0;
        for (int weekday = 1; weekday <= 7; weekday++) {
            Open o = hours.get(weekday);
            int[] v = visits.getOrDefault(weekday, new int[24]);
            List<Integer> row = new ArrayList<>(to - from);
            for (int h = from; h < to; h++) {
                boolean open = o != null && h * 60 < o.closeMin() && (h + 1) * 60 > o.openMin();
                row.add(open ? v[h] : null);
                if (open) {
                    openCells++;
                    openVisits += v[h];
                }
            }
            days.add(Collections.unmodifiableList(row));
            for (int start = 0; start < row.size(); start++) {
                int sum = 0;
                for (int len = 1; len <= MAX_WINDOW && start + len <= row.size(); len++) {
                    Integer cell = row.get(start + len - 1);
                    if (cell == null) {
                        break;
                    }
                    sum += cell;
                    if (len < MIN_WINDOW) {
                        continue;
                    }
                    Window w = new Window(weekday, from + start, from + start + len, sum);
                    if (emptier(w, emptiest)) {
                        emptiest = w;
                    }
                    if (len == MIN_WINDOW && (busiest == null || w.visits() > busiest.visits())) {
                        busiest = w;
                    }
                }
            }
        }
        // even: emptiest per hour >= half the average open hour, i.e. 2 × visits × cells >= open visits × hours
        boolean even = emptiest != null && openCells > 0
                && 2L * emptiest.visits() * openCells >= openVisits * (long) (emptiest.to() - emptiest.from());
        return new Strip(from, to, days, emptiest, busiest, even);
    }

    /** Fewer visits per hour, then longer, then earlier (windows come in week and hour order, so a later one isn't). */
    private static boolean emptier(Window w, Window best) {
        if (best == null) {
            return true;
        }
        long a = (long) w.visits() * (best.to() - best.from());
        long b = (long) best.visits() * (w.to() - w.from());
        if (a != b) {
            return a < b;
        }
        return w.to() - w.from() > best.to() - best.from();
    }
}
