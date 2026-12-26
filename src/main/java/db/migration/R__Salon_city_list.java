package db.migration;

import in.apnidukan.leads.repo.PincodeDirectory;
import in.apnidukan.leads.repo.PincodeDirectory.Pin;
import in.apnidukan.leads.repo.PincodeDirectory.Place;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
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
 * <p>A repeatable migration that Flyway runs after {@link R__India_places} (they go by name), and again whenever that data or
 * {@link #ROUND} changes. The cities are PincodeDirectory's own, so the list and the apps' "salons in Hyderabad" can't differ.
 *
 * <p>Not in one transaction: {@value #BATCH} salons at a time, each batch its own, so it holds no salon for long and never runs
 * out of locks. The triggers (V300) are on already, so a change meanwhile is never missed; stopped halfway, it runs again from the
 * start, which changes nothing that is right.
 */
public class R__Salon_city_list extends BaseJavaMigration {

    /** One more when every salon's row must be made anew, because a function that makes it changed. */
    static final int ROUND = 1;
    private static final int BATCH = 500;

    @Override
    public Integer getChecksum() {
        return 31 * new R__India_places().getChecksum() + ROUND;
    }

    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws SQLException {
        Connection db = context.getConnection();
        // As R__India_places: a database taken only part of the way (MigrationUpgradeIntegrationTest) has nothing to fill yet
        if (!exists(db, "salon_list") || !exists(db, "city_pincodes")) {
            LoggerFactory.getLogger(R__Salon_city_list.class).warn("salon_list/city_pincodes missing: not filled");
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
