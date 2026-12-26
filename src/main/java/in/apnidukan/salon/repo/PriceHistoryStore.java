package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.LowestPrice.Span;
import in.apnidukan.salon.domain.PriceGroupRule.Priced;
import in.apnidukan.salon.domain.PriceGroupRule.Stood;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What a salon's services cost over time, for {@link in.apnidukan.salon.domain.LowestPrice}: read from the history
 * tables (Hibernate Envers), which get a row each time a service or a salon is saved and never lose one.
 */
@Repository
public class PriceHistoryStore {

    /**
     * A row's moment is the app's clock when it was saved (updated_at), the clock offers are stamped with too. The
     * salon's services are found through ix_salon_services_shop (none is ever deleted), their rows by primary key.
     */
    private static final String SPANS = """
            SELECT a.id, a.name, COALESCE(a.price_paise, 0) AS price_paise,
                COALESCE(a.price_is_from, false) AS price_is_from,
                COALESCE(a.active AND a.revtype <> 2 AND a.price_paise IS NOT NULL, false) AS active,
                COALESCE(a.updated_at, to_timestamp(r.revtstmp / 1000.0)) AS from_at,
                lead(COALESCE(a.updated_at, to_timestamp(r.revtstmp / 1000.0)))
                    OVER (PARTITION BY a.id ORDER BY a.rev) AS until_at
            FROM salon_services s
            JOIN salon_services_aud a ON a.id = s.id
            JOIN revinfo r ON r.rev = a.rev
            WHERE s.shop_id = ?""";

    /** As SPANS, with each service's time (a massage counts by it). */
    private static final String STOOD = """
            SELECT a.id, a.name, COALESCE(a.price_paise, 0) AS price_paise,
                COALESCE(a.price_is_from, false) AS price_is_from, COALESCE(a.duration_min, 0) AS duration_min,
                COALESCE(a.active AND a.revtype <> 2 AND a.price_paise IS NOT NULL, false) AS active,
                COALESCE(a.updated_at, to_timestamp(r.revtstmp / 1000.0)) AS from_at,
                lead(COALESCE(a.updated_at, to_timestamp(r.revtstmp / 1000.0)))
                    OVER (PARTITION BY a.id ORDER BY a.rev) AS until_at
            FROM salon_services s
            JOIN salon_services_aud a ON a.id = s.id
            JOIN revinfo r ON r.rev = a.rev
            WHERE s.shop_id = ?""";

    private static final String LIVE_SINCE = """
            SELECT min(COALESCE(a.updated_at, to_timestamp(r.revtstmp / 1000.0))) AS at
            FROM shops_aud a JOIN revinfo r ON r.rev = a.rev
            WHERE a.id = ? AND a.status = 'APPROVED'""";

    private final JdbcTemplate jdbc;

    public PriceHistoryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Every price of every service the salon ever had, switched-off times included. */
    public List<Span> spans(UUID shopId) {
        return jdbc.query(SPANS, (rs, i) -> new Span(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getLong("price_paise"), rs.getBoolean("price_is_from"), rs.getBoolean("active"),
                instant(rs, "from_at"), instant(rs, "until_at")), shopId);
    }

    /** The same prices, for the price group (PriceGroupRule.stoodSince). */
    public List<Stood> stood(UUID shopId) {
        return jdbc.query(STOOD, (rs, i) -> new Stood(new Priced(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getLong("price_paise"), rs.getBoolean("price_is_from"), rs.getInt("duration_min")), rs.getBoolean("active"),
                instant(rs, "from_at"), instant(rs, "until_at")), shopId);
    }

    /** When the salon was first live. */
    public Optional<Instant> liveSince(UUID shopId) {
        return Optional.ofNullable(jdbc.queryForObject(LIVE_SINCE, (rs, i) -> instant(rs, "at"), shopId));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
