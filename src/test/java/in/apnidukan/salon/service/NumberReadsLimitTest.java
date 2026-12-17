package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.JwtProperties;
import in.apnidukan.common.security.RateLimiter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The counter's number lookups (NumberReads): Redis down is refused with 503 SERVICE_BUSY, never let through (row
 * 21R.6); each person's distinct numbers are counted on one key, as keyed hashes of the normalised number (21R.25).
 */
class NumberReadsLimitTest {

    private static final JwtProperties JWT = new JwtProperties("a-test-secret-of-at-least-32-characters!!", 15, 30);

    @Test
    void numberLookupsAreRefusedWith503WhileRedisIsDown() {
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryAddDistinct(anyString(), anyString(), anyInt(), any()))
                .thenThrow(new RedisConnectionFailureException("down"));
        assertThatThrownBy(() -> new NumberReads(limits, JWT).require(UUID.randomUUID(), "98480 12345"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(503);
                    assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                    assertThat(e.getRetryAfterSeconds()).isEqualTo(5L);
                });
    }

    @Test
    void eachPersonsNumbersAreCountedOnOneKeyAsKeyedHashesOfTheNormalisedNumber() {
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryAddDistinct(anyString(), anyString(), anyInt(), any())).thenReturn(true);
        UUID person = UUID.randomUUID();
        NumberReads reads = new NumberReads(limits, JWT);
        reads.require(person, "+91 98480 12345");
        reads.require(person, "098480-12345");
        ArgumentCaptor<String> member = ArgumentCaptor.forClass(String.class);
        verify(limits, org.mockito.Mockito.times(2)).tryAddDistinct(eq("number-set:" + person), member.capture(),
                eq(120), eq(java.time.Duration.ofHours(1)));
        // The same number however typed is one member; never the number itself
        assertThat(member.getAllValues()).containsOnly(reads.hash("9848012345")).allMatch(h -> !h.contains("12345"));
        assertThat(reads.hash("9848012345")).hasSize(32).isNotEqualTo(new NumberReads(limits,
                new JwtProperties("another-secret-of-at-least-32-characters", 15, 30)).hash("9848012345"));
    }

    @Test
    void aNumberThatIsntOneIsRefusedBeforeAnythingIsCounted() {
        RateLimiter limits = mock(RateLimiter.class);
        assertThatThrownBy(() -> new NumberReads(limits, JWT).require(UUID.randomUUID(), "12345"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_PHONE"));
        verifyNoInteractions(limits);
    }
}
