package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** What the salon-offer endpoints return. Dates are India dates; times "HH:mm" in India time. */
public final class SalonOfferResponses {

    private SalonOfferResponses() {
    }

    /** How far back a lowest price looks: the 30 days before the offer, or all the time before it of a service
     * never on offer before those 30 days began. */
    public enum LowestPeriod { LAST_30_DAYS, BEFORE_OFFER }

    /**
     * A service's price in an offer, with what must be shown beside it: the lowest it was offered at in the 30 days
     * before the offer was published.
     * @param name               the service's name
     * @param offerId            the offer; null in the preview
     * @param priceIsFrom        "from" the offer price
     * @param lowestPricePaise   the lowest of the 30 days before the offer, always the same; null: it had no
     *                           earlier price (then lowestPeriod is null too)
     * @param lowestPriceIsFrom  "from" that lowest price
     * @param lower              the offer price is under that lowest, and the list price isn't (reallyLower): only then
     *                           is the lowest shown crossed out, with its line; otherwise the price is shown alone, with
     *                           nothing that says it is cheaper
     */
    public record OfferPriceView(UUID serviceId, String name, UUID offerId, long offerPricePaise, boolean priceIsFrom,
                                 Long lowestPricePaise, boolean lowestPriceIsFrom, LowestPeriod lowestPeriod,
                                 boolean lower) {

        /** A service priced under an offer; null when it isn't. */
        public static OfferPriceView of(BookedService s) {
            return s.offerId() == null ? null : line(s);
        }

        /** The same for the preview, whose offer has no id to show yet. */
        static OfferPriceView line(BookedService s) {
            LowestPeriod period = s.lowestBefore() == null ? null
                    : s.offerPrice().full30Days() ? LowestPeriod.LAST_30_DAYS : LowestPeriod.BEFORE_OFFER;
            return new OfferPriceView(s.serviceId(), s.name(), s.offerId(), s.pricePaise(), s.priceIsFrom(),
                    s.lowestBefore(), s.lowestBeforeIsFrom(), period, s.reallyLower());
        }
    }

    /**
     * An offer as customers see it.
     * @param percentOff   what the owner typed; customers are told percentShown
     * @param serviceIds   the services it covers; empty when allServices
     * @param from         each day from this time; null: all day (then until is null too)
     * @param percentShown the percent that may be said ("20% off"): only while every service in it that customers can
     *                     book costs at least that much less than its own lowest; else null
     * @param lower        some service in it is really lower
     * @param prices       each service's price in it
     */
    public record OfferView(UUID id, int percentOff, boolean allServices, List<UUID> serviceIds, LocalDate startsOn,
                            LocalDate endsOn, String from, String until, Integer percentShown, boolean lower,
                            List<OfferPriceView> prices) {

        public OfferView {
            serviceIds = List.copyOf(serviceIds);
            prices = List.copyOf(prices);
        }

        /**
         * As the salon sees it.
         * @param active   its services now, in its order: those it makes cheaper are the prices
         * @param bookable those customers can book: percentShown and lower are what customers are told
         */
        public static OfferView ofSalon(SalonOffer o, List<BookedService> active, List<BookedService> bookable) {
            return of(o, o.allServices(), o.serviceIds().stream().sorted().toList(), active, bookable);
        }

        /**
         * An ended one, at its prices when it was published, which aren't listed any more (a long list stays light).
         * @param bookable as for a running one: percentShown and lower count only the services customers can book
         */
        public static OfferView ended(SalonOffer o, List<BookedService> bookable) {
            Set<UUID> ids = bookable.stream().map(BookedService::serviceId).collect(Collectors.toSet());
            return of(o, o.allServices(), o.serviceIds().stream().sorted().toList(), List.of(),
                    o.asPublished().stream().filter(s -> ids.contains(s.serviceId())).toList());
        }

        /**
         * As customers see it: only the services they can book, at what they cost now (one whose list price has fallen
         * to the offer price is left out of the prices). "All services" only while it covers all of those: one added
         * after the offer was published isn't in it.
         */
        public static OfferView of(SalonOffer o, List<BookedService> bookable) {
            boolean all = o.allServices() && bookable.stream().allMatch(s -> o.covers(s.serviceId()));
            return of(o, all, all ? List.of() : !o.allServices() ? o.serviceIds().stream().sorted().toList()
                    : bookable.stream().map(BookedService::serviceId).filter(o::covers).toList(), bookable, bookable);
        }

        private static OfferView of(SalonOffer o, boolean all, List<UUID> services, List<BookedService> shown,
                                    List<BookedService> bookable) {
            return new OfferView(o.id(), o.percentOff(), all, services, o.startsOn(), o.endsOn(),
                    o.fromMin() == null ? null : SalonTime.format(o.fromMin()),
                    o.toMin() == null ? null : SalonTime.format(o.toMin()), o.percentShown(bookable),
                    o.lowers(bookable), shown.stream().map(o::priced).filter(Objects::nonNull).map(OfferPriceView::of)
                    .toList());
        }
    }

    /** RUNNING: inside its dates now; UPCOMING: starts later; ENDED: past its last day, or ended early. */
    public enum OfferState { RUNNING, UPCOMING, ENDED }

    /**
     * An offer in the owner's list.
     * @param endedAt   set when the owner ended it early
     * @param notified  how many customers the message went to when it was published
     * @param bookings  bookings made with it (not cancelled)
     */
    public record OwnerOffer(OfferView offer, OfferState state, Instant createdAt, Instant endedAt, int notified,
                             int bookings) {
    }

    /** An offer running or to come, as anyone in the salon sees it (a barber can tell a customer). */
    public record TeamOffer(OfferView offer, OfferState state) {
    }

    /**
     * A service with its price and its offer price (the owner's preview).
     * @param lowestOn the last day its lowest price was in force before now ("You already had these prices on 15
     *                 December"); null when it had no earlier price
     * @param bookable somebody at the salon does it; false: customers don't see it, and the message leaves it out
     */
    public record PricedService(UUID serviceId, String name, long pricePaise, long offerPricePaise,
                                boolean priceIsFrom, OfferPriceView offerPrice, LocalDate lowestOn,
                                boolean bookable) {

        /** @param line the service at what it costs in the offer (SalonOffer.line) */
        public static PricedService of(BookedService line, LocalDate lowestOn, boolean bookable) {
            return new PricedService(line.serviceId(), line.name(), line.listPricePaise(), line.pricePaise(),
                    line.priceIsFrom(), OfferPriceView.line(line.withoutOfferId()), lowestOn, bookable);
        }
    }

    /**
     * What publishing this offer would do.
     * @param services      the services it covers, with both prices
     * @param customers     how many past customers the message would go to now; 0 when nothing in it is really lower
     *                      (then no message goes)
     * @param percentShown  as in OfferView
     * @param lowerServices how many of the services customers can book are really lower
     */
    public record OfferPreview(List<PricedService> services, int customers, Integer percentShown,
                               int lowerServices) {

        public OfferPreview {
            services = List.copyOf(services);
        }
    }
}
