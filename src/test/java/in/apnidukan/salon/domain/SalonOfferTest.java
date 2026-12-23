package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The offer's rules: when it applies, its prices, and when two overlap. */
class SalonOfferTest {

    private static final UUID HAIRCUT = UUID.randomUUID();
    private static final UUID BEARD = UUID.randomUUID();
    private static final LocalDate FRI = LocalDate.of(2026, 11, 13);
    private static final Instant NOW = Instant.parse("2026-11-11T05:00:00Z");

    private static SalonOffer offer(int percent, Set<UUID> services, LocalDate from, LocalDate to, Integer fromMin,
                                    Integer toMin) {
        return new SalonOffer(UUID.randomUUID(), UUID.randomUUID(), percent, services.isEmpty(), services, from, to,
                fromMin, toMin, null, 0, NOW);
    }

    private static Instant at(LocalDate d, int hour, int minute) {
        return LocalDateTime.of(d, java.time.LocalTime.of(hour, minute)).atZone(SalonTime.ZONE).toInstant();
    }

    @Test
    void appliesOnlyInsideItsDaysAndHoursUntilEnded() {
        SalonOffer o = offer(20, Set.of(HAIRCUT), FRI, FRI.plusDays(2), 12 * 60, 16 * 60);
        assertThat(o.appliesAt(at(FRI, 12, 0))).isTrue();
        assertThat(o.appliesAt(at(FRI, 15, 45))).isTrue();
        assertThat(o.appliesAt(at(FRI, 16, 0))).isFalse();   // until 16:00, not included
        assertThat(o.appliesAt(at(FRI, 11, 45))).isFalse();
        assertThat(o.appliesAt(at(FRI.plusDays(2), 13, 0))).isTrue();   // the last day is included
        assertThat(o.appliesAt(at(FRI.plusDays(3), 13, 0))).isFalse();
        assertThat(o.appliesAt(at(FRI.minusDays(1), 13, 0))).isFalse();
        SalonOffer allDay = offer(10, Set.of(), FRI, FRI, null, null);
        assertThat(allDay.appliesAt(at(FRI, 0, 0))).isTrue();
        assertThat(allDay.appliesAt(at(FRI, 23, 45))).isTrue();
        SalonOffer ended = new SalonOffer(o.id(), o.shopId(), 20, false, Set.of(HAIRCUT), FRI, FRI, null, null, NOW, 0,
                NOW);
        assertThat(ended.appliesAt(at(FRI, 13, 0))).isFalse();
    }

    @Test
    void offerPricesAreRoundedDownToTheRupee() {
        assertThat(SalonOffer.priceOf(15_000, 20)).isEqualTo(12_000);   // ₹150 → ₹120
        assertThat(SalonOffer.priceOf(10_100, 20)).isEqualTo(8_000);    // ₹80.80 → ₹80: ₹81 would be only 19.8% off
        assertThat(SalonOffer.priceOf(14_900, 15)).isEqualTo(12_600);   // ₹126.65 → ₹126
        assertThat(SalonOffer.priceOf(9_900, 50)).isEqualTo(4_900);     // ₹49.50 → ₹49
        assertThat(SalonOffer.priceOf(100, 50)).isEqualTo(100);         // never below ₹1
        assertThat(SalonOffer.priceOf(0, 50)).isZero();                 // free stays free
        // Whatever the price and percent, the cut is never less than said (from ₹20 up, where ₹1 isn't the floor)
        for (int percent = SalonOffer.MIN_PERCENT; percent <= SalonOffer.MAX_PERCENT; percent++) {
            for (long paise = 2_000; paise <= 60_000; paise += 50) {
                assertThat(SalonOffer.priceOf(paise, percent) * 100).isLessThanOrEqualTo(paise * (100 - percent));
            }
        }
        // Loyalty rewards, and offers whose prices were never fixed: to the nearest rupee, as before
        assertThat(SalonOffer.nearestPriceOf(14_900, 15)).isEqualTo(12_700);
        assertThat(SalonOffer.nearestPriceOf(9_900, 50)).isEqualTo(5_000);
    }

    private static SalonOffer fixed(SalonOffer o, OfferPrice... prices) {
        Map<UUID, OfferPrice> byService = Arrays.stream(prices).collect(Collectors.toMap(OfferPrice::serviceId,
                p -> p));
        return new SalonOffer(o.id(), o.shopId(), o.percentOff(), o.allServices(), o.serviceIds(), o.startsOn(),
                o.endsOn(), o.fromMin(), o.toMin(), o.endedAt(), o.notified(), o.createdAt(), byService, NOW);
    }

    private static BookedService service(UUID id, long paise) {
        return new BookedService(id, "Service", 30, paise, false);
    }

    @Test
    void aFixedPriceStaysWhenTheListPriceChangesAndALowerListPriceWins() {
        SalonOffer o = fixed(offer(20, Set.of(), FRI, FRI, null, null),
                new OfferPrice(HAIRCUT, 20_000, 16_000, false, 20_000L, false, true));
        assertThat(o.priced(service(HAIRCUT, 20_000)).pricePaise()).isEqualTo(16_000);
        BookedService raised = o.priced(service(HAIRCUT, 30_000));
        assertThat(raised.pricePaise()).isEqualTo(16_000);
        assertThat(raised.listPricePaise()).isEqualTo(30_000L);
        assertThat(raised.lowestBefore()).isEqualTo(20_000L);
        assertThat(o.priced(service(HAIRCUT, 16_000))).isNull();   // the same: no offer to speak of
        assertThat(o.priced(service(HAIRCUT, 12_000))).isNull();   // its own price is lower, and is charged
        // "All services" are those it was published with: one added since isn't in it, nor in the way of a new offer
        assertThat(o.covers(BEARD)).isFalse();
        assertThat(o.priced(service(BEARD, 8_000))).isNull();
        assertThat(o.overlaps(FRI, FRI, null, null, false, Set.of(BEARD))).isFalse();
        assertThat(o.overlaps(FRI, FRI, null, null, false, Set.of(HAIRCUT))).isTrue();
    }

    private static OfferPrice price(UUID id, long list, long offer, Long lowest) {
        return new OfferPrice(id, list, offer, false, lowest, false, lowest != null);
    }

    @Test
    void aPercentageIsSaidOnlyWhenEveryServiceIsThatMuchBelowItsOwnLowest() {
        SalonOffer all = offer(20, Set.of(), FRI, FRI, null, null);
        OfferPrice cut = price(HAIRCUT, 20_000, 16_000, 20_000L);
        BookedService haircut = service(HAIRCUT, 20_000);
        BookedService beard = service(BEARD, 10_000);
        assertThat(fixed(all, cut).percentShown(List.of(haircut))).isEqualTo(20);
        assertThat(fixed(all, cut).percentShown(List.of(haircut, beard))).isEqualTo(20);   // the beard isn't in it
        SalonOffer withFree = fixed(all, cut, price(BEARD, 0, 0, 0L));
        assertThat(withFree.percentShown(List.of(haircut, service(BEARD, 0)))).isEqualTo(20);
        assertThat(withFree.percentShown(List.of(service(BEARD, 0)))).isNull();
        SalonOffer wasCheaper = fixed(all, cut, price(BEARD, 10_000, 8_000, 9_000L));   // 11% below
        assertThat(wasCheaper.priced(beard).reallyLower()).isTrue();
        assertThat(wasCheaper.percentShown(List.of(haircut, beard))).isNull();
        assertThat(wasCheaper.percentShown(List.of(haircut))).isEqualTo(20);   // nobody does the beard trim
        SalonOffer notLower = fixed(all, cut, price(BEARD, 10_000, 8_000, 8_000L));
        assertThat(notLower.priced(beard).reallyLower()).isFalse();
        assertThat(notLower.percentShown(List.of(haircut, beard))).isNull();
        assertThat(notLower.lowers(List.of(beard))).isFalse();
        assertThat(notLower.lowers(List.of(haircut, beard))).isTrue();
        SalonOffer noEarlier = fixed(all, price(BEARD, 10_000, 8_000, null));
        assertThat(noEarlier.priced(beard).reallyLower()).isFalse();
        assertThat(noEarlier.percentShown(List.of(beard))).isNull();
        assertThat(all.percentShown(List.of(haircut))).isNull();   // prices not fixed yet
        assertThat(fixed(all, cut).percentShown(List.of())).isNull();
    }

    @Test
    void aServiceNoLongerCutByTheOfferTakesThePercentageAway() {
        SalonOffer o = fixed(offer(20, Set.of(), FRI, FRI, null, null), price(HAIRCUT, 20_000, 16_000, 20_000L),
                price(BEARD, 10_000, 8_000, 10_000L));
        assertThat(o.percentShown(List.of(service(HAIRCUT, 20_000), service(BEARD, 10_000)))).isEqualTo(20);
        assertThat(o.percentShown(List.of(service(HAIRCUT, 20_000), service(BEARD, 7_000)))).isNull();
    }

    @Test
    void aListPriceLoweredUnderTheLowestLeavesThePriceAlone() {
        SalonOffer o = fixed(offer(20, Set.of(), FRI, FRI, null, null), price(HAIRCUT, 20_000, 16_000, 19_000L));
        BookedService same = o.priced(service(HAIRCUT, 19_000));   // down to the lowest itself: still true
        assertThat(same.reallyLower()).isTrue();
        assertThat(BookedService.lowestTotal(List.of(same))).isEqualTo(19_000L);
        BookedService lowered = o.priced(service(HAIRCUT, 18_900));
        assertThat(lowered.pricePaise()).isEqualTo(16_000);
        assertThat(lowered.lowestBefore()).isEqualTo(19_000L);   // never another number under that name
        assertThat(lowered.reallyLower()).isFalse();
        assertThat(BookedService.lowestTotal(List.of(lowered))).isNull();
        assertThat(o.lowers(List.of(service(HAIRCUT, 18_900)))).isFalse();
        SalonOffer five = fixed(offer(5, Set.of(), FRI, FRI, null, null), price(HAIRCUT, 20_000, 16_000, 20_000L));
        assertThat(five.percentShown(List.of(service(HAIRCUT, 20_000)))).isEqualTo(5);
        assertThat(five.percentShown(List.of(service(HAIRCUT, 19_900)))).isNull();
        assertThat(o.priced(service(HAIRCUT, 30_000)).reallyLower()).isTrue();
    }

    @Test
    void whatWasPaidDecidesNotTheOffersPrice() {
        // Booked at ₹240 (20% off ₹300) before the offer's prices were fixed at ₹160, with a lowest of ₹200
        BookedService paid = new BookedService(HAIRCUT, "Haircut", 30, 24_000, false, UUID.randomUUID(), 30_000L,
                price(HAIRCUT, 20_000, 16_000, 20_000L));
        assertThat(paid.reallyLower()).isFalse();
        assertThat(BookedService.lowestTotal(List.of(paid))).isNull();
    }

    @Test
    void anOfferPriceIsNeverAboveTheListPrice() {
        assertThat(SalonOffer.priceOf(50, 20)).isEqualTo(50);   // ₹0.50: no whole rupee under it
        assertThat(SalonOffer.priceOf(199, 50)).isEqualTo(100);
    }

    @Test
    void theEarlierTotalAddsTheLowestPricesOfWhatIsReallyLowerAndWhatIsPaidForTheRest() {
        SalonOffer o = fixed(offer(20, Set.of(), FRI, FRI, null, null), price(HAIRCUT, 20_000, 16_000, 19_000L),
                price(BEARD, 10_000, 8_000, 8_000L));
        BookedService other = service(UUID.randomUUID(), 5_000);
        List<BookedService> lines = SalonOffer.price(List.of(service(HAIRCUT, 20_000), service(BEARD, 10_000), other),
                List.of(o), at(FRI, 13, 0));
        assertThat(lines.stream().mapToLong(BookedService::pricePaise).sum()).isEqualTo(29_000);
        // The haircut at its lowest, the beard trim at what is paid (it isn't lower), the other at its own price
        assertThat(BookedService.lowestTotal(lines)).isEqualTo(19_000L + 8_000 + 5_000);
        assertThat(BookedService.lowestTotal(List.of(lines.get(1), other))).isNull();
        // A loyalty reward's line at what is paid: its ₹100 list price was never said to be the lowest
        BookedService rewarded = new BookedService(BEARD, "Beard", 15, 5_000, false, null, 10_000L);
        assertThat(BookedService.lowestTotal(List.of(lines.get(0), rewarded))).isEqualTo(19_000L + 5_000);
        assertThat(BookedService.lowestTotal(List.of(rewarded))).isNull();
    }

    @Test
    void onlyTheCoveredServicesOfABookingInsideTheOfferGetIt() {
        BookedService haircut = new BookedService(HAIRCUT, "Haircut", 30, 15_000, false);
        BookedService beard = new BookedService(BEARD, "Beard trim", 15, 8_000, false);
        SalonOffer o = offer(20, Set.of(HAIRCUT), FRI, FRI, 12 * 60, 16 * 60);
        List<BookedService> inside = SalonOffer.price(List.of(haircut, beard), List.of(o), at(FRI, 13, 0));
        assertThat(inside.get(0).pricePaise()).isEqualTo(12_000);
        assertThat(inside.get(0).listPricePaise()).isEqualTo(15_000);
        assertThat(inside.get(0).offerId()).isEqualTo(o.id());
        assertThat(inside.get(1)).isEqualTo(beard);   // not covered: its own price, no offer
        assertThat(SalonOffer.price(List.of(haircut, beard), List.of(o), at(FRI, 17, 0)))
                .containsExactly(haircut, beard);
        // Two that apply (not allowed, but never both): the bigger discount
        SalonOffer bigger = offer(30, Set.of(), FRI, FRI, null, null);
        assertThat(SalonOffer.price(List.of(haircut), List.of(o, bigger), at(FRI, 13, 0)).get(0).pricePaise())
                .isEqualTo(10_500);
    }

    @Test
    void overlapsNeedTheSameDaysHoursAndServices() {
        SalonOffer o = offer(20, Set.of(HAIRCUT), FRI, FRI.plusDays(2), 12 * 60, 16 * 60);
        // Same service, days and hours meet
        assertThat(o.overlaps(FRI.plusDays(2), FRI.plusDays(5), 15 * 60, 18 * 60, false, Set.of(HAIRCUT))).isTrue();
        // Hours only touch (16:00 to 18:00 after 12:00 to 16:00): no
        assertThat(o.overlaps(FRI, FRI, 16 * 60, 18 * 60, false, Set.of(HAIRCUT))).isFalse();
        // Other days: no
        assertThat(o.overlaps(FRI.plusDays(3), FRI.plusDays(4), null, null, false, Set.of(HAIRCUT))).isFalse();
        // Another service: no; all services: yes
        assertThat(o.overlaps(FRI, FRI, null, null, false, Set.of(BEARD))).isFalse();
        assertThat(o.overlaps(FRI, FRI, null, null, true, Set.of())).isTrue();
        // An all-day new one meets its hours
        assertThat(o.overlaps(FRI, FRI, null, null, false, Set.of(HAIRCUT))).isTrue();
        // Ended early: no longer in the way
        SalonOffer ended = new SalonOffer(o.id(), o.shopId(), 20, false, Set.of(HAIRCUT), FRI, FRI.plusDays(2),
                12 * 60, 16 * 60, NOW, 0, NOW);
        assertThat(ended.overlaps(FRI, FRI, null, null, true, Set.of())).isFalse();
    }
}
