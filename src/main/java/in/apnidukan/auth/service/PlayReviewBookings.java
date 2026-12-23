package in.apnidukan.auth.service;

import in.apnidukan.common.context.ReviewAccounts;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * {@link ReviewAccounts}: the Play review account books only at salons whose owner is a test account, and those test
 * salons are seen and booked by test accounts only (Deepak 7).
 */
@Component
class PlayReviewBookings implements ReviewAccounts {

    private final PlayReviewNumber playReview;
    private final JdbcTemplate jdbc;
    /**
     * Deepak 7: whether each salon's owner is a test account, kept a minute (it changes once in a salon's life, if
     * ever), so a salon's page and free times read nothing more for it; a salon made a test salon is hidden within
     * the minute.
     */
    private final com.github.benmanes.caffeine.cache.Cache<UUID, Boolean> testSalons =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(50_000)
                    .expireAfterWrite(java.time.Duration.ofMinutes(1)).build();

    PlayReviewBookings(PlayReviewNumber playReview, JdbcTemplate jdbc) {
        this.playReview = playReview;
        this.jdbc = jdbc;
    }

    @Override
    public boolean mayBookAt(UUID customerId, UUID salonId) {
        if (!playReview.on()) {
            return true;   // off (the usual case): nothing read
        }
        List<String> phone = jdbc.queryForList("SELECT phone FROM users WHERE id = ?", String.class, customerId);
        if (phone.isEmpty() || !playReview.isReviewPhone(phone.get(0))) {
            return true;
        }
        Boolean testOwner = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM shop_members o "
                + "JOIN users ou ON ou.id = o.user_id WHERE o.shop_id = ? AND o.role = 'OWNER' AND ou.test_account)",
                Boolean.class, salonId);
        return Boolean.TRUE.equals(testOwner);
    }

    @Override
    public boolean seesTestSalons(UUID customerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE id = ? "
                + "AND test_account)", Boolean.class, customerId));
    }

    /**
     * The salon's owner is a test account (from memory, a minute at most) and the customer isn't (read only for a
     * test salon).
     */
    @Override
    public boolean hiddenFrom(UUID customerId, UUID salonId) {
        Boolean test = testSalons.get(salonId, id -> Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS "
                + "(SELECT 1 FROM shop_members o JOIN users ou ON ou.id = o.user_id WHERE o.shop_id = ? "
                + "AND o.role = 'OWNER' AND ou.test_account)", Boolean.class, id)));
        return Boolean.TRUE.equals(test) && !seesTestSalons(customerId);
    }

    @Override
    public Set<UUID> hiddenAmong(UUID customerId, Collection<UUID> salonIds) {
        if (salonIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.query("SELECT o.shop_id FROM shop_members o JOIN users ou ON ou.id = o.user_id "
                + "WHERE o.shop_id = ANY (?) AND o.role = 'OWNER' AND ou.test_account AND NOT EXISTS (SELECT 1 "
                + "FROM users c WHERE c.id = ? AND c.test_account)", ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid", salonIds.toArray()));
                    ps.setObject(2, customerId);
                }, (rs, i) -> rs.getObject(1, UUID.class)));
    }
}
