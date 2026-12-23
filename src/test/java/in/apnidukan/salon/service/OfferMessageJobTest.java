package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.salon.repo.OfferMessageStore;
import in.apnidukan.salon.repo.OfferMessageStore.Due;
import in.apnidukan.salon.repo.SalonOfferStore;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A round goes on past an offer that fails, and stops when the hours are over (the rest: OfferMessagesIntegrationTest). */
class OfferMessageJobTest {

    private static final Instant BEFORE_CLOSING = Instant.parse("2026-12-10T15:04:59Z");   // 20:34:59 in India

    private final OfferMessageStore messages = mock(OfferMessageStore.class);
    private final SalonOfferStore offers = mock(SalonOfferStore.class);
    private final TestClock clock = new TestClock(BEFORE_CLOSING);
    private final Due first = new Due(UUID.randomUUID(), UUID.randomUUID());
    private final Due second = new Due(UUID.randomUUID(), UUID.randomUUID());
    private OfferMessageJob job;

    @BeforeEach
    void setUp() {
        LongStatements statements = mock(LongStatements.class);
        when(statements.run(any())).thenAnswer(i -> ((Supplier<?>) i.getArgument(0)).get());
        when(messages.due(any(), anyInt())).thenReturn(List.of(first, second));
        job = new OfferMessageJob(messages, offers, mock(SalonSetups.class), mock(SalonLoads.class),
                mock(ShopDirectory.class), mock(Notifications.class), mock(JobLeases.class), statements, clock, 600, true);
    }

    @Test
    void anOfferThatFailsDoesntHoldTheSalonsAfterIt() {
        when(offers.lock(any(), any())).thenThrow(new IllegalStateException("something wrong with it"));
        assertThat(job.runOnce()).isZero();
        verify(offers).lock(first.shopId(), first.offerId());
        verify(offers).lock(second.shopId(), second.offerId());
        // Each is tried again at the next hour messages go, 10 minutes later at the earliest: here 9:00
        verify(messages).postpone(first.offerId(), Instant.parse("2026-12-11T03:30:00Z"));
        clock.set(Instant.parse("2026-12-11T05:00:00Z"));
        job.runOnce();
        verify(messages).postpone(first.offerId(), Instant.parse("2026-12-11T05:10:00Z"));
    }

    @Test
    void aRoundStopsAtTheEndOfTheHours() {
        when(offers.lock(any(), any())).thenAnswer(i -> {
            clock.set(BEFORE_CLOSING.plusSeconds(1));   // the first one's slice lasted until 20:35
            throw new IllegalStateException("slow");
        });
        assertThat(job.runOnce()).isZero();
        verify(offers).lock(first.shopId(), first.offerId());
        verify(offers, never()).lock(second.shopId(), second.offerId());
    }
}
