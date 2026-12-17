package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.EarlierSlotAlertStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AutoEndJobTest {

    @Test
    void aBatchSizeBelowOneIsRefusedAtStartup() {
        // 0 would make every batch look full and loop forever
        for (int size : new int[] {0, -1}) {
            assertThatThrownBy(() -> new AutoEndJob(null, null, null, null, null, Clock.systemUTC(), true, size))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("auto-end-batch");
        }
    }

    @Test
    void eachBatchOfTheAutomaticEndIsStampedWithItsOwnMoment() {
        // Sneha's re-check (row 21R.16): a long round's later batches no longer commit with the round's older stamp
        AppointmentStore appointments = mock(AppointmentStore.class);
        when(appointments.completeEnded(any(), anyInt())).thenReturn(2, 2, 1);
        LongStatements statements = mock(LongStatements.class);
        when(statements.run(any())).thenAnswer(i -> ((Supplier<?>) i.getArgument(0)).get());
        AutoEndJob job = new AutoEndJob(appointments, mock(EarlierSlotAlertStore.class), mock(SalonDayService.class),
                null, statements, new Ticking(Instant.parse("2026-12-17T06:30:00Z")), true, 2);
        assertThat(job.runOnce()).isEqualTo(5);
        ArgumentCaptor<Instant> at = ArgumentCaptor.forClass(Instant.class);
        verify(appointments, times(3)).completeEnded(at.capture(), anyInt());
        List<Instant> stamps = at.getAllValues();
        assertThat(stamps).doesNotHaveDuplicates().isSorted();
    }

    /** A clock a second further on at every read. */
    private static final class Ticking extends Clock {
        private Instant next;

        Ticking(Instant start) {
            this.next = start;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            Instant now = next;
            next = next.plus(Duration.ofSeconds(1));
            return now;
        }
    }
}
