package db.fill;

import in.apnidukan.leads.repo.PincodeDirectory;
import in.apnidukan.leads.repo.PincodeDirectory.Pin;
import in.apnidukan.leads.repo.PincodeDirectory.Place;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Says which city each pincode is in (list_cities, city_pincodes, V298) and makes every live salon's row of salon_list (V299).
 *
 * <p>A part of the repeatable migration R__India_places: it runs after that data is loaded, and again whenever that data or
 * {@link #ROUND} changes. Not a repeatable migration of its own: Flyway refuses a database on which one ran that the program doesn't
 * know, so an older version (a revert on main) could neither migrate nor start; R__India_places every version since V96 knows. V298
 * and V299 still call this R__Salon_city_list. The cities are PincodeDirectory's own, so the list and the apps' "salons in Hyderabad" can't differ.
 *
 * <p>Not in one transaction: {@value #BATCH} salons at a time, each batch its own, so it holds no salon for long and never runs
 * out of locks. The triggers (V300) are on already, so a change meanwhile is never missed; stopped halfway, it runs again from the
 * start, which changes nothing that is right.
 */
public final class SalonCityList {

    /** One more when every salon's row must be made anew, because a function that makes it changed. */
    public static final int ROUND = 1;
    private static final int BATCH = 500;

    private SalonCityList() {
    }

    /** The caller's connection, on which nothing is open; each batch is committed. */
    public static void fill(Connection db) throws SQLException {
        // As R__India_places: a database taken only part of the way (MigrationUpgradeIntegrationTest) has nothing to fill yet
        if (!exists(db, "salon_list") || !exists(db, "city_pincodes")) {
            LoggerFactory.getLogger(SalonCityList.class).warn("salon_list/city_pincodes missing: not filled");
            return;
        }
        boolean auto = db.getAutoCommit();
        db.setAutoCommit(false);
        try {
            cities(db);
            db.commit();
            UUID after = new UUID(0, 0);
            while (after != null) {
                after = fill(db, after);
                db.commit();
            }
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(auto);
        }
    }

    private static UUID fill(Connection db, UUID after) throws SQLException {
        try (PreparedStatement next = db.prepareStatement("SELECT salon_list_fill(?, ?)")) {
            next.setObject(1, after);
            next.setInt(2, BATCH);
            try (var rs = next.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static void cities(Connection db) throws SQLException {
        // Not closed: Flyway goes on with the connection
        PincodeDirectory directory = new PincodeDirectory(new JdbcTemplate(new SingleConnectionDataSource(db, true)));
        Map<String, Integer> ids = new HashMap<>();
        try (PreparedStatement city = db.prepareStatement("INSERT INTO list_cities (kind, name, state) VALUES (?, ?, ?) "
                + "ON CONFLICT (kind, name, state) DO UPDATE SET name = EXCLUDED.name RETURNING id");
             PreparedStatement pincode = db.prepareStatement("INSERT INTO city_pincodes (pincode, city_id, location) VALUES (?, ?, "
                     + "ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography) ON CONFLICT (pincode) DO UPDATE SET "
                     + "city_id = EXCLUDED.city_id, location = EXCLUDED.location")) {
            int n = 0;
            for (Pin pin : directory.pins()) {
                Place place = directory.placeOf(pin).orElseThrow(() ->
                        new IllegalStateException("Pincode " + pin.pincode() + " has no city or district"));
                String key = place.kind() + "|" + place.name() + "|" + place.state();
                Integer id = ids.get(key);
                if (id == null) {
                    city.setString(1, place.kind().name());
                    city.setString(2, place.name());
                    city.setString(3, place.state());
                    try (var rs = city.executeQuery()) {
                        rs.next();
                        id = rs.getInt(1);
                    }
                    ids.put(key, id);
                }
                // A doubtful point places nobody (PincodeCityAreas); ST_MakePoint of nothing is nothing
                boolean placed = pin.latitude() != null && pin.longitude() != null && !pin.doubtful();
                pincode.setString(1, pin.pincode());
                pincode.setInt(2, id);
                pincode.setObject(3, placed ? pin.longitude() : null, java.sql.Types.DOUBLE);
                pincode.setObject(4, placed ? pin.latitude() : null, java.sql.Types.DOUBLE);
                pincode.addBatch();
                if (++n % 1000 == 0) {
                    pincode.executeBatch();
                }
            }
            pincode.executeBatch();
        }
        try (Statement st = db.createStatement()) {
            st.execute("DELETE FROM city_pincodes c WHERE NOT EXISTS (SELECT 1 FROM india_pincodes p WHERE p.pincode = c.pincode)");
        }
    }

    private static boolean exists(Connection db, String table) throws SQLException {
        try (PreparedStatement st = db.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            st.setString(1, "public." + table);
            try (var rs = st.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }
}
