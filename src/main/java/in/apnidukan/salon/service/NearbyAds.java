package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The salons around a point and which of them have an ad, kept a minute per server and per square of about a kilometre: the
 * same for everybody there, so a full evening reads each square once a minute, not once a person. Everything about a person
 * is left to the caller, and so is asking again, for the one ad that is shown, whether it still may be (SalonAds).
 */
@Component
class NearbyAds {

    static final Duration KEPT = Duration.ofMinutes(1);
    /** Squares a degree: 1.1 km from south to north, and at most that from west to east. */
    private static final int SQUARES = 100;
    /** From a square's middle to its corner, at most. */
    private static final int TO_CORNER_METRES = 800;
    /** Salons read for a square; the busiest have a few hundred. */
    private static final int MOST = 2_000;
    /** Salons kept in all squares together, about 100 bytes each and a few hundred for one with an ad. */
    private static final long KEPT_SALONS = 200_000;

    private static final class Busy extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Busy() {
            super("too many squares at once", null, false, false);
        }
    }

    private record Square(int lat, int lng, boolean testSalons) {
    }

    private record Spot(UUID id, double lat, double lng, SalonCategory category, SalonLevel level) {
    }

    /** @param ads the salons whose ad is on, whose plan has it, and where somebody can be booked */
    private record Around(List<Spot> salons, Map<UUID, ShopCard> ads) {
    }

    /**
     * @param ads     by salon, each with its distance from the point
     * @param nearest the first two of the salon list there with the same filters
     */
    record Near(Map<UUID, ShopCard> ads, Set<UUID> nearest) {
        Near {
            ads = Map.copyOf(ads);
            nearest = Set.copyOf(nearest);
        }
    }

    private final ShopDirectory shops;
    private final SalonOwnCardStore cards;
    private final SalonFeatures features;
    private final SalonSetups setups;
    private final Clock clock;
    private final OneLoad<Square, Around> squares;
    /** Package-private for the test, which takes every place. */
    final Semaphore places;

    NearbyAds(ShopDirectory shops, SalonOwnCardStore cards, SalonFeatures features, SalonSetups setups, Clock clock,
              @Value("${app.salon.ads.reads-at-once:5}") int readsAtOnce) {
        this.places = new Semaphore(Math.max(1, readsAtOnce));
        this.shops = shops;
        this.cards = cards;
        this.features = features;
        this.setups = setups;
        this.clock = clock;
        this.squares = new OneLoad<>(Caffeine.newBuilder().maximumWeight(KEPT_SALONS)
                .weigher((Square s, Around a) -> 1 + a.salons().size() + 4 * a.ads().size()).expireAfterWrite(KEPT)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis())).build());
    }

    /**
     * The ads within the salon list's distance of the point, with the list's filters. Empty: too many squares are being read at
     * this moment, as by somebody making up places; what is kept is answered all the same.
     */
    Optional<Near> at(BigDecimal latitude, BigDecimal longitude, boolean testSalons, Set<SalonCategory> categories,
            Set<SalonLevel> levels) {
        double lat = latitude.doubleValue();
        double lng = longitude.doubleValue();
        Square square = new Square((int) Math.floor(lat * SQUARES), (int) Math.floor(lng * SQUARES), testSalons);
        Around around;
        try {
            around = squares.get(square, () -> placed(square));
        } catch (Busy tooMany) {
            return Optional.empty();
        }
        Map<UUID, Double> metres = new HashMap<>();
        for (Spot s : around.salons()) {
            double m = MySalons.metres(lat, lng, s.lat(), s.lng());
            if (m <= BookingService.RADIUS_METRES && (categories.isEmpty() || categories.contains(s.category()))
                    && (levels.isEmpty() || levels.contains(s.level()))) {
                metres.put(s.id(), m);
            }
        }
        Map<UUID, ShopCard> ads = new HashMap<>();
        around.ads().forEach((id, card) -> {
            if (metres.containsKey(id)) {
                ads.put(id, MySalons.away(card, metres.get(id)));
            }
        });
        return Optional.of(new Near(ads, metres.entrySet().stream().sorted(Map.Entry.<UUID, Double>comparingByValue()
                .thenComparing(Map.Entry.comparingByKey())).limit(2).map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toSet())));
    }

    private Around placed(Square q) {
        if (!places.tryAcquire()) {
            throw new Busy();
        }
        try {
            return read(q);
        } finally {
            places.release();
        }
    }

    private Around read(Square q) {
        List<ShopCard> salons = shops.nearby("SALON", middle(q.lat()), middle(q.lng()),
                BookingService.RADIUS_METRES + TO_CORNER_METRES, MOST, null, true, null, q.testSalons());
        List<UUID> on = List.copyOf(cards.ads(salons.stream().map(ShopCard::id).toList()).keySet());
        SalonFeatures.Cache plans = features.cache();
        plans.load(on);
        List<UUID> inPlan = on.stream().filter(id -> CardKind.NEW_PEOPLE.on(plans.plan(id))).toList();
        Set<UUID> open = bookable(setups.currentAll(inPlan).values(), clock.instant());
        Map<UUID, ShopCard> ads = new HashMap<>();
        salons.stream().filter(s -> open.contains(s.id())).forEach(s -> ads.put(s.id(), s));
        return new Around(salons.stream().map(s -> new Spot(s.id(), s.latitude().doubleValue(), s.longitude().doubleValue(),
                s.category(), s.level())).toList(), Map.copyOf(ads));
    }

    private static BigDecimal middle(int square) {
        return BigDecimal.valueOf(square * 2L + 1, 0).divide(BigDecimal.valueOf(2L * SQUARES));
    }

    /** Those that take bookings now, with somebody who can be booked. */
    static Set<UUID> bookable(Collection<SalonSetups.Current> salons, Instant now) {
        return salons.stream().filter(c -> bookable(c, now)).map(SalonSetups.Current::shopId)
                .collect(java.util.stream.Collectors.toSet());
    }

    static boolean bookable(SalonSetups.Current c, Instant now) {
        return !c.closedAt(now) && somebody(c.setup());
    }

    /** Somebody works here with hours and a service that is still offered. */
    static boolean somebody(SalonSetups.Setup setup) {
        Set<UUID> offered = setup.services().stream().map(s -> s.serviceId()).collect(java.util.stream.Collectors.toSet());
        return setup.barbers().stream().anyMatch(b -> b.bookable() && b.serviceIds().stream().anyMatch(offered::contains));
    }
}
