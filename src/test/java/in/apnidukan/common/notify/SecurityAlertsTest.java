package in.apnidukan.common.notify;

import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** H3: the alerts' two guards that don't need a database: numbers hidden, and the hourly allowance without Redis. */
class SecurityAlertsTest {

    @Test
    void phoneNumbersHoweverWrittenAreHiddenButIdsCountsAndTimesStay() {
        assertThat(SecurityAlerts.withoutNumbers("call 9848012345 now")).isEqualTo("call (number hidden) now");
        assertThat(SecurityAlerts.withoutNumbers("+91 98480 12345")).isEqualTo("(number hidden)");
        assertThat(SecurityAlerts.withoutNumbers("+919848012345 / 09848012345"))
                .isEqualTo("(number hidden) / (number hidden)");
        assertThat(SecurityAlerts.withoutNumbers("phone 9848012345 → 9848054321"))
                .isEqualTo("phone (number hidden) → (number hidden)");
        String kept = "account id 4d2c1a2b-1234-5678-9012-123456789012, 21 lookups (30 an hour), "
                + "17 Dec 2026, 1:32 PM, ******2345";
        assertThat(SecurityAlerts.withoutNumbers(kept)).isEqualTo(kept);
        assertThat(SecurityAlerts.withoutNumbers(null)).isEmpty();
    }

    @Test
    void withRedisDownEachServerStillKeepsToTheHoursAllowance() {
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenThrow(new RedisConnectionFailureException("down"));
        TestClock clock = new TestClock(Instant.parse("2026-12-17T08:00:00Z"));
        SecurityAlerts alerts = new SecurityAlerts(null, null, limits, clock);
        SecurityAlerts.Kind kind = SecurityAlerts.Kind.TOKEN_REUSED;
        for (int i = 0; i < kind.perHour(); i++) {
            assertThat(alerts.allowed(kind)).isTrue();
        }
        assertThat(alerts.allowed(kind)).isFalse();
        assertThat(alerts.allowed(SecurityAlerts.Kind.ADMIN_SIGN_IN)).isTrue();   // each kind its own count
        clock.advance(Duration.ofMinutes(61));
        assertThat(alerts.allowed(kind)).isTrue();   // a new hour
    }

    @Test
    void timesAreIndiasClock() {
        assertThat(SecurityAlerts.time(Instant.parse("2026-12-17T08:02:00Z"))).isEqualTo("17 Dec 2026, 1:32 PM");
    }
}
