package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonMessageStops.Waiting;
import in.apnidukan.salon.api.MySalonsResponses.SavedState;
import in.apnidukan.salon.api.SalonDashboardResponses.SavedBy;
import in.apnidukan.salon.api.SalonOfferResponses.Few;
import in.apnidukan.salon.repo.SalonStopStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The rules of the saved and stopped salons that need no database. */
class MySalonsRulesTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");

    @Test
    void theOwnerIsToldStepsFromFiveOnlyNeverTheNumber() {
        for (int few : List.of(0, 1, 4)) {
            assertThat(SavedBy.of(few)).isEqualTo(new SavedBy(null, true));
            assertThat(Few.rounded(few)).isEqualTo(new Few(null, true));
            assertThat(Few.plain(few)).isZero();
        }
        int[][] steps = {{5, 5}, {9, 5}, {10, 10}, {19, 10}, {20, 20}, {29, 20}, {30, 30}, {34, 30}, {99, 90},
            {100, 100}, {1239, 1230}};
        for (int[] s : steps) {
            assertThat(SavedBy.of(s[0])).as("%d saved it", s[0]).isEqualTo(new SavedBy(s[1], false));
            assertThat(Few.rounded(s[0])).as("%d get it", s[0]).isEqualTo(new Few(s[1], false));
            assertThat(Few.plain(s[0])).as("older apps, %d", s[0]).isEqualTo(s[1]);
        }
    }

    @Test
    void aSavedSalonsStateIsWhatTheSalonsPageSays() {
        Instant before = NOW.minusSeconds(1);
        Instant later = NOW.plusSeconds(1);
        assertThat(MySalons.state(current(null, null), NOW)).isEqualTo(SavedState.BOOKABLE);
        assertThat(MySalons.state(current(before, later), NOW)).as("a pause that is over").isEqualTo(SavedState.BOOKABLE);
        assertThat(MySalons.state(current(later, later), NOW)).isEqualTo(SavedState.PAUSED);
        assertThat(MySalons.state(current(null, NOW), NOW)).isEqualTo(SavedState.NOT_TAKING_BOOKINGS);
        assertThat(MySalons.state(current(later, before), NOW)).isEqualTo(SavedState.NOT_TAKING_BOOKINGS);
        assertThat(MySalons.state(null, NOW)).isEqualTo(SavedState.BOOKABLE);
        assertThat(MySalons.state(new SalonSetups.Current(null, later, UUID.randomUUID(), 1, null, true), NOW))
                .as("no number customers can call: the end of the pause changes nothing").isEqualTo(SavedState.NOT_TAKING_BOOKINGS);
    }

    private static SalonSetups.Current current(Instant pausedUntil, Instant bookableUntil) {
        return new SalonSetups.Current(null, pausedUntil, UUID.randomUUID(), 1, bookableUntil, false);
    }

    @Test
    void distancesAreAsTheCrowFlies() {
        assertThat(MySalons.metres(17.465, 78.364, 17.465, 78.364)).isZero();
        assertThat(MySalons.metres(17.465, 78.364, 17.475, 78.364)).isCloseTo(1112, within(2.0));
        assertThat(MySalons.metres(17.465, 78.364, 17.465, 78.374)).isCloseTo(1061, within(2.0));
    }

    @Test
    void onlyOffersRemindersAndWishesCanBeStopped() {
        SalonStopStore store = mock(SalonStopStore.class);
        Waiting offer = waiting("BOOKING_OFFER", UUID.randomUUID());
        Waiting comeBack = waiting("BOOKING_COME_BACK", UUID.randomUUID());
        Waiting wish = waiting("BOOKING_BIRTHDAY", UUID.randomUUID());
        when(store.stoppedAmong(any())).thenReturn(Set.of(offer.id()));
        assertThat(new SalonStopCheck(store, mock(in.apnidukan.salon.repo.LoyaltyStore.class), java.time.Clock.systemUTC()).stopped(List.of(offer, waiting("BOOKING_CONFIRMED", UUID.randomUUID()),
                waiting("BOOKING_REMINDER", UUID.randomUUID()), waiting("BOOKING_RATE_VISIT", UUID.randomUUID()),
                waiting("SALON_NEW_BOOKING", UUID.randomUUID()), comeBack, waiting("BOOKING_OFFER", null), wish)))
                .containsExactly(offer.id());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Waiting>> asked = ArgumentCaptor.forClass(Collection.class);
        verify(store).stoppedAmong(asked.capture());
        assertThat(asked.getValue()).containsExactly(offer, comeBack, wish);
    }

    private static Waiting waiting(String type, UUID refId) {
        return new Waiting(UUID.randomUUID(), UUID.randomUUID(), type, refId);
    }
}
