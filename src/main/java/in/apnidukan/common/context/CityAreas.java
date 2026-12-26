package in.apnidukan.common.context;

import java.util.List;
import java.util.Optional;

/**
 * Which pincodes make up the city around a point, for the salon search by name. Implemented by the leads module, which
 * keeps India Post's pincodes and the cities' districts in memory.
 */
public interface CityAreas {

    /**
     * The city (else, where no city is listed, the district) that this point in India is in: by the
     * nearest pincode whose position is trusted. Empty when none is near enough to tell. Never reads the database for
     * a point: the directory is read once and kept.
     */
    Optional<Area> around(double latitude, double longitude);

    /**
     * The same city as the salon list knows it (list_cities, filled by R__Salon_city_list with the same rule). Empty also until
     * that ran.
     */
    Optional<City> cityOf(double latitude, double longitude);

    /** @param id list_cities.id, which salon_list.city_id says too */
    record City(int id, String name) {
    }

    /** A city (or district): its name as people say it, and its pincodes. */
    record Area(String name, List<String> pincodes) {
        public Area {
            pincodes = List.copyOf(pincodes);
        }
    }
}
