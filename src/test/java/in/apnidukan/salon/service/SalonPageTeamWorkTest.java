package in.apnidukan.salon.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** When "somebody in this photo is under 18" rings: never twice in a night (Deepak's R3). */
class SalonPageTeamWorkTest {

    @ParameterizedTest
    @CsvSource({
        // told at, now, the last ring
        "2026-12-30T12:00, 2026-12-30T12:29, 2026-12-30T12:00",
        "2026-12-30T12:00, 2026-12-30T12:30, 2026-12-30T12:30",
        "2026-12-30T12:00, 2026-12-30T17:00, 2026-12-30T16:00",
        // Nothing after 10 PM of what came before, and again at 8
        "2026-12-30T21:15, 2026-12-30T21:50, 2026-12-30T21:45",
        "2026-12-30T21:15, 2026-12-31T03:00, 2026-12-30T21:45",
        "2026-12-30T21:15, 2026-12-31T07:59, 2026-12-30T21:45",
        "2026-12-30T21:15, 2026-12-31T08:00, 2026-12-31T08:00",
        "2026-12-30T21:15, 2026-12-31T09:15, 2026-12-31T09:15",
        // Came at night: once then, once at 8
        "2026-12-31T01:10, 2026-12-31T01:10, 2026-12-31T01:10",
        "2026-12-31T01:10, 2026-12-31T06:30, 2026-12-31T01:10",
        "2026-12-31T01:10, 2026-12-31T08:05, 2026-12-31T08:00",
        "2026-12-30T22:00, 2026-12-30T23:59, 2026-12-30T22:00",
        // The second night is quiet too
        "2026-12-30T12:00, 2026-12-31T02:00, 2026-12-30T22:00",
        "2026-12-30T12:00, 2027-01-01T03:00, 2026-12-31T22:00"
    })
    void onceAtNightAndAgainAtEight(String told, String now, String ring) {
        assertThat(SalonPageTeamWork.latestByDay(at(told), at(now))).isEqualTo(at(ring));
    }

    private static Instant at(String india) {
        return Instant.parse(india + ":00+05:30");
    }
}
