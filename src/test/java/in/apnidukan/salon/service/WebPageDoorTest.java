package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Who may read the salon web page's data: the switch, the secret, then the limit, in that order. */
class WebPageDoorTest {

    private static final String SECRET = "a-made-up-secret-of-the-website-1";
    private static final String NEXT = "a-made-up-secret-of-the-website-2";

    private final RateLimiter limits = mock(RateLimiter.class);

    private WebPageDoor door(boolean enabled, String secret) {
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        return new WebPageDoor(enabled, secret, 100, 300, limits, new TestClock(Instant.parse("2026-12-16T06:30:00Z")));
    }

    private static ApiException refused(WebPageDoor door, String sent) {
        return catchThrowableOfType(ApiException.class, () -> door.check(sent));
    }

    @Test
    void switchedOffOrWithoutASecretOrWithAShortOneItIsOffWhateverIsSent() {
        for (WebPageDoor off : new WebPageDoor[] {door(false, SECRET), door(true, ""), door(true, " , "),
                door(true, "short")}) {
            for (String sent : new String[] {SECRET, "", "short", null}) {
                ApiException e = refused(off, sent);
                assertThat(e.getStatus().value()).isEqualTo(503);
                assertThat(e.getCode()).isEqualTo("WEB_PAGE_OFF");
                assertThat(e.getRetryAfterSeconds()).isEqualTo(300);
            }
        }
        verifyNoInteractions(limits);
    }

    @Test
    void onlyOurSecretPassesAndTwoWhileItIsBeingChanged() {
        WebPageDoor one = door(true, SECRET);
        assertThatCode(() -> one.check(SECRET)).doesNotThrowAnyException();
        for (String wrong : new String[] {null, "", NEXT, SECRET + "x", SECRET.substring(1)}) {
            ApiException e = refused(one, wrong);
            assertThat(e.getStatus().value()).isEqualTo(403);
            assertThat(e.getCode()).isEqualTo("BAD_SECRET");
        }
        WebPageDoor two = door(true, NEXT + "," + SECRET);
        assertThatCode(() -> two.check(SECRET)).doesNotThrowAnyException();
        assertThatCode(() -> two.check(NEXT)).doesNotThrowAnyException();
        assertThat(refused(two, NEXT + "," + SECRET).getCode()).isEqualTo("BAD_SECRET");
    }

    @Test
    void onlyWhatIsWorkedOutCountsAndOverTheLimitItIs429() {
        WebPageDoor door = door(true, SECRET);
        door.check(SECRET);
        assertThat(refused(door, "wrong").getCode()).isEqualTo("BAD_SECRET");
        verifyNoInteractions(limits);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(false);
        when(limits.secondsLeft(anyString())).thenReturn(17L);
        ApiException e = catchThrowableOfType(ApiException.class, door::count);
        assertThat(e.getStatus().value()).isEqualTo(429);
        assertThat(e.getRetryAfterSeconds()).isEqualTo(17);
        assertThat(catchThrowableOfType(ApiException.class, door::countUnknown).getStatus().value()).isEqualTo(429);
    }

    @Test
    void withoutRedisTheReadGoesOn() {
        WebPageDoor door = door(true, SECRET);
        when(limits.tryHit(anyString(), anyInt(), any())).thenThrow(new QueryTimeoutException("Redis"));
        assertThatCode(door::count).doesNotThrowAnyException();
        assertThatCode(door::countUnknown).doesNotThrowAnyException();
        assertThatCode(() -> door.countDay(UUID.randomUUID())).doesNotThrowAnyException();
    }

    @Test
    void daysAreCountedApartFromPagesASalonsOwnFirst() {
        WebPageDoor door = door(true, SECRET);
        UUID salon = UUID.randomUUID();
        door.countDay(salon);
        verify(limits).tryHit("salon-web-page-days:" + salon, 200, Duration.ofMinutes(1));
        verify(limits).tryHit("salon-web-page-days", 300, Duration.ofMinutes(1));
        when(limits.tryHit("salon-web-page-days:" + salon, 200, Duration.ofMinutes(1))).thenReturn(false);
        assertThat(catchThrowableOfType(ApiException.class, () -> door.countDay(salon)).getStatus().value()).isEqualTo(429);
        verifyNoMoreInteractionsOnShared();
        door.count();
        verify(limits).tryHit("salon-web-page", 100, Duration.ofMinutes(1));
    }

    /** One salon over its own number uses up nobody else's. */
    private void verifyNoMoreInteractionsOnShared() {
        verify(limits, times(1)).tryHit("salon-web-page-days", 300, Duration.ofMinutes(1));
    }
}
