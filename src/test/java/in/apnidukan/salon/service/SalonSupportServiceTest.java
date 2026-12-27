package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.BirthdayStore;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.repo.StrikeStore;
import in.apnidukan.salon.repo.SupportLog;
import in.apnidukan.salon.repo.WalkInWhatsAppStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** M11's lookup when its per-person count can't be checked (row 21.27): refused, never let through. */
class SalonSupportServiceTest {

    @Test
    void lookupsAreRefusedWith503WhileRedisIsDown() {
        UUID support = UUID.randomUUID();
        UserDirectory users = mock(UserDirectory.class);
        when(users.teamRole(support)).thenReturn(TeamRole.SUPPORT);
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenThrow(new RedisConnectionFailureException("down"));
        CustomerStore customers = mock(CustomerStore.class);
        SupportLog log = mock(SupportLog.class);
        SalonSupportService service = new SalonSupportService(users, mock(StrikeStore.class),
                mock(AppointmentStore.class), mock(ShopDirectory.class), customers, mock(BirthdayStore.class),
                mock(WalkInWhatsAppStore.class), limits, log, mock(LoyaltyStore.class),
                Clock.fixed(Instant.parse("2026-12-17T06:30:00Z"), ZoneOffset.UTC), mock(SalonNotices.class),
                mock(in.apnidukan.common.notify.SecurityAlerts.class),
                mock(in.apnidukan.common.context.WhatsAppNumbers.class), mock(BookingPauses.class));
        assertThatThrownBy(() -> service.lookUpWalkInNumber(support, "9848012345"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    org.assertj.core.api.Assertions.assertThat(e.getStatus().value()).isEqualTo(503);
                    org.assertj.core.api.Assertions.assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                    org.assertj.core.api.Assertions.assertThat(e.getRetryAfterSeconds()).isEqualTo(5L);
                });
        // Nothing read, nothing logged
        verifyNoInteractions(customers, log);
    }
}
