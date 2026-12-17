package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.junit.jupiter.api.Test;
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
import static org.mockito.Mockito.when;

/**
 * The counter's number lookups (WhatsApp state, loyalty number) when their per-person count can't be checked: refused
 * with 503 SERVICE_BUSY, never let through (re-check panel, row 21R.6); and one count for both (21R.5).
 */
class NumberReadsLimitTest {

    @Test
    void numberLookupsAreRefusedWith503WhileRedisIsDown() {
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenThrow(new RedisConnectionFailureException("down"));
        assertThatThrownBy(() -> SalonWhatsApp.requireNumberReadsLeft(limits, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(503);
                    assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                    assertThat(e.getRetryAfterSeconds()).isEqualTo(5L);
                });
    }

    @Test
    void bothLookupsCountOnThePersonsOneKey() {
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        UUID person = UUID.randomUUID();
        SalonWhatsApp.requireNumberReadsLeft(limits, person);
        verify(limits).tryHit(eq("number-reads:" + person), eq(120), eq(java.time.Duration.ofHours(1)));
    }
}
