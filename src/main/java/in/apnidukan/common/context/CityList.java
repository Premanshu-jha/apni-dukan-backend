package in.apnidukan.common.context;

import in.apnidukan.common.context.ShopDirectory.Cursor;
import in.apnidukan.common.context.ShopDirectory.Search;
import in.apnidukan.common.context.ShopDirectory.ShopCard;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Every live salon of a city, nearest first, for GET /salons/list. Read from salon_list (V299), one short row for each salon,
 * which the database walks outward from the customer, so a page costs the same in a large city as in a small one. Implemented by
 * the shops module.
 */
public interface CityList {

    /** Salons this near are listed across the city's border too, in metres. */
    int ACROSS_THE_BORDER = 2_000;

    /** The salons asked for that come after {@code after} (null: from the start), at most {@code limit}. One statement. */
    List<Listed> page(Ask ask, Cursor after, int limit);

    /** The groups of all salons asked for: one entry for each, also for "no group". One statement. */
    List<Match> matches(Ask ask);

    /** How many salons are asked for, counted up to {@code most}. */
    int count(Ask ask, int most);

    /** What there is in a city, without its neighbours. */
    CityFacts facts(int cityId, boolean withTestSalons, int most);

    /** The approved brand of each of these live salons that has one. One statement. */
    Map<UUID, BrandTag> brands(Collection<UUID> shopIds);

    /**
     * @param cityId         null: the whole country, for a customer whose city isn't known or has no salon
     * @param group          only salons of this group; null: all
     * @param categories     only these kinds; empty: all
     * @param womenStaff     only salons that said a woman can serve you
     * @param search         only salons whose name or a bookable service matches, by the same rules as ShopDirectory.nearby;
     *                       null: all
     * @param withTestSalons also salons whose owner is a test account (only for test accounts)
     */
    record Ask(Integer cityId, double latitude, double longitude, PriceGroup group, Set<SalonCategory> categories,
               boolean womenStaff, Search search, boolean withTestSalons) {

        public Ask {
            categories = Set.copyOf(categories);
        }

        public Ask ofGroup(PriceGroup g) {
            return new Ask(cityId, latitude, longitude, g, categories, womenStaff, search, withTestSalons);
        }

        public Ask unfiltered() {
            return new Ask(cityId, latitude, longitude, group, Set.of(), false, search, withTestSalons);
        }

        public Ask everywhere() {
            return new Ask(null, latitude, longitude, group, categories, womenStaff, search, withTestSalons);
        }

        public boolean filtered() {
            return !categories.isEmpty() || womenStaff;
        }
    }

    /**
     * @param group  null: none
     * @param brand  a brand our team approved; null: none
     * @param byName its own name matches the search
     */
    record Listed(ShopCard card, PriceGroup group, BrandTag brand, boolean byName) {
    }

    /** @param branches the brand's live salons */
    record BrandTag(String name, int branches) {
    }

    /** @param byName one of them matches by its own name */
    record Match(PriceGroup group, boolean byName) {
    }

    /** @param total its salons, counted up to what was asked for; {@code groups} with at least one, in order */
    record CityFacts(int total, List<PriceGroup> groups) {
        public CityFacts {
            groups = List.copyOf(groups);
        }
    }
}
