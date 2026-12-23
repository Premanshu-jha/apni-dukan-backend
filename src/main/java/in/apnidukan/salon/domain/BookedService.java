package in.apnidukan.salon.domain;

import java.util.UUID;

/**
 * A service inside an appointment, copied at booking time: changing the service's price or length later doesn't
 * change bookings already made.
 * @param pricePaise     what the customer pays (with an offer: the offer price)
 * @param offerId        the salon offer it was booked under; null without one
 * @param listPricePaise the price before the offer; null without one
 * @param offerPrice     the offer's fixed prices for it, with its lowest price before the offer; null without an offer,
 *                       or for one whose prices were never fixed (ended before V282)
 */
public record BookedService(UUID serviceId, String name, int durationMin, long pricePaise, boolean priceIsFrom,
                            UUID offerId, Long listPricePaise, OfferPrice offerPrice) {

    /** Without the offer's fixed prices. */
    public BookedService(UUID serviceId, String name, int durationMin, long pricePaise, boolean priceIsFrom,
                         UUID offerId, Long listPricePaise) {
        this(serviceId, name, durationMin, pricePaise, priceIsFrom, offerId, listPricePaise, null);
    }

    /** A service at its own price (no offer). */
    public BookedService(UUID serviceId, String name, int durationMin, long pricePaise, boolean priceIsFrom) {
        this(serviceId, name, durationMin, pricePaise, priceIsFrom, null, null, null);
    }

    /** The same service at this price under an offer (its list price kept). */
    BookedService withOffer(UUID offer, long offerPaise, OfferPrice fixed) {
        return new BookedService(serviceId, name, durationMin, offerPaise, priceIsFrom, offer, pricePaise, fixed);
    }

    /** The same service with no offer named (a preview's offer has no id yet to show). */
    public BookedService withoutOfferId() {
        return new BookedService(serviceId, name, durationMin, pricePaise, priceIsFrom, null, listPricePaise,
                offerPrice);
    }

    /** Its lowest price of the 30 days before the offer, as stored; null without an offer, or when it had none. */
    public Long lowestBefore() {
        return offerPrice == null ? null : offerPrice.lowestPaise();
    }

    /** lowestBefore() is a "from" price. */
    public boolean lowestBeforeIsFrom() {
        return offerPrice != null && offerPrice.lowestFrom();
    }

    /**
     * It may be called cheaper, with lowestBefore() crossed out beside it: what is paid is under that lowest, and its list
     * price isn't. (Lowered under it after the offer was published, neither number is the honest one to compare with:
     * the price is shown alone.) This is the one place that decides it.
     */
    public boolean reallyLower() {
        return lowerBy(0);
    }

    /** ... and at least this many percent lower. */
    boolean lowerBy(int percent) {
        Long lowest = lowestBefore();
        return lowest != null && listPricePaise != null && listPricePaise >= lowest && pricePaise < lowest
                && pricePaise * 100 <= lowest * (100 - percent);
    }

    /**
     * The earlier total to show crossed out beside what these cost: each really lower service at its lowest before, the
     * others at what is paid (with a loyalty reward: the reward's price). Null when none is really lower.
     */
    public static Long lowestTotal(java.util.List<BookedService> services) {
        if (services.stream().noneMatch(BookedService::reallyLower)) {
            return null;
        }
        return services.stream().mapToLong(s -> s.reallyLower() ? s.lowestBefore() : s.pricePaise).sum();
    }
}
