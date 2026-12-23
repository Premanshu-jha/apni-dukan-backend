package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.RegistrationKind;
import in.apnidukan.salon.domain.SalonRegistration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * The salon_registrations table (V286): at most one answer per salon. Only one its present owner gave is ever read: an
 * older server that hands a salon over (after a rollback) leaves the old owner's answer behind, and a GST number can hold
 * his PAN.
 */
@Repository
public class SalonRegistrationStore {

    private static final String BY_ITS_OWNER = "EXISTS (SELECT 1 FROM shop_members m WHERE m.shop_id = r.shop_id "
            + "AND m.user_id = r.answered_by AND m.role = 'OWNER')";

    private final JdbcTemplate jdbc;

    public SalonRegistrationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SalonRegistration> find(UUID shopId) {
        return jdbc.query("SELECT kind, number, answered_at, ask_again_at FROM salon_registrations r WHERE shop_id = ? "
                        + "AND " + BY_ITS_OWNER,
                (rs, i) -> read(rs), shopId).stream().findFirst();
    }

    /** The new answer in place of the old one, all of it. */
    public void save(UUID shopId, SalonRegistration r, UUID by) {
        jdbc.update("INSERT INTO salon_registrations (shop_id, kind, number, answered_by, answered_at, ask_again_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (shop_id) DO UPDATE SET kind = EXCLUDED.kind, "
                        + "number = EXCLUDED.number, answered_by = EXCLUDED.answered_by, "
                        + "answered_at = EXCLUDED.answered_at, ask_again_at = EXCLUDED.ask_again_at",
                shopId, r.kind().name(), r.number(), by, AppointmentStore.at(r.answeredAt()),
                r.askAgainAt() == null ? null : AppointmentStore.at(r.askAgainAt()));
    }

    /** Whether the owner of this salon is asked now: it is live, and he hasn't answered or wasn't sure 30 days ago. */
    public boolean waiting(UUID shopId, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM shops s LEFT JOIN "
                + "salon_registrations r ON r.shop_id = s.id AND " + BY_ITS_OWNER + " WHERE s.id = ? AND s.status = 'APPROVED' "
                + "AND (r.shop_id IS NULL OR r.ask_again_at <= ?))", Boolean.class, shopId, AppointmentStore.at(now)));
    }

    /**
     * This person left the salon: an answer of theirs (they were its owner) goes, and the next owner is asked. Not while
     * it is closing: {@link #retire} takes it out then.
     */
    public void forgetOwner(UUID shopId, UUID userId) {
        jdbc.update("DELETE FROM salon_registrations r USING shops s WHERE r.shop_id = ? AND r.answered_by = ? "
                + "AND s.id = r.shop_id AND s.status <> 'CLOSED'", shopId, userId);
    }

    /** A closed salon: its answer, deleted here. */
    public Optional<SalonRegistration> retire(UUID shopId) {
        return jdbc.query("DELETE FROM salon_registrations WHERE shop_id = ? "
                + "RETURNING kind, number, answered_at, ask_again_at", (rs, i) -> read(rs), shopId).stream().findFirst();
    }

    private static SalonRegistration read(ResultSet rs) throws SQLException {
        OffsetDateTime again = rs.getObject(4, OffsetDateTime.class);
        return new SalonRegistration(RegistrationKind.valueOf(rs.getString(1)), rs.getString(2),
                rs.getObject(3, OffsetDateTime.class).toInstant(), again == null ? null : again.toInstant());
    }
}
