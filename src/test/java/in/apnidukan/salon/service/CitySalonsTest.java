package in.apnidukan.salon.service;

import in.apnidukan.common.context.CityAreas;
import in.apnidukan.common.context.CityList;
import in.apnidukan.common.context.CityList.CityFacts;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.service.CitySalons.Wanted;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The city list when a server is full, and without Redis; the rest is CityListIntegrationTest's. */
class CitySalonsTest {

    private static final Wanted HERE = new Wanted(new BigDecimal("17.466"), new BigDecimal("78.365"), null, null, null, Set.of(),
            false, null);

    private final CityList list = mock(CityList.class);
    private final CityAreas cities = mock(CityAreas.class);
    private final RateLimiter limits = mock(RateLimiter.class);
    private final CitySalons salons = new CitySalons(list, cities, mock(BookingService.class), mock(ReviewAccounts.class),
            mock(SalonSetups.class), mock(SalonLoads.class), mock(FileRefs.class), limits, Clock.systemUTC(), 2, 60, 400);

    CitySalonsTest() {
        when(cities.cityOf(anyDouble(), anyDouble())).thenReturn(Optional.of(new CityAreas.City(7, "Hyderabad")));
        when(list.facts(anyInt(), anyBoolean(), anyInt())).thenReturn(new CityFacts(3, List.of(PriceGroup.MID)));
        when(list.page(any(), any(), anyInt())).thenReturn(List.of());
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
    }

    @Test
    void whenEveryPlaceIsTakenOneMoreIsToldToComeBackAndAPlaceIsAlwaysGivenBack() {
        salons.places.acquireUninterruptibly(2);
        ApiException busy = catchThrowableOfType(ApiException.class, () -> salons.page(UUID.randomUUID(), HERE));
        assertThat(busy.getCode()).isEqualTo("SERVICE_BUSY");
        assertThat(busy.getStatus().value()).isEqualTo(503);
        assertThat(busy.getRetryAfterSeconds()).isEqualTo(2);
        salons.places.release(2);

        when(list.page(any(), any(), anyInt())).thenThrow(new QueryTimeoutException("slow"));
        for (int i = 0; i < 5; i++) {
            assertThat(catchThrowableOfType(QueryTimeoutException.class, () -> salons.page(UUID.randomUUID(), HERE))).isNotNull();
        }
        assertThat(salons.places.availablePermits()).isEqualTo(2);
    }

    @Test
    void withoutRedisTheListGoesOn() {
        when(limits.tryHit(anyString(), anyInt(), any())).thenThrow(new QueryTimeoutException("Redis is down"));
        assertThat(salons.page(UUID.randomUUID(), HERE).cityTotal()).isEqualTo(3);
    }
}
