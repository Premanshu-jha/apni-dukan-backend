package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

class NearbyAdsTest {

    private final NearbyAds ads = new NearbyAds(mock(ShopDirectory.class), mock(SalonOwnCardStore.class),
            mock(SalonFeatures.class, RETURNS_DEEP_STUBS), mock(SalonSetups.class),
            Clock.fixed(Instant.parse("2027-01-06T06:30:00Z"), ZoneOffset.UTC), 2);

    private Optional<NearbyAds.Near> at(String latitude) {
        return ads.at(new BigDecimal(latitude), new BigDecimal("78.364"), false, Set.of(), Set.of());
    }

    /** Somebody making up places can't keep the database busy; a place that is kept is answered all the same. */
    @Test
    void onlyAFewSquaresAreReadAtOnce() {
        assertThat(at("17.465")).isPresent();
        ads.places.acquireUninterruptibly(2);
        assertThat(at("17.475")).isEmpty();
        assertThat(at("17.465")).as("kept").isPresent();
        ads.places.release(2);
        assertThat(at("17.475")).as("the refusal isn't kept").isPresent();
        assertThat(ads.places.availablePermits()).isEqualTo(2);
    }
}
