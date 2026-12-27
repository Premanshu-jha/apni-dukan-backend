package in.apnidukan.salon.service;

import in.apnidukan.common.context.OnlineBookings;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.SalonVersionStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/** {@link OnlineBookings}, by the same reads that refuse a booking (SalonSetups.Current). */
@Component
class OnlineBookingsNow implements OnlineBookings {

    private final SalonVersionStore versions;
    private final PublicNumberStore numbers;
    private final ShopDirectory shops;
    private final Clock clock;

    OnlineBookingsNow(SalonVersionStore versions, PublicNumberStore numbers, ShopDirectory shops, Clock clock) {
        this.versions = versions;
        this.numbers = numbers;
        this.shops = shops;
        this.clock = clock;
    }

    @Override
    public State of(UUID shopId) {
        if (shops.find(shopId).filter(s -> "APPROVED".equals(s.status())).isEmpty()) {
            return State.NOT_LIVE;
        }
        SalonVersionStore.Now now = versions.findWithPause(shopId);
        if (now.noNumber()) {
            return numbers.of(shopId).filter(a -> a.next() != null && a.nextLandline()).isPresent() ? State.OUR_CALL : State.NO_NUMBER;
        }
        return now.pausedUntil() != null && now.pausedUntil().isAfter(clock.instant()) ? State.PAUSED : State.ON;
    }

    @Override
    public boolean open(UUID shopId) {
        if (of(shopId) != State.ON) {
            return false;
        }
        Instant until = versions.findWithPause(shopId).bookableUntil();
        return until == null || until.isAfter(clock.instant());
    }
}
