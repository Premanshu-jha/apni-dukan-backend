package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** The 30 more free days a super admin gave (salon_free_days, V331): one row a salon. */
@Repository
public class FreeDaysStore {

    /** @param overrideReason why although Clozest had brought new customers; null: it had brought none */
    public record Given(Instant at, UUID by, String reason, String overrideReason, int newCustomers, Instant trialBefore, Instant until) {
    }

    private final JdbcTemplate jdbc;

    public FreeDaysStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Given> of(UUID shopId) {
        return jdbc.query("SELECT * FROM salon_free_days WHERE shop_id = ?", (rs, i) -> new Given(rs.getTimestamp("given_at").toInstant(),
                rs.getObject("given_by", UUID.class), rs.getString("reason"), rs.getString("override_reason"), rs.getInt("new_customers"),
                rs.getTimestamp("trial_before").toInstant(), rs.getTimestamp("trial_until").toInstant()), shopId).stream().findFirst();
    }

    /** False: given already. */
    public boolean save(UUID shopId, Given g) {
        return jdbc.update("INSERT INTO salon_free_days (shop_id, given_at, given_by, reason, override_reason, new_customers, trial_before, "
                + "trial_until) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (shop_id) DO NOTHING", shopId, Timestamp.from(g.at()), g.by(),
                g.reason(), g.overrideReason(), g.newCustomers(), Timestamp.from(g.trialBefore()), Timestamp.from(g.until())) == 1;
    }
}
