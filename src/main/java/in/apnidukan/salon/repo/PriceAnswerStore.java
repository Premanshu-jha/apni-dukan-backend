package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.PaidMore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** What customers say they paid, and what our team did about it (salon_price_answers, salon_price_checks, V307). */
@Repository
public class PriceAnswerStore {

    /** So many different people must say yes... */
    public static final int PEOPLE = 3;
    /** ...and at least one answer in so many, before our team sees a salon. */
    public static final int ONE_IN = 10;

    private final JdbcTemplate jdbc;

    public PriceAnswerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** null: they took it back. The caller holds the customer. */
    public void save(UUID appointmentId, UUID shopId, UUID customerId, PaidMore answer, Instant now) {
        if (answer == null) {
            jdbc.update("DELETE FROM salon_price_answers WHERE appointment_id = ?", appointmentId);
            return;
        }
        jdbc.update("INSERT INTO salon_price_answers (appointment_id, shop_id, customer_id, answer, at) VALUES (?, ?, ?, ?, ?) ON CONFLICT "
                + "(appointment_id) DO UPDATE SET answer = EXCLUDED.answer, at = EXCLUDED.at", appointmentId, shopId, customerId,
                answer.name(), AppointmentStore.at(now));
    }

    public Optional<PaidMore> of(UUID appointmentId) {
        return jdbc.queryForList("SELECT answer FROM salon_price_answers WHERE appointment_id = ?", String.class, appointmentId).stream()
                .map(PaidMore::valueOf).findFirst();
    }

    /**
     * @param people  how many different people said yes
     * @param yes     answers "yes"; {@code answers}: all of them
     * @param asked   when our team asked the owner; null: not yet
     */
    public record Salon(UUID shopId, String name, long shopCode, int people, int yes, int answers, Instant asked) {
    }

    /** Of the answers since then, without those our team had explained. */
    private static final String SALONS = "SELECT a.shop_id, count(DISTINCT a.customer_id) FILTER (WHERE a.answer = 'YES') AS people, "
            + "count(*) FILTER (WHERE a.answer = 'YES') AS yes, count(*) AS answers FROM salon_price_answers a LEFT JOIN salon_price_checks c "
            + "ON c.shop_id = a.shop_id WHERE a.at > ? AND (c.what IS DISTINCT FROM 'EXPLAINED' OR a.at > c.at) AND (c.what IS DISTINCT FROM "
            + "'LATER' OR c.at <= ?) GROUP BY a.shop_id HAVING count(DISTINCT a.customer_id) FILTER (WHERE a.answer = 'YES') >= " + PEOPLE
            + " AND count(*) FILTER (WHERE a.answer = 'YES') * " + ONE_IN + " >= count(*)";

    /** Those our team must look at, the most yeses first. @param since 30 days ago: also how long LATER lasts */
    public List<Salon> forTeam(Instant since, int skip, int most) {
        return jdbc.query("SELECT x.*, s.name, s.shop_code, CASE WHEN c.what = 'ASKED' THEN c.at END AS asked FROM (" + SALONS + ") x JOIN "
                        + "shops s ON s.id = x.shop_id LEFT JOIN salon_price_checks c ON c.shop_id = x.shop_id WHERE s.status <> 'CLOSED' "
                        + "ORDER BY x.yes DESC, x.shop_id OFFSET ? LIMIT ?", (rs, i) -> new Salon(rs.getObject("shop_id", UUID.class),
                        rs.getString("name"), rs.getLong("shop_code"), rs.getInt("people"), rs.getInt("yes"), rs.getInt("answers"),
                        SalonOwnCardStore.instant(rs, "asked")), AppointmentStore.at(since), AppointmentStore.at(since), skip, most);
    }

    /** A visit somebody said yes about. Without who. */
    public record Visit(UUID bookingId, String bookingNo, Instant startsAt, long pricePaise, String services) {
    }

    /** The latest first. */
    public List<Visit> visits(UUID shopId, Instant since, int most) {
        return jdbc.query("SELECT a.appointment_id, b.booking_no, b.starts_at, (SELECT COALESCE(sum(x.price_paise), 0) FROM "
                        + "appointment_services x WHERE x.appointment_id = b.id) AS price, (SELECT string_agg(x.name, ', ' ORDER BY x.position) FROM "
                        + "appointment_services x WHERE x.appointment_id = b.id) AS services FROM salon_price_answers a JOIN appointments b ON "
                        + "b.id = a.appointment_id WHERE a.shop_id = ? AND a.answer = 'YES' AND a.at > ? ORDER BY a.at DESC LIMIT ?",
                (rs, i) -> new Visit(rs.getObject(1, UUID.class), rs.getString(2), SalonOwnCardStore.instant(rs, "starts_at"), rs.getLong(4),
                        rs.getString(5)), shopId, AppointmentStore.at(since), most);
    }

    public void checked(UUID shopId, String what, UUID by, Instant now) {
        jdbc.update("INSERT INTO salon_price_checks (shop_id, what, by_user, at) VALUES (?, ?, ?, ?) ON CONFLICT (shop_id) DO UPDATE SET what "
                + "= EXCLUDED.what, by_user = EXCLUDED.by_user, at = EXCLUDED.at", shopId, what, by, AppointmentStore.at(now));
    }

    public int purge(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_price_answers WHERE appointment_id IN (SELECT appointment_id FROM salon_price_answers WHERE at < ? "
                + "LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before), most);
    }

    public void forgetCustomer(UUID customerId) {
        jdbc.update("DELETE FROM salon_price_answers WHERE customer_id = ?", customerId);
    }

    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_price_answers WHERE shop_id = ?", shopId);
        jdbc.update("DELETE FROM salon_price_checks WHERE shop_id = ?", shopId);
    }
}
