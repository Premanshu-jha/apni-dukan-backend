package in.apnidukan.salon.service;

import in.apnidukan.salon.repo.BookingAlertStore.Missed;
import in.apnidukan.salon.repo.BookingAlertStore.Why;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BookingAlertTeamWorkTest {

    private static final Instant NOON = Instant.parse("2026-12-30T06:30:00Z");

    @Test
    void saysTheDayTheTimeAndHowSoon() {
        assertThat(BookingAlertTeamWork.when(NOON.plusSeconds(30), NOON)).isEqualTo("today, 12:00 PM (now)");
        assertThat(BookingAlertTeamWork.when(NOON.plusSeconds(60), NOON)).isEqualTo("today, 12:01 PM (in 1 minute)");
        assertThat(BookingAlertTeamWork.when(NOON.plusSeconds(3600), NOON)).isEqualTo("today, 1:00 PM (in 1 hour)");
        assertThat(BookingAlertTeamWork.when(NOON.plusSeconds(24 * 3600), NOON)).isEqualTo("tomorrow, 12:00 PM (in 24 hours)");
        assertThat(BookingAlertTeamWork.when(NOON.plusSeconds(72 * 3600), NOON)).isEqualTo("Sat 2 Jan, 12:00 PM (in 3 days)");
    }

    @Test
    void atNightItRingsAtEightOrAnHourBeforeTheBooking() {
        assertThat(rings("2026-12-30T06:30:00Z", "2026-12-30T07:00:00Z")).as("by day: at once").isEqualTo("2026-12-30T06:30:00Z");
        assertThat(rings("2026-12-30T16:29:00Z", "2026-12-31T06:30:00Z")).as("9:59 PM").isEqualTo("2026-12-30T16:29:00Z");
        assertThat(rings("2026-12-30T16:30:00Z", "2026-12-31T06:30:00Z")).as("10 PM").isEqualTo("2026-12-31T02:30:00Z");
        assertThat(rings("2026-12-30T20:00:00Z", "2026-12-31T06:30:00Z")).as("1:30 AM").isEqualTo("2026-12-31T02:30:00Z");
        assertThat(rings("2026-12-30T20:00:00Z", "2026-12-31T02:00:00Z")).as("booked for 7:30 AM").isEqualTo("2026-12-31T01:00:00Z");
    }

    private static String rings(String since, String start) {
        return BookingAlerts.ringsFrom(new Missed(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SB1", Instant.parse(start),
                Instant.parse(since), false, Why.NO_PHONE, Instant.parse(since), false)).toString();
    }
}
