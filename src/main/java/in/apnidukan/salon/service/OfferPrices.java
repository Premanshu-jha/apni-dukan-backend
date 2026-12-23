package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.LowestPrice;
import in.apnidukan.salon.domain.LowestPrice.Found;
import in.apnidukan.salon.domain.LowestPrice.History;
import in.apnidukan.salon.domain.LowestPrice.Span;
import in.apnidukan.salon.domain.OfferPrice;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.repo.PriceHistoryStore;
import in.apnidukan.salon.repo.SalonOfferStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * An offer's prices as they are fixed when it is published: each service's price in rupees, and the lowest it was
 * offered at in the 30 days before (LowestPrice). For the preview, publishing, and OfferPricesJob.
 */
@Component
public class OfferPrices {

    private final PriceHistoryStore history;
    private final SalonOfferStore offers;

    public OfferPrices(PriceHistoryStore history, SalonOfferStore offers) {
        this.history = history;
        this.offers = offers;
    }

    /** A service to price: its id, its name, and its list price when the offer is published. */
    public record Item(UUID serviceId, String name, long listPaise, boolean from) {
    }

    /** @param lastOn the last day its lowest price was in force before the offer; null when it had no earlier price */
    public record Fixed(OfferPrice price, LocalDate lastOn) {
    }

    /** The prices of an offer of this percent published at this moment, in the order given. Three reads. */
    public List<Fixed> fix(UUID shopId, List<Item> items, int percentOff, Instant published) {
        return fix(shopId, items, percentOff, published, new History(history.spans(shopId)));
    }

    /**
     * As above for an offer already published (from before V282): the services it covered then, at their list prices
     * then.
     */
    public List<OfferPrice> fixLate(SalonOffer offer) {
        List<Span> spans = history.spans(offer.shopId());
        // One span at most per service at a moment; the salon's own order doesn't matter here
        List<Item> items = spans.stream().filter(s -> s.at(offer.createdAt()) && offer.covers(s.serviceId()))
                .collect(Collectors.toMap(Span::serviceId, Function.identity(), (a, b) -> b)).values().stream()
                .map(s -> new Item(s.serviceId(), s.name(), s.paise(), s.from())).toList();
        return fix(offer.shopId(), items, offer.percentOff(), offer.createdAt(), new History(spans)).stream()
                .map(Fixed::price).toList();
    }

    private List<Fixed> fix(UUID shopId, List<Item> items, int percentOff, Instant published,
                            History spans) {
        Instant live = history.liveSince(shopId).orElse(null);
        List<SalonOffer> earlier = offers.offeredBetween(shopId, LowestPrice.windowStart(published), published);
        return items.stream().map(s -> {
            Found low = LowestPrice.of(s.serviceId(), s.name(), s.listPaise(), spans, earlier, live, published);
            return new Fixed(new OfferPrice(s.serviceId(), s.listPaise(), SalonOffer.priceOf(s.listPaise(), percentOff),
                    s.from(), low == null ? null : low.paise(), low != null && low.from(),
                    low != null && low.full30Days()), low == null ? null : low.lastOn());
        }).toList();
    }

    static Map<UUID, OfferPrice> byService(List<OfferPrice> prices) {
        return prices.stream().collect(Collectors.toMap(OfferPrice::serviceId, Function.identity()));
    }

}
