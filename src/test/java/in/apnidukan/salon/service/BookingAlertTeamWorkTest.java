package in.apnidukan.salon.service;

import in.apnidukan.salon.repo.BookingAlertStore;
import in.apnidukan.salon.repo.BookingAlertStore.Missed;
import in.apnidukan.salon.repo.BookingAlertStore.Why;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    @Test
    void itRingsAgainAnHourBeforeUnlessItRangJustThen() {
        // Found out at 9:40 PM for 10 AM tomorrow
        Missed m = missed("2026-12-30T16:10:00Z", "2026-12-31T04:30:00Z");
        assertThat(BookingAlerts.rang(m, Instant.parse("2026-12-30T16:10:00Z"))).isEqualTo("2026-12-30T16:10:00Z");
        assertThat(BookingAlerts.rang(m, Instant.parse("2026-12-31T03:29:59Z"))).isEqualTo("2026-12-30T16:10:00Z");
        assertThat(BookingAlerts.rang(m, Instant.parse("2026-12-31T03:30:00Z"))).isEqualTo("2026-12-31T03:30:00Z");
        // In the night, for 9:10 AM: at 8, and not again at 8:10
        Missed early = missed("2026-12-30T20:00:00Z", "2026-12-31T03:40:00Z");
        assertThat(BookingAlerts.rang(early, Instant.parse("2026-12-31T02:29:00Z"))).isNull();
        assertThat(BookingAlerts.rang(early, Instant.parse("2026-12-31T02:50:00Z"))).isEqualTo("2026-12-31T02:30:00Z");
        // Found out half an hour before: once
        Missed soon = missed("2026-12-30T06:30:00Z", "2026-12-30T07:00:00Z");
        assertThat(BookingAlerts.rang(soon, Instant.parse("2026-12-30T06:59:00Z"))).isEqualTo("2026-12-30T06:30:00Z");
    }

    @Test
    void manySalonsAreOurSideOnlyWhenTheyAreMuchOfWhatIsBookedAndANearVisitAlwaysRings() {
        BookingAlertStore store = mock(BookingAlertStore.class);
        BookingAlerts alerts = new BookingAlerts(store, null, null, null, null, null, null, null, null, null, null, null, null, null, 60, null);
        when(store.recent(any())).thenReturn(new BookingAlertStore.Recent(10, 0, 10));
        when(store.booked(any())).thenReturn(200);
        assertThat(alerts.trouble(NOON).any()).as("10 of 200: 10 salons without a phone").isFalse();
        when(store.booked(any())).thenReturn(39);
        BookingAlerts.Trouble trouble = alerts.trouble(NOON);
        assertThat(trouble.all()).isTrue();
        assertThat(trouble.covers(missed("2026-12-30T06:00:00Z", "2026-12-30T08:30:00Z"), NOON)).as("in 2 hours").isTrue();
        assertThat(trouble.covers(missed("2026-12-30T06:00:00Z", "2026-12-30T08:29:00Z"), NOON)).isFalse();
        when(store.recent(any())).thenReturn(new BookingAlertStore.Recent(3, 3, 3));
        when(store.booked(any())).thenReturn(200);
        assertThat(alerts.trouble(NOON).any()).as("three refused by a push service").isTrue();
    }

    private static String rings(String since, String start) {
        return BookingAlerts.ringsFrom(missed(since, start)).toString();
    }

    private static Missed missed(String since, String start) {
        return new Missed(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SB1", Instant.parse(start),
                Instant.parse(since), false, Why.NO_PHONE, Instant.parse(since), null);
    }
}
