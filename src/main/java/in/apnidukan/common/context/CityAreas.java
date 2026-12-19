package in.apnidukan.common.context;

import java.util.List;

/**
 * Which pincodes make up the city around a point, for the salon search by name. Implemented by the leads module, which
 * keeps India Post's pincodes and the cities' districts in memory.
 */
public interface CityAreas {

    /**
     * The pincodes of the city (else, where no city is listed, the district) that this point in India is in: by the
     * nearest pincode whose position is trusted. Empty when none is near enough to tell. Never reads the database for
     * a point: the directory is read once and kept.
     */
    List<String> pincodesAround(double latitude, double longitude);
}
