package in.apnidukan.shops.service;

import in.apnidukan.common.files.PublicPhotoFiles;
import in.apnidukan.shops.repo.PublicPhotoStore;
import in.apnidukan.shops.repo.PublicPhotoStore.Check;
import in.apnidukan.shops.repo.PublicPhotoStore.Copy;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The public copies of a salon's photos: what is written down before, what is tried again, and when a round stops. */
class PublicPhotosJobTest {

    private static final UUID SALON = UUID.randomUUID();
    private static final UUID PHOTO = UUID.randomUUID();

    private final TestClock clock = new TestClock(Instant.parse("2026-12-16T06:30:00Z"));
    private final PublicPhotoStore store = mock(PublicPhotoStore.class);
    private final PublicPhotoFiles files = mock(PublicPhotoFiles.class);
    private final PublicPhotosJob job = new PublicPhotosJob(store, files, null, clock, true);

    private Check due(int attempts) {
        Check c = new Check(SALON, 4, attempts);
        when(store.claim(anyInt(), anyInt())).thenReturn(List.of(c));
        return c;
    }

    @Test
    void theNameIsWrittenDownBeforeTheCopyIsMadeAndMarkedAfter() {
        Check c = due(1);
        when(store.seen(SALON)).thenReturn(List.of(PHOTO, PHOTO));   // the front one, also sent as an inside one
        when(store.plan(any(), any(), anyString())).thenReturn("salons/x.jpg");
        when(files.put(PHOTO, "salons/x.jpg")).thenReturn(true);
        assertThat(job.runOnce()).isEqualTo(1);
        InOrder order = inOrder(store, files);
        order.verify(store).plan(any(), any(), anyString());
        order.verify(files).put(PHOTO, "salons/x.jpg");
        order.verify(store).up(PHOTO);
        order.verify(store).done(c);
    }

    @Test
    void aCopyThatFailedIsTriedAgainLaterAndItsNameStays() {
        Check c = due(3);
        when(store.seen(SALON)).thenReturn(List.of(PHOTO));
        when(store.plan(any(), any(), anyString())).thenReturn("salons/x.jpg");
        when(files.put(any(), anyString())).thenThrow(new IllegalStateException("R2 is down"));
        assertThat(job.runOnce()).isZero();
        verify(store).again(c, 4);
        verify(store, never()).done(any());
        verify(store, never()).forget(any());
        verify(store, never()).up(any());
    }

    @Test
    void aCopyThatCouldntBeDeletedIsStillKnown() {
        Check c = due(1);
        when(store.copies(SALON)).thenReturn(List.of(new Copy(PHOTO, "salons/x.jpg", true)));
        doThrow(new IllegalStateException("R2 is down")).when(files).delete("salons/x.jpg");
        assertThat(job.runOnce()).isZero();
        verify(store, never()).forget(any());
        verify(store).again(c, 1);
    }

    @Test
    void aCopyNotFinishedIsMadeAgainUnderItsNameAndOneThatIsUpIsLeftAlone() {
        UUID up = UUID.randomUUID();
        due(1);
        when(store.seen(SALON)).thenReturn(List.of(up, PHOTO));
        when(store.copies(SALON)).thenReturn(List.of(new Copy(up, "salons/up.jpg", true), new Copy(PHOTO, "salons/x.jpg",
                false)));
        when(store.plan(any(), any(), anyString())).thenReturn("salons/x.jpg");
        when(files.put(PHOTO, "salons/x.jpg")).thenReturn(true);
        assertThat(job.runOnce()).isEqualTo(1);
        verify(files).put(PHOTO, "salons/x.jpg");
        verify(files, never()).put(org.mockito.ArgumentMatchers.eq(up), anyString());
        verify(files, never()).delete(anyString());
    }

    @Test
    void aRoundStartsNoSalonAfterItsTime() {
        List<Check> full = IntStream.range(0, PublicPhotosJob.SLICE).mapToObj(i -> new Check(UUID.randomUUID(), 0, 1))
                .toList();
        when(store.claim(anyInt(), anyInt())).thenReturn(full);
        when(store.seen(any())).thenAnswer(i -> {
            clock.advance(Duration.ofMinutes(1));
            return List.of();
        });
        assertThat(job.runOnce()).isEqualTo(9);
    }

    @Test
    void withoutAPublicStoreNothingIsTouched() {
        when(files.on()).thenReturn(false);
        job.scheduled();
        verifyNoInteractions(store);
    }

    @Test
    void theWaitDoublesUpToSixHours() {
        assertThat(PublicPhotosJob.waitMinutes(1)).isEqualTo(1);
        assertThat(PublicPhotosJob.waitMinutes(4)).isEqualTo(8);
        assertThat(PublicPhotosJob.waitMinutes(60)).isEqualTo(360);
    }
}
