package in.apnidukan.leads.service;

import in.apnidukan.common.context.CityAreas;
import in.apnidukan.leads.repo.PincodeDirectory;
import in.apnidukan.leads.repo.PincodeDirectory.Pin;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * {@link CityAreas} from the pincode directory: the nearest pincode to the point says the district, and its district the
 * city (Hyderabad is the districts Hyderabad, Medchal Malkajgiri, Ranga Reddy and Sangareddy). India Post's doubtful
 * positions (some are 50 km off) are never used to place a point. One pass over about 19,300 pincodes in memory.
 */
@Service
public class PincodeCityAreas implements CityAreas {

    /** Further than this from every pincode: no city is guessed. */
    static final double NEAR_METRES = 50_000;
    private static final double METRES_PER_DEGREE = 111_195;

    private final PincodeDirectory directory;

    public PincodeCityAreas(PincodeDirectory directory) {
        this.directory = directory;
    }

    @Override
    public Optional<Area> around(double latitude, double longitude) {
        return nearest(latitude, longitude).flatMap(directory::placeOf)
                .map(place -> new Area(place.name(), place.pins().stream().map(Pin::pincode).toList()));
    }

    @Override
    public Optional<City> cityOf(double latitude, double longitude) {
        return nearest(latitude, longitude).flatMap(pin -> directory.listCity(pin.pincode())
                .flatMap(id -> directory.placeOf(pin).map(place -> new City(id, place.name()))));
    }

    private Optional<Pin> nearest(double latitude, double longitude) {
        // Flat-earth distances: exact enough to find the nearest within 50 km
        double perLongitude = METRES_PER_DEGREE * Math.cos(Math.toRadians(latitude));
        Pin nearest = null;
        double best = NEAR_METRES * NEAR_METRES;
        for (Pin p : directory.pins()) {
            if (p.latitude() == null || p.longitude() == null || p.doubtful()) {
                continue;
            }
            double north = (p.latitude() - latitude) * METRES_PER_DEGREE;
            double east = (p.longitude() - longitude) * perLongitude;
            double squared = north * north + east * east;
            if (squared < best) {
                best = squared;
                nearest = p;
            }
        }
        return Optional.ofNullable(nearest);
    }
}
