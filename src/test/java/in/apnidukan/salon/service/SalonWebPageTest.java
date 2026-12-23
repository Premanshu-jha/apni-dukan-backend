package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonLinks;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonRegistrationViews.RegistrationShown;
import in.apnidukan.salon.api.SalonWebPageViews.DayState;
import in.apnidukan.salon.api.SalonWebPageViews.WebDay;
import in.apnidukan.salon.api.SalonWebPageViews.WebHours;
import in.apnidukan.salon.api.SalonWebPageViews.WebPage;
import in.apnidukan.salon.api.SalonWebPageViews.WebRating;
import in.apnidukan.salon.api.SalonWebPageViews.WebService;
import in.apnidukan.salon.service.SalonWebPageReads.Facts;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
    private final SalonWebPage pages = new SalonWebPage(mock(WebPageDoor.class), reads, links, clock, 2);

    @BeforeEach
    void aSalonOpenAllDay() {
        live(true, Instant.parse("2026-12-16T18:30:00Z"));
        when(reads.day(any(), any(), any())).thenAnswer(i -> Optional.of(new WebDay(i.getArgument(1), DayState.FULL,
                null)));
        when(links.find("k7m2q9x")).thenReturn(Optional.of(SALON));
    }

    private void live(boolean taking, Instant changesAt) {
        when(reads.facts(SALON)).thenReturn(Optional.of(new Facts(new WebPage(SALON, "Sharma Hair", "Kondapur",
                "Hyderabad", null, new WebRating(null, 0, false), new WebHours(true, "21:00", null, false), taking, null,
                "https://maps", List.of(new WebService(HAIRCUT, "Haircut", null, 30, 20000, false, null),
                new WebService(SHAVE, "Shave", null, 15, 8000, false, null)), RegistrationShown.of(null), null, List.of(),
                null, null, null, 1001, null, 0), changesAt)));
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
        verify(links, times(1)).find(anyString());
        for (String none : new String[] {"1001", "10011001", "k7m2q9", "k7m2q9xx", "k7m2q91", "%27%20or", "1-1-1-1-1"}) {
            assertThat(gone(none)).as(none).isEqualTo("SALON_NOT_FOUND");
        }
        verify(links, times(1)).find(anyString());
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
    void withEveryPlaceTakenANewSalonIsBusyAtOnceAndAKeptOneStillAnswers() {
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
    void manyOpeningOneLinkAtOnceReadItOnce() throws Exception {
        when(reads.facts(SALON)).thenAnswer(i -> {
            Thread.sleep(200);
            return Optional.of(new Facts(new WebPage(SALON, "Sharma Hair", "Kondapur", "Hyderabad", null,
                    new WebRating(null, 0, false), new WebHours(null, null, null, false), true, null, "https://maps",
                    List.of(), RegistrationShown.of(null), null, List.of(), null, null, null, 1001, null, 0), NOW.plusSeconds(900)));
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
