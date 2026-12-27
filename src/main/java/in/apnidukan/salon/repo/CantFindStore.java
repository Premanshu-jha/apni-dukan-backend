package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.CantFindMessage;
import in.apnidukan.salon.domain.CantFindMessage.Answer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** "I can't find the salon" (salon_cant_find, salon_cant_find_free, V311). Whoever writes holds the booking's row. */
@Repository
public class CantFindStore {

    private static final String COLUMNS = "m.appointment_id, m.starts_at, m.shop_id, m.customer_id, m.sent_at, m.last_sent_at, m.times, m.seen_at, "
            + "m.answer, m.answered_at, m.answered_by, m.not_counted, EXISTS (SELECT 1 FROM salon_cant_find o WHERE o.appointment_id = "
            + "m.appointment_id AND o.moved_at IS NOT NULL) AS moved_later, m.moved_at, f.starts_at AS free_for ";
    private static final String FROM = "FROM salon_cant_find m LEFT JOIN salon_cant_find_free f ON f.customer_id = m.customer_id ";

    private final JdbcTemplate jdbc;

    public CantFindStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Everything sent for these bookings, for whichever of their times. */
    public List<CantFindMessage> of(Collection<UUID> appointmentIds) {
        return jdbc.query("SELECT " + COLUMNS + FROM + "WHERE m.appointment_id = ANY (?)", ps -> ps.setArray(1,
                ps.getConnection().createArrayOf("uuid", appointmentIds.toArray())), (rs, i) -> message(rs));
    }

    /**
     * A message on the salon's screens, with who the booking is with now.
     * @param neverCounts Appointment.missNeverCounts, whatever was answered
     */
    public record Open(CantFindMessage message, UUID staffId, AppointmentStatus status, boolean neverCounts) {
    }

    /** For bookings that still have that time, waiting or missed, and start after then; the first sent first. */
    public List<Open> open(UUID shopId, Instant after) {
        return jdbc.query("SELECT a.staff_id, a.status, COALESCE(a.woman_chosen AND a.staff_id IN (a.woman_yes_id, a.other_person_id) "
                        + "AND (a.requested_staff_id <> a.staff_id OR a.asked_name IS NOT NULL) "
                        + "AND a.barber_kept_id IS DISTINCT FROM a.staff_id, false) AS never_counts, " + COLUMNS + FROM + "JOIN appointments a ON a.id = m.appointment_id AND a.starts_at = "
                        + "m.starts_at AND a.status IN ('CONFIRMED', 'NO_SHOW') WHERE m.shop_id = ? AND m.starts_at > ? ORDER BY m.sent_at, "
                        + "m.appointment_id", (rs, i) -> new Open(message(rs), rs.getObject("staff_id", UUID.class),
                        AppointmentStatus.valueOf(rs.getString("status")), rs.getBoolean("never_counts")), shopId, AppointmentStore.at(after));
    }

    public void send(Appointment a, Instant now) {
        jdbc.update("INSERT INTO salon_cant_find (appointment_id, starts_at, shop_id, customer_id, sent_at, last_sent_at) VALUES (?, ?, ?, ?, ?, ?)",
                a.id(), AppointmentStore.at(a.startsAt()), a.shopId(), a.customerId(), AppointmentStore.at(now), AppointmentStore.at(now));
    }

    public void again(CantFindMessage m, Instant now) {
        jdbc.update("UPDATE salon_cant_find SET times = times + 1, last_sent_at = ?, seen_at = NULL WHERE appointment_id = ? AND starts_at = ?",
                AppointmentStore.at(now), m.appointmentId(), AppointmentStore.at(m.startsAt()));
    }

    public void seen(CantFindMessage m, Instant now) {
        jdbc.update("UPDATE salon_cant_find SET seen_at = ? WHERE appointment_id = ? AND starts_at = ? AND seen_at IS NULL",
                AppointmentStore.at(now), m.appointmentId(), AppointmentStore.at(m.startsAt()));
    }

    public void answer(CantFindMessage m, Answer answer, UUID by, Instant now) {
        jdbc.update("UPDATE salon_cant_find SET answer = ?, answered_at = ?, answered_by = ?, seen_at = COALESCE(seen_at, ?) WHERE "
                        + "appointment_id = ? AND starts_at = ?", answer.name(), AppointmentStore.at(now), by, AppointmentStore.at(now),
                m.appointmentId(), AppointmentStore.at(m.startsAt()));
    }

    public void movedLater(CantFindMessage m, Instant now) {
        jdbc.update("UPDATE salon_cant_find SET moved_at = ? WHERE appointment_id = ? AND starts_at = ?", AppointmentStore.at(now),
                m.appointmentId(), AppointmentStore.at(m.startsAt()));
    }

    /**
     * This booking doesn't count, unless another one of the customer was let off less than {@link CantFindMessage#FREE_AGAIN} before: then
     * false. The database decides between two at once.
     */
    public boolean letOff(CantFindMessage m) {
        boolean free = jdbc.update("INSERT INTO salon_cant_find_free AS f (customer_id, appointment_id, starts_at) VALUES (?, ?, ?) ON CONFLICT "
                        + "(customer_id) DO UPDATE SET appointment_id = EXCLUDED.appointment_id, starts_at = EXCLUDED.starts_at WHERE "
                        + "f.starts_at <= ?", m.customerId(), m.appointmentId(), AppointmentStore.at(m.startsAt()),
                AppointmentStore.at(m.startsAt().minus(CantFindMessage.FREE_AGAIN))) == 1;
        if (free) {
            jdbc.update("UPDATE salon_cant_find SET not_counted = true WHERE appointment_id = ? AND starts_at = ?", m.appointmentId(),
                    AppointmentStore.at(m.startsAt()));
        }
        return free;
    }

    /** The salon says it wasn't missed after all: the customer has that one time again. */
    public void giveBack(UUID customerId, UUID appointmentId) {
        if (jdbc.update("DELETE FROM salon_cant_find_free WHERE customer_id = ? AND appointment_id = ?", customerId, appointmentId) == 1) {
            jdbc.update("UPDATE salon_cant_find SET not_counted = false WHERE appointment_id = ?", appointmentId);
        }
    }

    // ---------- the end ----------

    public int purge(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_cant_find WHERE (appointment_id, starts_at) IN (SELECT appointment_id, starts_at FROM "
                + "salon_cant_find WHERE starts_at < ? LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before), most);
    }

    public int purgeFree(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_cant_find_free WHERE customer_id IN (SELECT customer_id FROM salon_cant_find_free WHERE starts_at "
                + "< ? LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before), most);
    }

    public void forgetCustomer(UUID customerId) {
        jdbc.update("DELETE FROM salon_cant_find WHERE customer_id = ?", customerId);
        jdbc.update("DELETE FROM salon_cant_find_free WHERE customer_id = ?", customerId);
    }

    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_cant_find WHERE shop_id = ?", shopId);
    }

    private static CantFindMessage message(ResultSet rs) throws SQLException {
        String answer = rs.getString("answer");
        return new CantFindMessage(rs.getObject("appointment_id", UUID.class), SalonOwnCardStore.instant(rs, "starts_at"),
                rs.getObject("shop_id", UUID.class), rs.getObject("customer_id", UUID.class), SalonOwnCardStore.instant(rs, "sent_at"),
                SalonOwnCardStore.instant(rs, "last_sent_at"), rs.getInt("times"), SalonOwnCardStore.instant(rs, "seen_at"),
                answer == null ? null : Answer.valueOf(answer), SalonOwnCardStore.instant(rs, "answered_at"),
                rs.getObject("answered_by", UUID.class), rs.getBoolean("not_counted"), rs.getBoolean("moved_later"),
                SalonOwnCardStore.instant(rs, "moved_at"), SalonOwnCardStore.instant(rs, "free_for"));
    }
}
