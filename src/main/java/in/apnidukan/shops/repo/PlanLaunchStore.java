package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The one-time notice about the three plans (V230): which salons are still to be told, and the mark that one was.
 * Salons told: plan_launch_notices (one row each, primary key). Salons to tell: live salons (approved, with a
 * subscription row whose free trial is in effect) created before the release (release_marks 'plans-launch'), and only
 * once subscription_enforcement has its row: the first server with payments set up has counted every trial from then
 * (SubscriptionService.beginEnforcement), so "at least 30 days from {day}" is true. A server without payments set up
 * never writes that row, so it never sends the notice. A row from before the release (an old switch-on) moved no
 * trial in this release, so it doesn't count either.
 */
@Repository
public class PlanLaunchStore {

    static final String MARK = "plans-launch";

    private final JdbcTemplate jdbc;

    public PlanLaunchStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Up to {@code limit} salons still to be told, in id order (by the shops' primary key; few rows ever): only those
     * whose free trial is in effect at {@code now} (trial_ends_at after it, whatever was paid: PlanRules), as the
     * notice promises Pro (Neha's 1a).
     */
    public List<UUID> due(Instant now, int limit) {
        return jdbc.queryForList("""
                        SELECT s.id FROM shops s
                        JOIN release_marks r ON r.name = ?
                        JOIN salon_subscriptions ss ON ss.shop_id = s.id
                        JOIN subscription_enforcement e ON e.id = 1 AND e.started_at >= r.at
                        WHERE s.type = 'SALON' AND s.status = 'APPROVED' AND s.created_at < r.at
                          AND ss.trial_ends_at > ?
                          AND NOT EXISTS (SELECT 1 FROM plan_launch_notices n WHERE n.shop_id = s.id)
                        ORDER BY s.id LIMIT ?""", UUID.class, MARK, Timestamp.from(now), limit);
    }

    /** Marks the salon told; false if it already was (another server, a retry): then nothing is sent. */
    public boolean markSent(UUID shopId, Instant now) {
        return jdbc.update("INSERT INTO plan_launch_notices (shop_id, sent_at) VALUES (?, ?) "
                + "ON CONFLICT (shop_id) DO NOTHING", shopId, Timestamp.from(now)) == 1;
    }
}
