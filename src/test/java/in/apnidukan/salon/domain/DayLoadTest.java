package in.apnidukan.salon.domain;

import in.apnidukan.salon.domain.Availability.BarberDay;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** How busy a day looks to customers, without a database. Tuesday 10 Nov 2026, times in India. */
class DayLoadTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 10);
    private static final UUID RAJU = new UUID(0, 1);
    private static final UUID SUNIL = new UUID(0, 2);
    private static final Instant ADDED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration HALF_HOUR = Duration.ofMinutes(30);

    @Test
    void anEmptySalonReadsManyFreeTimesWithTheFirstStart() {
        DayLoad.Result r = DayLoad.of(List.of(chair(RAJU, "10:00", "20:00", List.of(), HALF_HOUR)),
                at("10:07"), at("23:59")).orElseThrow();
        assertThat(r.level()).isEqualTo(DayLoad.Level.MANY);
        assertThat(r.firstFree()).isEqualTo(at("10:15"));
    }

    @Test
    void threeQuartersOfTheBookableTimeTakenIsFillingFast() {
        // 10:00-14:00 open (240 min), 180 min booked
        DayLoad.Result r = DayLoad.of(List.of(chair(RAJU, "10:00", "14:00",
                List.of(between("10:00", "13:00")), HALF_HOUR)), at("10:00"), at("23:59")).orElseThrow();
        assertThat(r.level()).isEqualTo(DayLoad.Level.FILLING);
        assertThat(r.firstFree()).isEqualTo(at("13:00"));
    }

    @Test
    void halfOrJustUnderThreeQuartersIsStillManyFreeTimes() {
        DayLoad.Result r = DayLoad.of(List.of(chair(RAJU, "10:00", "14:00",
                List.of(between("10:00", "12:45")), HALF_HOUR)), at("10:00"), at("23:59")).orElseThrow();
        assertThat(r.level()).isEqualTo(DayLoad.Level.MANY);
        assertThat(DayLoad.of(List.of(chair(RAJU, "10:00", "14:00", List.of(between("10:00", "12:00")), HALF_HOUR)), at("10:00"),
                at("23:59")).orElseThrow().level()).as("half").isEqualTo(DayLoad.Level.MANY);
    }

    @Test
    void noStartForTheShortestVisitIsFullEvenWithGapsLeft() {
        // 20-minute gaps between bookings, shortest service 30 minutes
        DayLoad.Result r = DayLoad.of(List.of(chair(RAJU, "10:00", "12:00",
                        List.of(between("10:00", "10:40"), between("11:00", "11:40")), HALF_HOUR)),
                at("10:00"), at("23:59")).orElseThrow();
        assertThat(r.level()).isEqualTo(DayLoad.Level.FULL);
        assertThat(r.firstFree()).isNull();
    }

    @Test
    void onlyTheBookablePartOfTheDayCounts() {
        // The morning was fully booked; from 13:00 on, nothing is: the rest of the day has many free times
        DayLoad.Result r = DayLoad.of(List.of(chair(RAJU, "10:00", "18:00",
                List.of(between("10:00", "13:00")), HALF_HOUR)), at("13:00"), at("23:59")).orElseThrow();
        assertThat(r.level()).isEqualTo(DayLoad.Level.MANY);
        assertThat(r.firstFree()).isEqualTo(at("13:00"));
    }

    @Test
    void theDayIsOverOrClosedGivesNothing() {
        assertThat(DayLoad.of(List.of(chair(RAJU, "10:00", "18:00", List.of(), HALF_HOUR)), at("18:30"),
                at("23:59"))).isEmpty();
        assertThat(DayLoad.of(List.of(), at("10:00"), at("23:59"))).isEmpty();
        assertThat(DayLoad.of(List.of(chair(RAJU, "10:00", "18:00", List.of(), HALF_HOUR)), at("12:00"),
                at("12:00"))).isEmpty();
    }

    @Test
    void timeHeldTwiceCountsOnceAndAnotherChairKeepsTheSalonOpen() {
        // Raju: a break over a booking (held once: 10:00-12:00 of 10:00-14:00); Sunil free with a longer shortest visit
        DayLoad.Result r = DayLoad.of(List.of(
                chair(RAJU, "10:00", "14:00", List.of(between("10:00", "12:00"), between("11:00", "12:00")),
                        HALF_HOUR),
                chair(SUNIL, "10:00", "14:00", List.of(between("10:00", "14:00")), Duration.ofMinutes(60))),
                at("10:00"), at("23:59")).orElseThrow();
        // 120 + 240 of 480 minutes taken
        assertThat(r.level()).isEqualTo(DayLoad.Level.FILLING);
        assertThat(r.firstFree()).isEqualTo(at("12:00"));
    }

    @Test
    void theFirstFreeStartIsTheEarliestOverEveryChair() {
        DayLoad.Result r = DayLoad.of(List.of(
                chair(RAJU, "10:00", "20:00", List.of(between("10:00", "15:00")), HALF_HOUR),
                chair(SUNIL, "10:00", "20:00", List.of(between("10:00", "11:30")), HALF_HOUR)),
                at("10:00"), at("23:59")).orElseThrow();
        assertThat(r.firstFree()).isEqualTo(at("11:30"));
    }

    @Test
    void breaksLeaveAndClosedDaysAreTimeOffNotTakenTime() {
        // A lunch break 13:00-14:00 of 10:00-14:00: three hours open, one booked: many free times
        Interval lunch = between("13:00", "14:00");
        DayLoad.Result r = DayLoad.of(List.of(new DayLoad.Chair(new BarberDay(RAJU, List.of(between("10:00", "14:00")),
                List.of(between("10:00", "11:00"), lunch), 60, ADDED, List.of(lunch)), HALF_HOUR)),
                at("10:00"), at("23:59")).orElseThrow();
        assertThat(r.level()).isEqualTo(DayLoad.Level.MANY);
        // A closed day (the whole day blocked): no bookable time, so nothing to say about it
        Interval closed = between("00:00", "23:59");
        assertThat(DayLoad.of(List.of(new DayLoad.Chair(new BarberDay(RAJU, List.of(between("10:00", "20:00")),
                List.of(closed), 0, ADDED, List.of(closed)), HALF_HOUR)), at("10:00"), at("23:59"))).isEmpty();
    }

    @Test
    void withoutCutsHolesOutOfBlocks() {
        assertThat(DayLoad.without(List.of(between("10:00", "14:00")), List.of(between("09:00", "10:30"),
                between("12:00", "12:30"), between("13:30", "15:00"))))
                .containsExactly(between("10:30", "12:00"), between("12:30", "13:30"));
    }

    @Test
    void mergeJoinsOverlappingAndTouchingTime() {
        assertThat(DayLoad.merge(List.of(between("11:00", "12:00"), between("10:00", "11:00"),
                between("11:30", "13:00"), between("14:00", "15:00"))))
                .containsExactly(between("10:00", "13:00"), between("14:00", "15:00"));
    }

    @Test
    void firstStartIsTheFirstOfTheOfferedStarts() {
        BarberDay raju = new BarberDay(RAJU, List.of(between("10:00", "12:00")),
                List.of(between("10:00", "10:30")), 30, ADDED);
        assertThat(Availability.firstStart(List.of(raju), HALF_HOUR, at("10:00"), at("12:00")))
                .contains(Availability.starts(List.of(raju), HALF_HOUR, at("10:00"), at("12:00")).get(0));
        assertThat(Availability.firstStart(List.of(raju), Duration.ofHours(3), at("10:00"), at("12:00"))).isEmpty();
    }

    private static DayLoad.Chair chair(UUID id, String from, String to, List<Interval> busy, Duration length) {
        return new DayLoad.Chair(new BarberDay(id, List.of(between(from, to)), busy, 0, ADDED), length);
    }

    private static Interval between(String from, String to) {
        return new Interval(at(from), at(to));
    }

    private static Instant at(String hhmm) {
        return DAY.atTime(LocalTime.parse(hhmm)).atZone(SalonTime.ZONE).toInstant();
    }
}
