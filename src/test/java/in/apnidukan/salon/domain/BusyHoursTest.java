package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The Busy hours strip: columns, closed cells, the emptiest and busiest windows and "about equally busy". */
class BusyHoursTest {

    private static Map<Integer, BusyHours.Open> everyDay(int open, int close) {
        Map<Integer, BusyHours.Open> hours = new HashMap<>();
        for (int d = 1; d <= 7; d++) {
            hours.put(d, new BusyHours.Open(open, close));
        }
        return hours;
    }

    private static int[] at(int... visitsFromHour8) {
        int[] v = new int[24];
        System.arraycopy(visitsFromHour8, 0, v, 8, visitsFromHour8.length);
        return v;
    }

    private static Map<Integer, int[]> same(int[] day) {
        Map<Integer, int[]> m = new HashMap<>();
        for (int d = 1; d <= 7; d++) {
            m.put(d, day.clone());
        }
        return m;
    }

    @Test
    void columnsRunFromTheEarliestOpeningToTheLatestClosingWithPartHoursOpen() {
        Map<Integer, BusyHours.Open> hours = new HashMap<>();
        hours.put(1, new BusyHours.Open(9 * 60 + 30, 20 * 60));   // 9:30 to 8 PM
        hours.put(6, new BusyHours.Open(8 * 60, 21 * 60 + 15));   // Saturday till 9:15 PM
        BusyHours.Strip s = BusyHours.of(hours, Map.of());
        assertThat(s.fromHour()).isEqualTo(8);
        assertThat(s.toHour()).isEqualTo(22);
        assertThat(s.days()).hasSize(7);
        List<Integer> monday = s.days().get(0);
        assertThat(monday).hasSize(14);
        assertThat(monday.get(0)).as("8 AM on Monday: before opening").isNull();
        assertThat(monday.get(1)).as("9 AM: open from 9:30").isZero();
        assertThat(monday.get(12)).as("8 PM: closed at 8").isNull();
        assertThat(s.days().get(5).get(13)).as("Saturday 9 PM: open till 9:15").isZero();
        assertThat(s.days().get(1)).as("Tuesday: a weekly off").containsOnlyNulls();
    }

    @Test
    void theEmptiestIsTheFewestVisitsPerHourThenTheLongerThenTheEarlier() {
        // 8 AM to 2 PM every day: 10 10 0 0 0 10
        Map<Integer, int[]> v = same(at(10, 10, 0, 0, 0, 10));
        BusyHours.Strip s = BusyHours.of(everyDay(8 * 60, 14 * 60), v);
        // 10 AM to 1 PM (3 empty hours) beats the 2-hour windows inside it; Monday is the earliest
        assertThat(s.emptiest()).isEqualTo(new BusyHours.Window(1, 10, 13, 0));
        assertThat(s.busiest()).isEqualTo(new BusyHours.Window(1, 8, 10, 20));
        assertThat(s.even()).isFalse();
    }

    @Test
    void aWindowNeverCrossesAClosedHourAndIsAtMostFourHours() {
        Map<Integer, BusyHours.Open> hours = new HashMap<>();
        hours.put(3, new BusyHours.Open(8 * 60, 20 * 60));
        int[] wed = new int[24];
        Arrays.fill(wed, 8, 20, 5);
        wed[12] = 1;
        wed[13] = 1;
        wed[14] = 1;
        wed[15] = 1;
        wed[16] = 1;
        BusyHours.Strip s = BusyHours.of(hours, Map.of(3, wed));
        // Five quiet hours in a row: the window stops at 4 hours, the earliest of them
        assertThat(s.emptiest()).isEqualTo(new BusyHours.Window(3, 12, 16, 4));
        // Visits outside the hours never show
        int[] late = new int[24];
        late[21] = 50;
        BusyHours.Strip closed = BusyHours.of(hours, Map.of(3, late));
        assertThat(closed.busiest().visits()).isZero();
    }

    @Test
    void aSalonWithEvenlyBusyHoursHasNoEmptiestTimeToName() {
        // 6 6 5 6 6 6: the quietest 2 hours average 5.5, not under half the average (about 5.8)
        BusyHours.Strip s = BusyHours.of(everyDay(8 * 60, 14 * 60), same(at(6, 6, 5, 6, 6, 6)));
        assertThat(s.even()).isTrue();
        // 6 6 2 2 6 6: 2 an hour is under half of about 4.7
        assertThat(BusyHours.of(everyDay(8 * 60, 14 * 60), same(at(6, 6, 2, 2, 6, 6))).even()).isFalse();
    }

    @Test
    void noHoursSetMeansNoStrip() {
        BusyHours.Strip s = BusyHours.of(Map.of(), Map.of(1, at(3, 3)));
        assertThat(s.fromHour()).isNull();
        assertThat(s.days()).isEmpty();
        assertThat(s.emptiest()).isNull();
        assertThat(s.busiest()).isNull();
        assertThat(s.even()).isFalse();
    }
}
