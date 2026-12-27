package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonLinks;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonWebPageViews.DayState;
import in.apnidukan.salon.api.SalonWebPageViews.WebDay;
import in.apnidukan.salon.api.SalonWebPageViews.WebHours;
import in.apnidukan.salon.api.SalonWebPageViews.WebPage;
import in.apnidukan.salon.api.SalonWebPageViews.WebRating;
import in.apnidukan.salon.api.SalonWebPageViews.WebRegistration;
import in.apnidukan.salon.api.SalonWebPageViews.WebService;
import in.apnidukan.salon.domain.RegistrationKind;
import in.apnidukan.salon.service.SalonWebPageReads.Facts;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What the salon web page keeps, for how long, and how little it reads whatever links are made up. */
class SalonWebPageTest {

    private static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");   // 12:00 in India
    private static final UUID SALON = UUID.randomUUID();
    private static final UUID HAIRCUT = UUID.randomUUID();
    private static final UUID SHAVE = UUID.randomUUID();

    private final TestClock clock = new TestClock(NOW);
    private final SalonWebPageReads reads = mock(SalonWebPageReads.class);
    private final SalonLinks links = mock(SalonLinks.class);
    private final WebPageDoor door = mock(WebPageDoor.class);
    private final SalonWebPage pages = new SalonWebPage(door, reads, links, clock, 2);

    @BeforeEach
    void aSalonOpenAllDay() {
        live(true, Instant.parse("2026-12-16T18:30:00Z"));
        when(reads.day(any(), any(), any())).thenAnswer(i -> Optional.of(new WebDay(i.getArgument(1), DayState.FULL,
                null, List.of())));
        when(links.live()).thenReturn(Map.of("k7m2q9x", SALON));
    }

    private void live(boolean taking, Instant changesAt) {
        when(reads.facts(SALON)).thenReturn(Optional.of(new Facts(new WebPage(SALON, "Sharma Hair", "Kondapur",
                "Hyderabad", null, new WebRating(null, 0, false), new WebHours(true, "21:00", null, false), taking, null,
                "https://maps", List.of(new WebService(HAIRCUT, "Haircut", null, 30, 20000, false, null),
                new WebService(SHAVE, "Shave", null, 15, 8000, false, null)), new WebRegistration(RegistrationKind.Shown.NOT_TOLD), null, List.of(),
                null, null, null, 1001, null, 0, null, null, null, List.of(), List.of(), List.of(),
                LocalDate.of(2026, 12, 16), LocalDate.of(2027, 1, 15), false, null), changesAt)));
    }

    private WebPage page(String day, String service) {
        return pages.page("s", SALON.toString(), day, service);
    }

    @Test
    void anAnswerIsKeptThirtySeconds() {
        page(null, null);
        page("2026-12-20", null);
        page("2026-12-20", HAIRCUT.toString());   // the first service, named
        clock.advance(Duration.ofSeconds(29));
        page("2026-12-20", null);
        verify(reads, times(1)).facts(SALON);
        verify(reads, times(1)).day(SALON, LocalDate.of(2026, 12, 20), HAIRCUT);
        clock.advance(Duration.ofSeconds(1));
        page("2026-12-20", null);
        verify(reads, times(2)).facts(SALON);
        verify(reads, times(2)).day(SALON, LocalDate.of(2026, 12, 20), HAIRCUT);
    }

    @Test
    void madeUpDaysAndServicesDontMakeMoreReads() {
        for (int i = 1; i <= 200; i++) {
            LocalDate past = LocalDate.of(2026, 12, 16).minusDays(i);
            WebDay day = page(past.toString(), UUID.randomUUID().toString()).day();
            assertThat(day.asked()).as("the day asked for, not the one it is kept under").isEqualTo(past);
            page(LocalDate.of(2027, 1, 15).plusDays(i).toString(), null);
        }
        verify(reads, times(2)).day(any(), any(), any());
        verify(reads, times(1)).facts(any());
        // The furthest day a salon can take bookings is its own
        page("2027-01-15", null);
        verify(reads).day(SALON, LocalDate.of(2027, 1, 15), HAIRCUT);
    }

    @Test
    void theWebsiteKeepsItFiveMinutesTimesOneMinuteAndLessBeforeAChange() {
        assertThat(page(null, null).keepSeconds()).isEqualTo(300);
        assertThat(page("2026-12-20", null).keepSeconds()).isEqualTo(60);
        clock.set(Instant.parse("2026-12-16T18:28:00Z"));   // two minutes before
        assertThat(page(null, null).keepSeconds()).isEqualTo(120);
        assertThat(page("2026-12-20", null).keepSeconds()).isEqualTo(60);
        clock.set(Instant.parse("2026-12-16T18:29:59Z"));
        assertThat(page(null, null).keepSeconds()).isEqualTo(5);
    }

    /** Midnight in India: 18:30 UTC. */
    @Test
    void aServiceWithoutADayIsToday() {
        assertThat(page(null, null).day()).isNull();
        assertThat(page(null, SHAVE.toString()).day().asked()).isEqualTo(LocalDate.of(2026, 12, 16));
        clock.set(Instant.parse("2026-12-16T18:29:50Z"));
        assertThat(page(null, SHAVE.toString()).day().asked()).isEqualTo(LocalDate.of(2026, 12, 16));
        clock.set(Instant.parse("2026-12-16T18:30:01Z"));
        assertThat(page(null, SHAVE.toString()).day().asked()).as("at once")
                .isEqualTo(LocalDate.of(2026, 12, 17));
        verify(reads).day(SALON, LocalDate.of(2026, 12, 17), SHAVE);
    }

    @Test
    void whileItTakesNoBookingsNoDayIsWorkedOut() {
        live(false, NOW.plusSeconds(600));
        assertThat(page("2026-12-20", null).day()).isNull();
        verify(reads, never()).day(any(), any(), any());
    }

    @Test
    void aShortLinkIsTheSameSalonAndAShopNumberIsNone() {
        assertThat(pages.page("s", "k7m2q9x", null, null).id()).isEqualTo(SALON);
        assertThat(pages.page("s", "K7M2Q9X", null, null).id()).isEqualTo(SALON);
        verify(links, never()).find(anyString());   // known: the live ones are read once a minute
        verify(links, times(1)).live();
        for (String none : new String[] {"1001", "10011001", "k7m2q9", "k7m2q9xx", "k7m2q91", "%27%20or", "1-1-1-1-1"}) {
            assertThat(gone(none)).as(none).isEqualTo("SALON_NOT_FOUND");
        }
        verify(links, never()).find(anyString());
        // Looks like a code: looked up once in 30 seconds
        when(links.find("aaaaaaa")).thenReturn(Optional.empty());
        gone("aaaaaaa");
        gone("aaaaaaa");
        verify(links, times(1)).find("aaaaaaa");
        verify(reads, times(1)).facts(any());
    }

    private String gone(String salon) {
        return catchThrowableOfType(ApiException.class, () -> pages.page("s", salon, null, null)).getCode();
    }

    @Test
    void oneVisitorCantUseUpEverybodysReads() {
        page(null, null);
        verify(door, times(1)).count();
        // Kept answers, made-up services and days: nothing more than today and one past day is worked out
        for (int i = 1; i <= 200; i++) {
            page(null, UUID.randomUUID().toString());
            page(LocalDate.of(1900, 1, 1).plusDays(i).toString(), UUID.randomUUID().toString());
        }
        verify(door, times(1)).count();
        verify(door, times(2)).countDay(SALON);
        // Made-up links: never counted with the real ones, and past their own number not even looked up; "try again", not
        // "gone", as a salon approved a moment ago may be behind one
        doThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "x")).when(door).countUnknown();
        for (int i = 0; i < 50; i++) {
            assertThat(gone(UUID.randomUUID().toString())).isEqualTo("TOO_MANY_REQUESTS");
        }
        assertThat(gone("bbbbbbb")).isEqualTo("TOO_MANY_REQUESTS");
        verify(door, times(1)).count();
        verify(door, times(2)).countDay(SALON);
        verify(links, never()).find(anyString());
        verify(reads, times(1)).facts(any());
        assertThat(page(null, null).name()).isEqualTo("Sharma Hair");
        // A salon approved this minute isn't known yet: looked up
        doNothing().when(door).countUnknown();
        when(links.find("ccccccc")).thenReturn(Optional.of(SALON));
        assertThat(pages.page("s", "ccccccc", null, null).id()).isEqualTo(SALON);
    }

    @Test
    void whenTheLiveSalonsCantBeReadTheLastOnesCount() {
        page(null, null);
        when(links.live()).thenThrow(new org.springframework.dao.QueryTimeoutException("slow"));
        clock.advance(Duration.ofMinutes(2));
        page(null, null);
        verify(door, times(2)).count();
        // No connection to be had: the same
        reset(links);
        when(links.live()).thenThrow(new org.springframework.transaction.CannotCreateTransactionException("none free"));
        clock.advance(Duration.ofMinutes(2));
        page(null, null);
        verify(door, times(3)).count();
        verify(door, never()).countUnknown();
    }

    @Test
    void aSalonThatIsGoneIsKeptAsGone() {
        UUID other = UUID.randomUUID();
        when(reads.facts(other)).thenReturn(Optional.empty());
        for (int i = 0; i < 5; i++) {
            assertThat(gone(other.toString())).isEqualTo("SALON_NOT_FOUND");
        }
        verify(reads, times(1)).facts(other);
    }

    @Test
    void aDayOrServiceThatIsNoneIsRefusedBeforeAnythingIsRead() {
        for (String[] wrong : new String[][] {{"tomorrow", null}, {"2026-02-30", null}, {"", null},
                {"+12026-12-20", null}, {"2026-12-20", "haircut"}, {null, "1-1-1-1-1"}}) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> page(wrong[0], wrong[1]));
            assertThat(e.getStatus().value()).isEqualTo(400);
            assertThat(e.getCode()).isEqualTo("VALIDATION_FAILED");
        }
        verifyNoInteractions(reads);
    }

    @Test
    void withEveryPlaceTakenANewSalonIsBusyAfterAMomentAndAKeptOneStillAnswers() {
        page(null, null);
        pages.places.acquireUninterruptibly(2);
        assertThat(page(null, null).name()).isEqualTo("Sharma Hair");
        ApiException e = catchThrowableOfType(ApiException.class,
                () -> pages.page("s", UUID.randomUUID().toString(), null, null));
        assertThat(e.getStatus().value()).isEqualTo(503);
        assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
        assertThat(e.getRetryAfterSeconds()).isEqualTo(2);
        pages.places.release(2);
        when(reads.facts(any())).thenThrow(new IllegalStateException("the database"));
        for (int i = 0; i < 5; i++) {
            assertThat(catchThrowableOfType(IllegalStateException.class,
                    () -> pages.page("s", UUID.randomUUID().toString(), null, null))).isNotNull();
        }
        assertThat(pages.places.availablePermits()).as("a failed read gives its place back").isEqualTo(2);
    }

    @Test
    void oneMoreThanThePlacesWaitsAMoment() throws Exception {
        pages.places.acquireUninterruptibly(2);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<WebPage> waits = other.submit(() -> page(null, null));
            Thread.sleep(50);
            assertThat(waits.isDone()).isFalse();
            pages.places.release(2);
            assertThat(waits.get().name()).isEqualTo("Sharma Hair");
        } finally {
            other.shutdownNow();
        }
    }

    /** Whatever is tapped, the salon's services, prices and hours come. */
    @Test
    void daysOverALimitLeaveThePageWhole() {
        doThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "x")).when(door).countDay(SALON);
        WebPage page = page("2026-12-20", SHAVE.toString());
        assertThat(page.timesBusy()).isTrue();
        assertThat(page.day()).isNull();
        assertThat(page.services()).hasSize(2);
        assertThat(page.keepSeconds()).as("asked again soon").isEqualTo(5);
        assertThat(page(null, null).timesBusy()).isFalse();
        verify(reads, never()).day(any(), any(), any());
        doNothing().when(door).countDay(SALON);
        assertThat(page("2026-12-20", SHAVE.toString()).day()).as("the refusal isn't kept here").isNotNull();
        // No place for it either: the same
        pages.places.acquireUninterruptibly(2);
        assertThat(page("2026-12-21", null).timesBusy()).isTrue();
        pages.places.release(2);
        assertThat(pages.places.availablePermits()).isEqualTo(2);
    }

    @Test
    void daysLeaveAPlaceForPages() throws Exception {
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        page(null, null);
        when(reads.day(any(), any(), any())).thenAnswer(i -> {
            go.await();
            return Optional.empty();
        });
        UUID other = UUID.randomUUID();
        when(reads.facts(other)).thenReturn(Optional.empty());
        ExecutorService many = Executors.newFixedThreadPool(3);
        try {
            List<Future<WebPage>> days = new ArrayList<>();
            for (String day : List.of("2026-12-20", "2026-12-21", "2026-12-22")) {
                days.add(many.submit(() -> page(day, null)));
            }
            Thread.sleep(100);
            assertThat(gone(other.toString())).as("answered, not busy").isEqualTo("SALON_NOT_FOUND");
            go.countDown();
            for (Future<WebPage> day : days) {
                assertThat(day.get().name()).isEqualTo("Sharma Hair");
            }
        } finally {
            go.countDown();
            many.shutdownNow();
        }
    }

    @Test
    void aPageThatStoppedBeingRightIsReadAgain() {
        page(null, null);
        clock.set(Instant.parse("2026-12-16T18:29:50Z"));
        page(null, null);
        verify(reads, times(2)).facts(SALON);
        live(true, Instant.parse("2026-12-17T04:30:00Z"));
        clock.set(Instant.parse("2026-12-16T18:30:10Z"));   // ten seconds past midnight in India, kept for twenty
        page(null, null);
        page(null, null);
        verify(reads, times(3)).facts(SALON);
    }

    @Test
    void manyOpeningOneLinkAtOnceReadItOnce() throws Exception {
        when(reads.facts(SALON)).thenAnswer(i -> {
            Thread.sleep(200);
            return Optional.of(new Facts(new WebPage(SALON, "Sharma Hair", "Kondapur", "Hyderabad", null,
                    new WebRating(null, 0, false), new WebHours(null, null, null, false), true, null, "https://maps",
                    List.of(), new WebRegistration(RegistrationKind.Shown.NOT_TOLD), null, List.of(), null, null, null, 1001,
                    null, 0, null, null, null, List.of(), List.of(), List.of(), LocalDate.of(2026, 12, 16),
                    LocalDate.of(2027, 1, 15), false, null), NOW.plusSeconds(900)));
        });
        ExecutorService many = Executors.newFixedThreadPool(50);
        try {
            List<Future<WebPage>> all = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                all.add(many.submit(() -> page(null, null)));
            }
            for (Future<WebPage> f : all) {
                assertThat(f.get().name()).isEqualTo("Sharma Hair");
            }
        } finally {
            many.shutdownNow();
        }
        verify(reads, times(1)).facts(SALON);
    }

    @Test
    void threeTimesAsFarApartAsTheServiceTakes() {
        List<Instant> quarters = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            quarters.add(NOW.plusSeconds(900L * i));
        }
        assertThat(SalonWebPageReads.apart(quarters, Duration.ofMinutes(30))).containsExactly(NOW, NOW.plusSeconds(1800),
                NOW.plusSeconds(3600));
        assertThat(SalonWebPageReads.apart(quarters, Duration.ofHours(4))).containsExactly(NOW, NOW.plusSeconds(14400),
                NOW.plusSeconds(28800));
        assertThat(SalonWebPageReads.apart(quarters.subList(0, 2), Duration.ofMinutes(30))).containsExactly(NOW);
        assertThat(SalonWebPageReads.apart(List.of(), Duration.ofMinutes(30))).isEmpty();
    }
}
