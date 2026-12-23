package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.PrivateTotal;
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
     * @param notified  for older apps, which print it: how many its message went to, or is going to now, rounded down
     *                  (PrivateTotal); 0 below 5 and while it is held for later
     * @param bookings  bookings made with it (not cancelled)
     * @param message   its message to past customers
     */
    public record OwnerOffer(OfferView offer, OfferState state, Instant createdAt, Instant endedAt, int notified,
                             int bookings, OfferMessageView message) {
    }

    /** NONE: no message goes, or went; WAITING: it goes at a time; SENT: it went, or is going. */
    public enum MessageState { NONE, WAITING, SENT }

    /**
     * An offer's message.
     * @param at        when it goes (WAITING; now: within a minute) or went (SENT); null for NONE
     * @param customers how many it is to go to, or went to (so far), rounded down, never a number below 5; null for
     *                  NONE and with {@code afterAnother}
     * @param afterAnother another offer of the salon has its message first: the same customers get that one
     */
    public record OfferMessageView(MessageState state, Instant at, Few customers, boolean afterAnother) {
        public static final OfferMessageView NONE = new OfferMessageView(MessageState.NONE, null, null, false);
    }

    /** Why publishing an offer sends no message; the first that holds. */
    public enum NoMessage {
        /** Nothing in it is really lower than in the last 30 days. */
        NOTHING_LOWER,
        /** No time is left in it at the next hour messages go (the next 9:00). */
        OVER_BEFORE,
        /** Nobody has come through the app yet. Not said when some have and none takes its offers. */
        NO_CUSTOMERS
    }

    /** A number told only from 5 on: 1 to 4 are "fewer than 5" (count null); 0 is said by of(), not by rounded(). */
    public record Few(Integer count, boolean fewerThan5) {
        public static Few of(int n) {
            return n > 0 && n < 5 ? new Few(null, true) : new Few(n, false);
        }

        /**
         * How many get or got an offer message: rounded down (PrivateTotal), and 0 is "fewer than 5" too. A 0 beside
         * somebody he knows came, or one less than yesterday, would tell the owner that this person stopped his
         * messages.
         */
        public static Few rounded(int n) {
            int step = PrivateTotal.step(n);
            return step == 0 ? new Few(null, true) : new Few(step, false);
        }

        /** The same for the plain number older apps print: 0 below 5. */
        public static int plain(int n) {
            return PrivateTotal.step(n);
        }
    }

    /**
     * What happens to the message if the offer is published now.
     * That nobody can get it now (all had one this week, or stopped) isn't told: it goes to "fewer than 5", as when a few
     * can. Any difference would show who stopped the salon's messages.
     * @param goes       a message goes; then {@code why} is null
     * @param now        at once (inside 9:00 to 20:35)
     * @param at         when; null when none goes
     * @param customers  to how many, as in OfferMessageView; null when none goes and with {@code afterAnother}
     * @param afterAnother as in OfferMessageView
     */
    public record MessagePlan(boolean goes, boolean now, Instant at, Few customers, boolean afterAnother,
                              NoMessage why) {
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
     * @param customers     for older apps, which print "goes now to N": rounded down, 0 below 5, and unless it goes now
     * @param percentShown  as in OfferView
     * @param lowerServices how many of the services customers can book are really lower
     * @param message       whether its message goes, when, and to how many
     */
    public record OfferPreview(List<PricedService> services, int customers, Integer percentShown,
                               int lowerServices, MessagePlan message) {

        public OfferPreview {
            services = List.copyOf(services);
        }
    }
}
