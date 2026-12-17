package in.apnidukan.auth.service;

import in.apnidukan.common.context.ReviewAccounts;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** {@link ReviewAccounts}: the Play review account books only at salons whose owner is a test account. */
@Component
class PlayReviewBookings implements ReviewAccounts {

    private final PlayReviewNumber playReview;
    private final JdbcTemplate jdbc;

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
}
