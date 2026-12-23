package in.apnidukan.salon.api;

import in.apnidukan.salon.api.BookingResponses.OfferBadge;
import in.apnidukan.salon.api.BookingResponses.Slot;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPriceView;
import in.apnidukan.salon.api.SalonOfferResponses.OfferView;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.OfferPrice;
import in.apnidukan.salon.domain.SalonOffer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** An offer as the salon and its customers see it, and a free time's totals. */
class OfferViewTest {

    private static final UUID CUT = UUID.randomUUID();
    private static final UUID BEARD = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-10T04:30:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 11);

    /** 20% off everything: haircut ₹200 to ₹160, beard trim ₹100 to ₹80. */
    private static final SalonOffer ALL = new SalonOffer(UUID.randomUUID(), UUID.randomUUID(), 20, true, Set.of(), DAY,
            DAY, null, null, null, 0, NOW, Map.of(CUT, price(CUT, 20_000), BEARD, price(BEARD, 10_000)), NOW);

    private static OfferPrice price(UUID id, long list) {
        return new OfferPrice(id, list, list / 10 * 8, false, list, false, true);
    }

    private static BookedService service(UUID id, String name, long paise) {
        return new BookedService(id, name, 30, paise, false);
    }

    @Test
    void theSalonSeesItsServicesInItsOrderWithNamesAndWhatCustomersAreTold() {
        List<BookedService> active = List.of(service(CUT, "Haircut", 20_000), service(BEARD, "Beard trim", 8_000));
        OfferView v = OfferView.ofSalon(ALL, active, active);
        assertThat(v.prices().stream().map(OfferPriceView::name).toList()).isEqualTo(List.of("Haircut"));
        assertThat(v.percentShown()).isNull();   // the beard trim's own price is as low
        assertThat(OfferView.of(ALL, active).percentShown()).isNull();
        assertThat(OfferBadge.of(ALL, active).percentShown()).isNull();
        List<BookedService> other = List.of(service(BEARD, "Beard trim", 10_000), service(CUT, "Haircut", 20_000));
        OfferView both = OfferView.ofSalon(ALL, other, List.of(other.get(1)));
        assertThat(both.prices().stream().map(OfferPriceView::name).toList())
                .isEqualTo(List.of("Beard trim", "Haircut"));
        assertThat(both.percentShown()).isEqualTo(20);
        assertThat(OfferView.ofSalon(ALL, other, List.of()).lower()).isFalse();   // nobody can book any
        OfferView over = OfferView.ended(ALL, other);
        assertThat(over.prices().size()).isEqualTo(0);
        assertThat(over.percentShown()).isEqualTo(20);
        assertThat(over.lower()).isTrue();
        // As it was published, whatever the prices are now; and only what customers can book, as while it ran
        assertThat(OfferView.ended(ALL, active).percentShown()).isEqualTo(20);
        assertThat(OfferView.ended(ALL, List.of()).percentShown()).isNull();
        assertThat(OfferView.ended(ALL, List.of()).lower()).isFalse();
    }

    @Test
    void theEarlierTotalOfAStartGoesWithWhatIsPaidThere() {
        List<BookedService> priced = List.of(ALL.priced(service(CUT, "Haircut", 20_000)),
                service(BEARD, "Beard trim", 10_000));
        Slot plain = Slot.of(NOW, NOW, priced, null);
        assertThat(plain.lowestTotalPaise()).isEqualTo(30_000L);
        assertThat(plain.rewardTotalPaise()).isNull();
        // With a 50% reward on the beard trim: ₹160 + ₹50 paid, beside ₹200 + ₹50
        Slot rewarded = Slot.of(NOW, NOW, priced, List.of(priced.get(0),
                new BookedService(BEARD, "Beard trim", 30, 5_000, false, null, 10_000L)));
        assertThat(rewarded.pricePaise()).isEqualTo(26_000);
        assertThat(rewarded.rewardTotalPaise()).isEqualTo(21_000L);
        assertThat(rewarded.lowestTotalPaise()).isEqualTo(25_000L);
        assertThat(plain.offerIds()).isEqualTo(List.of(ALL.id()));
        assertThat(plain.rewardServiceIds()).isEqualTo(List.of());
        assertThat(rewarded.offerIds()).isEqualTo(List.of(ALL.id()));   // the haircut's
        assertThat(rewarded.rewardServiceIds()).isEqualTo(List.of(BEARD));
        // The reward beats the offer on the haircut too: no offer line, nothing of the offer crossed out
        Slot all = Slot.of(NOW, NOW, priced, List.of(
                new BookedService(CUT, "Haircut", 30, 10_000, false, null, 20_000L),
                new BookedService(BEARD, "Beard trim", 30, 5_000, false, null, 10_000L)));
        assertThat(all.offerIds()).isEqualTo(List.of());
        assertThat(all.rewardServiceIds()).isEqualTo(List.of(CUT, BEARD));
        assertThat(all.lowestTotalPaise()).isNull();
    }
}
