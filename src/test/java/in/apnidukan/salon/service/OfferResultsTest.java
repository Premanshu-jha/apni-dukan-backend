package in.apnidukan.salon.service;

import in.apnidukan.salon.repo.OfferResultStore;
import in.apnidukan.salon.repo.OfferResultStore.Ran;
import in.apnidukan.salon.repo.OfferResultStore.Window;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "Did my offer work?" for the offers list's page (D3): 30 offers cost one read of the offers, one of the first
 * approval and one of the visits, not two or three per offer; the numbers are each offer's own.
 */
class OfferResultsTest {

    /** Thursday 17 Dec 2026, 12:00 India time. */
    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final UUID SHOP = UUID.randomUUID();
    static final UUID OWNER = UUID.randomUUID();

    @Test
    @SuppressWarnings("unchecked")
    void thirtyOffersAreThreeReadsAndEachKeepsItsOwnNumbers() {
        OfferResultStore store = mock(OfferResultStore.class);
        SalonFeatures features = mock(SalonFeatures.class);
        SalonAccess access = mock(SalonAccess.class);
        when(access.ownerOrHelper(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, "OWNER", null, true));
        when(features.pro(SHOP)).thenReturn(true);
        OfferResults results = new OfferResults(access, store, features, new TestClock(NOW));

        // 29 long offers (a month each, ended before today) and one still running
        List<UUID> ids = new ArrayList<>();
        List<Ran> offers = new ArrayList<>();
        for (int i = 0; i < 29; i++) {
            UUID id = UUID.randomUUID();
            ids.add(id);
            LocalDate start = LocalDate.of(2026, 10, 1).plusDays(i);
            offers.add(new Ran(id, start, start.plusDays(29), i % 2 == 0 ? null : 600, i % 2 == 0 ? null : 900, null,
                    Instant.parse("2026-09-01T00:00:00Z")));
        }
        UUID running = UUID.randomUUID();
        ids.add(running);
        offers.add(new Ran(running, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 20), null, null, null,
                Instant.parse("2026-12-01T00:00:00Z")));
        when(store.offers(eq(SHOP), anyList())).thenReturn(offers);
        // Approved on 1 Aug: on Clozest for every "usually"
        when(store.firstApproved(SHOP)).thenReturn(Optional.of(Instant.parse("2026-08-01T00:00:00Z")));
        // Each set's count is its number: offer k's hours 2k, its "usually" 2k + 1
        when(store.visitsInEach(eq(SHOP), anyList())).thenAnswer(inv -> {
            List<List<Window>> sets = inv.getArgument(1);
            int[] out = new int[sets.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = i;
            }
            return out;
        });

        OfferResults.Batch batch = results.results(OWNER, ids);

        assertThat(batch.results()).hasSize(29).extracting(OfferResults.Item::offerId)
                .isEqualTo(ids.subList(0, 29));
        for (int k = 0; k < 29; k++) {
            assertThat(batch.results().get(k).visits()).isEqualTo(2 * k);
            assertThat(batch.results().get(k).usual()).isEqualTo(2 * k + 1);
        }
        verify(store, times(1)).offers(eq(SHOP), anyList());
        verify(store, times(1)).firstApproved(SHOP);
        ArgumentCaptor<List<List<Window>>> sets = ArgumentCaptor.forClass(List.class);
        verify(store, times(1)).visitsInEach(eq(SHOP), sets.capture());
        verify(store, never()).offer(any(), any());
        // Each offer's hours are its own windows (30 days, at most one window a day), its "usually" as many
        assertThat(sets.getValue()).hasSize(58);
        for (int k = 0; k < 29; k++) {
            List<Window> ran = OfferResults.windows(offers.get(k));
            assertThat(sets.getValue().get(2 * k)).isEqualTo(ran).hasSize(30);
            assertThat(sets.getValue().get(2 * k + 1)).hasSize(30);
            assertThat(sets.getValue().get(2 * k + 1).get(0).from()).isEqualTo(ran.get(0).from().minusSeconds(30L * 86_400));
        }
    }

    @Test
    void aUsuallyBeforeTheSalonWasOnClozestIsNullAndNotCounted() {
        OfferResultStore store = mock(OfferResultStore.class);
        SalonFeatures features = mock(SalonFeatures.class);
        SalonAccess access = mock(SalonAccess.class);
        when(access.ownerOrHelper(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, "OWNER", null, true));
        when(features.pro(SHOP)).thenReturn(true);
        UUID id = UUID.randomUUID();
        when(store.offers(eq(SHOP), anyList())).thenReturn(List.of(new Ran(id, LocalDate.of(2026, 12, 1),
                LocalDate.of(2026, 12, 3), null, null, null, Instant.parse("2026-11-20T00:00:00Z"))));
        // Approved on 29 Nov: the 3 days before (28-30 Nov) weren't all on Clozest
        when(store.firstApproved(SHOP)).thenReturn(Optional.of(Instant.parse("2026-11-29T00:00:00Z")));
        when(store.visitsInEach(eq(SHOP), anyList())).thenReturn(new int[] {4, 0});

        OfferResults.Batch batch = new OfferResults(access, store, features, new TestClock(NOW)).results(OWNER,
                List.of(id));

        assertThat(batch.results()).containsExactly(new OfferResults.Item(id, 4, null));
    }
}
