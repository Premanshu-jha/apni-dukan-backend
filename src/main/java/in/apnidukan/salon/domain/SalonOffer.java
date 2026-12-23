package in.apnidukan.salon.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * A discount the salon's owner set (salon_offers, V37): percentOff off the services it covers, for bookings that
 * start on a day from startsOn to endsOn (India dates, both included) and, when fromMin/toMin are set, at a time
 * from fromMin until toMin that day. Ended early (endedAt): no new booking gets it.
 *
 * What each service costs in it is fixed in rupees when it is published ({@link OfferPrice}): a list price changed
 * later doesn't move it, and a service added later isn't in it, "all services" or not. Where the list price has since
 * fallen to the offer price or below, the list price is charged.
 * @param serviceIds    the services it covers; empty when allServices
 * @param prices        each service's fixed prices; empty only for an offer from before V282 whose prices
 *                      OfferPricesJob hasn't fixed yet (then: percentOff off the list price of the moment)
 * @param pricesFixedAt when they were fixed: published at, or later for an offer from before V282; null with no prices
 */
public record SalonOffer(UUID id, UUID shopId, int percentOff, boolean allServices, Set<UUID> serviceIds,
                         LocalDate startsOn, LocalDate endsOn, Integer fromMin, Integer toMin, Instant endedAt,
                         int notified, Instant createdAt, Map<UUID, OfferPrice> prices, Instant pricesFixedAt) {

    public static final int MIN_PERCENT = 5;
    public static final int MAX_PERCENT = 50;

    public SalonOffer {
        serviceIds = Set.copyOf(serviceIds);
        prices = Map.copyOf(prices);
    }

    /** An offer whose prices aren't fixed (yet). */
    public SalonOffer(UUID id, UUID shopId, int percentOff, boolean allServices, Set<UUID> serviceIds,
                      LocalDate startsOn, LocalDate endsOn, Integer fromMin, Integer toMin, Instant endedAt,
                      int notified, Instant createdAt) {
        this(id, shopId, percentOff, allServices, serviceIds, startsOn, endsOn, fromMin, toMin, endedAt, notified,
                createdAt, Map.of(), null);
    }

    public boolean ended() {
        return endedAt != null;
    }

    /** When it stopped (or will stop) being offered: ended early, or the end of its last day. */
    public Instant closedAt() {
        Instant over = Availability.dayStart(endsOn.plusDays(1));
        return endedAt != null && endedAt.isBefore(over) ? endedAt : over;
    }

    public boolean covers(UUID serviceId) {
        return prices.isEmpty() ? allServices || serviceIds.contains(serviceId) : prices.containsKey(serviceId);
    }

    /** A booking starting at this moment gets it (for the services it covers): not ended, inside its days and hours. */
    public boolean appliesAt(Instant start) {
        if (ended()) {
            return false;
        }
        ZonedDateTime t = start.atZone(SalonTime.ZONE);
        LocalDate date = t.toLocalDate();
        if (date.isBefore(startsOn) || date.isAfter(endsOn)) {
            return false;
        }
        int minute = t.getHour() * 60 + t.getMinute();
        return fromMin == null || (minute >= fromMin && minute < toMin);
    }

    /**
     * The offer price of a list price: percentOff off, rounded down to the rupee (so "20% off" is never 19.8%), never
     * below one rupee, nor above the list price.
     */
    public static long priceOf(long listPaise, int percentOff) {
        return rupees(listPaise, percentOff, 0);
    }

    /** As priceOf, to the nearest rupee (half a rupee up): offers whose prices aren't fixed, and loyalty rewards. */
    public static long nearestPriceOf(long listPaise, int percentOff) {
        return rupees(listPaise, percentOff, 5_000);
    }

    private static long rupees(long listPaise, int percentOff, int add) {
        if (listPaise <= 0) {
            return listPaise;
        }
        long rupees = (listPaise * (100 - percentOff) + add) / 10_000;   // paise × (100 − p) / 100, then to rupees
        return Math.min(listPaise, Math.max(1, rupees) * 100);   // a price under ₹1 stays as it is
    }

    /**
     * This service at its price in the offer, whatever the day; null when the offer doesn't cover it, or its list price
     * is no higher (then the list price is what it costs).
     */
    public BookedService priced(BookedService s) {
        BookedService line = covers(s.serviceId()) ? line(s) : null;
        return line == null || line.pricePaise() == s.pricePaise() ? null : line;
    }

    /** A service this offer covers, at what it costs in it: the offer price, or its list price where that is lower. */
    public BookedService line(BookedService s) {
        OfferPrice fixed = prices.get(s.serviceId());
        long paise = fixed == null ? nearestPriceOf(s.pricePaise(), percentOff) : fixed.offerPaise();
        return s.withOffer(id, Math.min(paise, s.pricePaise()), fixed);
    }

    /**
     * The percent customers may be told ("20% off"): only when every one of these services (those customers can book,
     * at their list prices now) that it covers is really at least that much lower; else null. A free service has nothing
     * to take off, so it doesn't count.
     */
    public Integer percentShown(Collection<BookedService> services) {
        List<BookedService> its = services.stream().filter(s -> covers(s.serviceId()) && s.pricePaise() > 0).toList();
        return !its.isEmpty() && its.stream().allMatch(s -> line(s).lowerBy(percentOff)) ? percentOff : null;
    }

    /** Some of these services are really lower in it. */
    public boolean lowers(Collection<BookedService> services) {
        return services.stream().anyMatch(s -> covers(s.serviceId()) && line(s).reallyLower());
    }

    /** Its services as they were when their prices were fixed (an ended offer is shown as it was). */
    public List<BookedService> asPublished() {
        return prices.values().stream().map(p -> new BookedService(p.serviceId(), "", 0, p.listPaise(), p.from()))
                .toList();
    }

    /** The same offer, told to this many customers. */
    public SalonOffer told(int customers) {
        return new SalonOffer(id, shopId, percentOff, allServices, serviceIds, startsOn, endsOn, fromMin, toMin,
                endedAt, customers, createdAt, prices, pricesFixedAt);
    }

    /** Whether the two run at the same time for some service: their days, their hours and their services meet. */
    public boolean overlaps(LocalDate starts, LocalDate ends, Integer from, Integer to, boolean all,
                            Collection<UUID> services) {
        if (ended() || ends.isBefore(startsOn) || starts.isAfter(endsOn)) {
            return false;
        }
        int aFrom = fromMin == null ? 0 : fromMin;
        int aTo = toMin == null ? SalonTime.END_OF_DAY : toMin;
        int bFrom = from == null ? 0 : from;
        int bTo = to == null ? SalonTime.END_OF_DAY : to;
        if (aFrom >= bTo || bFrom >= aTo) {
            return false;
        }
        return all || services.stream().anyMatch(this::covers);
    }

    /**
     * These services priced for a booking starting at {@code start}: each covered by one of these offers gets the
     * offer price (the lowest if, against the rules, more than one applies); the rest keep their price.
     */
    public static List<BookedService> price(List<BookedService> chosen, Collection<SalonOffer> offers, Instant start) {
        List<SalonOffer> live = offers.stream().filter(o -> o.appliesAt(start)).toList();
        if (live.isEmpty()) {
            return chosen;
        }
        return chosen.stream().map(s -> {
            BookedService best = best(s, live);
            return best == null ? s : best;
        }).toList();
    }

    /** This service at the lowest of its prices in these offers, whatever their days; null when none lowers it. */
    public static BookedService best(BookedService s, Collection<SalonOffer> offers) {
        return offers.stream().map(o -> o.priced(s)).filter(Objects::nonNull)
                .min(Comparator.comparingLong(BookedService::pricePaise)).orElse(null);
    }
}
