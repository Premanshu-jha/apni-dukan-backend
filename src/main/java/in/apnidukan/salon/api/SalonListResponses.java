package in.apnidukan.salon.api;

import in.apnidukan.common.context.CityList.BrandTag;
import in.apnidukan.common.context.CityList.Listed;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.salon.api.BookingResponses.DayHours;
import in.apnidukan.salon.api.BookingResponses.LoadView;
import in.apnidukan.salon.api.BookingResponses.OfferBadge;
import in.apnidukan.salon.api.BookingResponses.PriceLine;
import in.apnidukan.salon.api.BookingResponses.RatingSummary;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.domain.MatchedBy;

import java.util.List;
import java.util.UUID;

/** GET /salons/list: every salon of the city, a page at a time. */
public final class SalonListResponses {

    private SalonListResponses() {
    }

    /** Which salons these are. */
    public enum Scope {
        CITY,
        /** The customer's city has no live salon: the nearest ones, wherever. */
        NEAREST_NO_SALON_IN_CITY,
        /** No city is known around the point: the nearest ones. */
        NEAREST_CITY_UNKNOWN
    }

    /**
     * @param next           send it as {@code cursor} for the next page, with the same point, words and filters; null: the end
     * @param city           the customer's city; null: not known
     * @param cityTotal      how many live salons the city has, exact below 10; null from 10 on, without a city, and after the
     *                       first page
     * @param tabs           the groups to show as tabs, in order; empty: show none; null after the first page
     * @param shownGroup     the group these salons are of; null: all of them. It may be another one than asked for: see foundIn
     * @param foundIn        where the search found them instead of in the tab asked for; null: nothing moved
     * @param matchedBy      what the search was taken for; null without one, and when nothing was found
     * @param filtersIgnored filters were on, and a search by name leaves them out
     * @param allCount       the tab asked for has none with these filters, or with stayInGroup none of what is searched: how many there are in all
     *                       (to 100); else null
     */
    public record SalonListPage(List<ListedSalon> salons, String next, String city, Scope scope, Integer cityTotal,
                                List<PriceGroup> tabs, PriceGroup shownGroup, FoundIn foundIn, MatchedBy matchedBy,
                                boolean filtersIgnored, Integer allCount) {
        public SalonListPage {
            salons = List.copyOf(salons);
            tabs = tabs == null ? null : List.copyOf(tabs);
        }
    }

    /** @param group null for {@code ALL} */
    public record FoundIn(Where where, PriceGroup group) {
        public enum Where { GROUP, ALL }
    }

    /**
     * A salon's card, as SalonSummary's fields of the same names.
     *
     * @param photoSmallUrl 640 px wide, the whole picture, about 40 KB; null: use photoUrl
     * @param prices        at most two, in the order to show them: for a search by service the one it found, then the most common
     *                      service for this kind of salon, then the next
     * @param offerFreeToday the offer runs today, and a time is still free inside its hours for something in it; false: none is;
     *                      null: no offer, or it doesn't run today
     * @param priceGroup    null: none
     * @param brand         a brand our team approved; null: none
     * @param knownFor      what the salon says it is known for: up to three of its services, in the owner's order
     */
    public record ListedSalon(UUID id, String name, String addressLine, String area, String city, double distanceKm,
                              double distanceMetres, String photoUrl, String photoSmallUrl, RatingSummary rating,
                              List<PriceLine> prices, int serviceCount, DayHours today, Boolean openNow,
                              boolean closedToday, OfferBadge offer, Boolean offerFreeToday, LoadView load, SalonCategory category,
                              PriceGroup priceGroup, BrandTag brand, List<KnownFor> knownFor) {

        public ListedSalon {
            prices = List.copyOf(prices);
            knownFor = List.copyOf(knownFor);
        }

        public static ListedSalon of(SalonSummary s, Listed listed, String photoSmallUrl, List<PriceLine> prices,
                                     Boolean offerFreeToday, List<KnownFor> knownFor) {
            return new ListedSalon(s.id(), s.name(), s.addressLine(), s.area(), s.city(), s.distanceKm(), s.distanceMetres(),
                    s.photoUrl(), photoSmallUrl, s.rating(), prices, s.serviceCount(), s.today(), s.openNow(),
                    s.closedToday(), s.offer(), offerFreeToday, s.load(), s.category(), listed.group(), listed.brand(), knownFor);
        }
    }

    /** @param icon a ServiceIcon's name; null: none */
    public record KnownFor(String name, String icon) {
    }
}
