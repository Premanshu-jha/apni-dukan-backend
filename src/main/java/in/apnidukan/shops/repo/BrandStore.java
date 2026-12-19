package in.apnidukan.shops.repo;

import in.apnidukan.shops.domain.Brand;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Brands with several salons (brands, V263), made and linked by our team only. */
@Repository
public class BrandStore {

    private static final String BRAND = "SELECT b.id, b.name, (SELECT count(*) FROM shops s WHERE s.brand_id = b.id "
            + "AND s.status = 'APPROVED' AND s.level IN ('CITY_BRAND', 'BIG_BRAND')) AS branches FROM brands b ";

    private final JdbcTemplate jdbc;

    public BrandStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Brand> find(UUID id) {
        return id == null ? Optional.empty() : jdbc.query(BRAND + "WHERE b.id = ?", (rs, i) -> new Brand(
                rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("branches")), id).stream().findFirst();
    }

    /** Brands whose name holds these words, by name. There are few brands, all made by our team: read through. */
    public List<Brand> search(String words, int most) {
        return jdbc.query(BRAND + "WHERE strpos(b.name_key, ?) > 0 ORDER BY b.name_key LIMIT ?", (rs, i) -> new Brand(
                rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("branches")), key(words), most);
    }

    /** A new brand, or empty when one with this name is there (also made at the same moment). */
    public Optional<UUID> add(String name, UUID by, Instant now) {
        return jdbc.query("INSERT INTO brands (id, name, name_key, created_by, created_at) VALUES (?, ?, ?, ?, ?) "
                        + "ON CONFLICT (name_key) DO NOTHING RETURNING id", (rs, i) -> rs.getObject(1, UUID.class),
                UUID.randomUUID(), name, key(name), by, Timestamp.from(now)).stream().findFirst();
    }

    public Optional<UUID> byName(String name) {
        return jdbc.queryForList("SELECT id FROM brands WHERE name_key = ?", UUID.class, key(name)).stream().findFirst();
    }

    static String key(String name) {
        return name.strip().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
    }
}
