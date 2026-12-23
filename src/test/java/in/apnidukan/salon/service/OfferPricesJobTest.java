package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.domain.OfferPrice;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.repo.SalonOfferStore;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** When OfferPricesJob says an offer's prices were fixed (OfferPricesIntegrationTest has the rest). */
class OfferPricesJobTest {

    private static final Instant NOW = Instant.parse("2026-12-10T04:30:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 12);

    private static SalonOffer offer() {
        return new SalonOffer(UUID.randomUUID(), UUID.randomUUID(), 20, true, Set.of(), DAY, DAY, null, null, null, 0,
                NOW.minusSeconds(3_600));
    }

    @Test
    void eachOfferIsFixedAtItsOwnMomentNotTheRounds() {
        TestClock clock = new TestClock(NOW);
        SalonOfferStore offers = mock(SalonOfferStore.class);
        OfferPrices prices = mock(OfferPrices.class);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        SalonOffer first = offer();
        SalonOffer second = offer();
        when(offers.unfixed(any(), any(), anyInt())).thenReturn(List.of(first, second));
        // A busy salon: each waits a minute for its lock
        when(offers.lock(any(), any())).thenAnswer(i -> {
            clock.advance(Duration.ofMinutes(1));
            return Optional.of(first.id().equals(i.getArgument(1)) ? first : second);
        });
        when(prices.fixLate(any())).thenReturn(List.of(new OfferPrice(UUID.randomUUID(), 20_000, 16_000, false, 20_000L,
                false, true)));

        OfferPricesJob job = new OfferPricesJob(offers, prices, mock(ShopDirectory.class), mock(JobLeases.class),
                transactions, clock, 200, true);
        assertThat(job.runOnce()).isEqualTo(2);
        verify(offers).fixPrices(eq(first.id()), any(), eq(NOW.plusSeconds(60)));
        verify(offers).fixPrices(eq(second.id()), any(), eq(NOW.plusSeconds(120)));
    }
}
