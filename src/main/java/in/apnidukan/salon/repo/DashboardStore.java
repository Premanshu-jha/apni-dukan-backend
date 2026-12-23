package in.apnidukan.salon.repo;

import in.apnidukan.common.config.ReadCopy;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What the Dashboard reads (SalonDashboard), besides the customers' parts (CustomerStore). Every statement reads one
 * salon's rows by an index of its own: appointments by ix_appointments_shop_time / ix_appointments_shop_completed
 * (V119) for a range of days or months, and each visit's services by appointment_services' key, in a subquery per
 * visit, so Postgres never scans every salon's service rows to join them (measured: a plain join over 6 months did,
 * 3.8 s cold on 1.6 million service rows). A visit is a COMPLETED appointment (never a block), placed on the India
 * date and hour of its start: the same set as History's "Done" (AppointmentStore.completedPaise), so one number on two
 * screens matches. Read from the read copy (ReadCopy): the numbers may be a moment behind.
 */
@Repository
public class DashboardStore {

    private final ReadCopy reads;

    public DashboardStore(ReadCopy reads) {
        this.reads = reads;
    }

    /** The salon's opening hours: weekday (1 = Monday) to [open, close) minutes after midnight. */
    public record Hours(int weekday, int openMin, int closeMin) {
    }

    /** A month's recorded income (the first day of the month, India). */
    public record MonthIncome(LocalDate month, long paise) {
    }

    /** A service's times done and recorded income in a month. */
    public record ServiceRow(UUID serviceId, String name, int times, long paise) {
    }

    /** A barber's visits and recorded income in a month; createdAt: when his profile was added. */
    public record BarberRow(UUID staffId, String name, Instant createdAt, int visits, long paise) {
    }

    /**
     * The salon's customers (as on Customers: CustomerStore), each counted once, in this order: new, haven't come
     * lately, regulars (coming as usual), the rest (now and then).
     */
    public record Ring(int fresh, int away, int regular, int other) {

        public int total() {
            return fresh + away + regular + other;
        }
    }

    /**
     * A customer due in the days asked.
     * @param id      their id as on Customers (their first completed visit's id), so the app can open their page
     * @param service the service of their last visit that sets the day (the shortest come-back interval), named now
     */
    public record Due(UUID id, String name, String service, LocalDate dueOn) {
    }

    /**
     * The customers due in the days asked: how many, how many Clozest reminds by itself in the app (an online customer
     * with come-back reminders on and the reminder of that visit not sent yet), the walk-ins' numbers it would remind
     * on WhatsApp (their latest row at the salon has a yes and that visit's come-back reminder is still to go: the
     * caller leaves out the numbers that replied STOP), and the soonest few. Who in the list is
     * reminded is never said: that would show that a customer turned the reminders off.
     */
    public record DueList(int count, int auto, List<Due> items, List<String> walkInPhones) {

        public DueList {
            items = List.copyOf(items);
            walkInPhones = List.copyOf(walkInPhones);
        }

        public DueList(int count, int auto, List<Due> items) {
            this(count, auto, items, List.of());
        }
    }

    /** The customers whose first visit was in a month, and how many of them came again within 60 days. */
    public record Cohort(LocalDate month, int back, int total) {
    }

    /** When the salon was first approved (its first APPROVED event), if ever. */
    public Optional<Instant> firstApproved(UUID shopId) {
        return reads.read(jdbc -> jdbc.query(
                "SELECT min(at) AS at FROM shop_events WHERE shop_id = ? AND event = 'APPROVED'",
                rs -> rs.next() ? Optional.ofNullable(instant(rs, "at")) : Optional.<Instant>empty(), shopId));
    }

    public List<Hours> hours(UUID shopId) {
        return reads.read(jdbc -> jdbc.query(
                "SELECT weekday, open_min, close_min FROM salon_hours WHERE shop_id = ? ORDER BY weekday",
                (rs, n) -> new Hours(rs.getInt("weekday"), rs.getInt("open_min"), rs.getInt("close_min")), shopId));
    }

    /** The salon's closed days (its own, and any CLOSED block) in [from, to], India dates. */
    public Set<LocalDate> closedDays(UUID shopId, LocalDate from, LocalDate to, Instant fromAt, Instant toAt) {
        return reads.read(jdbc -> new HashSet<>(jdbc.query("""
                        SELECT day FROM salon_closed_days WHERE shop_id = ? AND day BETWEEN ? AND ?
                        UNION
                        SELECT (starts_at AT TIME ZONE 'Asia/Kolkata')::date FROM appointments
                        WHERE shop_id = ? AND kind = 'BLOCK' AND block_type = 'CLOSED' AND status = 'BLOCKED'
                          AND starts_at >= ? AND starts_at < ?
                        """, (rs, n) -> rs.getObject(1, LocalDate.class), shopId, from, to, shopId, at(fromAt),
                at(toAt))));
    }

    /** Completed visits per India date in [from, to). */
    public Map<LocalDate, Integer> visitsPerDay(UUID shopId, Instant from, Instant to) {
        return reads.read(jdbc -> {
            Map<LocalDate, Integer> out = new HashMap<>();
            jdbc.query("""
                    SELECT (starts_at AT TIME ZONE 'Asia/Kolkata')::date AS d, count(*) AS n FROM appointments
                    WHERE shop_id = ? AND status = 'COMPLETED' AND starts_at >= ? AND starts_at < ?
                    GROUP BY d
                    """, rs -> {
                out.put(rs.getObject("d", LocalDate.class), rs.getInt("n"));
            }, shopId, at(from), at(to));
            return out;
        });
    }

    /**
     * Still to come per India date: bookings and walk-ins kept for later, CONFIRMED and not over yet (as Today's
     * "still to come"), starting before {@code to}.
     */
    public Map<LocalDate, Integer> bookedPerDay(UUID shopId, Instant now, Instant to) {
        return reads.read(jdbc -> {
            Map<LocalDate, Integer> out = new HashMap<>();
            jdbc.query("""
                    SELECT (starts_at AT TIME ZONE 'Asia/Kolkata')::date AS d, count(*) AS n FROM appointments
                    WHERE shop_id = ? AND status = 'CONFIRMED' AND kind <> 'BLOCK' AND ends_at > ? AND starts_at < ?
                    GROUP BY d
                    """, rs -> {
                out.put(rs.getObject("d", LocalDate.class), rs.getInt("n"));
            }, shopId, at(now), at(to));
            return out;
        });
    }

    /** Completed visits per (India date, hour of its start) in [from, to). */
    public Map<LocalDate, int[]> visitsPerDayHour(UUID shopId, Instant from, Instant to) {
        return reads.read(jdbc -> {
            Map<LocalDate, int[]> out = new HashMap<>();
            jdbc.query("""
                    SELECT (starts_at AT TIME ZONE 'Asia/Kolkata')::date AS d,
                           extract(hour FROM starts_at AT TIME ZONE 'Asia/Kolkata')::int AS h, count(*) AS n
                    FROM appointments WHERE shop_id = ? AND status = 'COMPLETED' AND starts_at >= ? AND starts_at < ?
                    GROUP BY d, h
                    """, rs -> {
                out.computeIfAbsent(rs.getObject("d", LocalDate.class), k -> new int[24])[rs.getInt("h")] =
                        rs.getInt("n");
            }, shopId, at(from), at(to));
            return out;
        });
    }

    /** Whether the salon has any visit, or any booking still to come (else the Dashboard's empty state). */
    public boolean hasAny(UUID shopId, Instant now) {
        return Boolean.TRUE.equals(reads.read(jdbc -> jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM appointments WHERE shop_id = ? AND status = 'COMPLETED')
                    OR EXISTS (SELECT 1 FROM appointments WHERE shop_id = ? AND status = 'CONFIRMED'
                               AND kind <> 'BLOCK' AND ends_at > ?)
                """, Boolean.class, shopId, shopId, at(now))));
    }

    /** Whether every active service still has the default 14 days to come back (V34), and there is one. */
    public boolean allDefault14(UUID shopId) {
        return Boolean.TRUE.equals(reads.read(jdbc -> jdbc.queryForObject("""
                SELECT count(*) > 0 AND count(*) FILTER (WHERE return_after_days <> 14) = 0
                FROM salon_services WHERE shop_id = ? AND active
                """, Boolean.class, shopId)));
    }

    /** Recorded income (booked prices of completed visits) per India month in [from, to). */
    public List<MonthIncome> incomeByMonth(UUID shopId, Instant from, Instant to) {
        return reads.read(jdbc -> jdbc.query("""
                SELECT date_trunc('month', a.starts_at AT TIME ZONE 'Asia/Kolkata')::date AS m,
                       coalesce(sum((SELECT sum(s.price_paise) FROM appointment_services s
                                     WHERE s.appointment_id = a.id)), 0) AS p
                FROM appointments a
                WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                GROUP BY m ORDER BY m
                """, (rs, n) -> new MonthIncome(rs.getObject("m", LocalDate.class), rs.getLong("p")), shopId, at(from),
                at(to)));
    }

    /** Recorded income of completed visits starting in [from, to). */
    public long incomeBetween(UUID shopId, Instant from, Instant to) {
        Long p = reads.read(jdbc -> jdbc.queryForObject("""
                SELECT coalesce(sum((SELECT sum(s.price_paise) FROM appointment_services s
                                     WHERE s.appointment_id = a.id)), 0)
                FROM appointments a
                WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                """, Long.class, shopId, at(from), at(to)));
        return p == null ? 0 : p;
    }

    /** Completed visits starting in [from, to). */
    public int visitsBetween(UUID shopId, Instant from, Instant to) {
        Integer n = reads.read(jdbc -> jdbc.queryForObject("""
                SELECT count(*) FROM appointments
                WHERE shop_id = ? AND status = 'COMPLETED' AND starts_at >= ? AND starts_at < ?
                """, Integer.class, shopId, at(from), at(to)));
        return n == null ? 0 : n;
    }

    /**
     * Each service's times done and recorded income in [from, to), most income first: the current name from
     * salon_services (else the name it was booked under).
     */
    public List<ServiceRow> services(UUID shopId, Instant from, Instant to) {
        // Grouped first, then each service's name now by its key (a handful of rows, never a join over every salon's
        // services)
        return reads.read(jdbc -> jdbc.query("""
                SELECT g.service_id, coalesce((SELECT ss.name FROM salon_services ss WHERE ss.id = g.service_id),
                                              g.name) AS name, g.times, g.p
                FROM (SELECT s.service_id, min(s.name) AS name, count(*) AS times, sum(s.price_paise) AS p
                      FROM appointments a
                      CROSS JOIN LATERAL (SELECT x.service_id, x.name, x.price_paise FROM appointment_services x
                                          WHERE x.appointment_id = a.id OFFSET 0) s   -- OFFSET 0: per visit, by key
                      WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                      GROUP BY s.service_id) g
                ORDER BY g.p DESC, g.times DESC, name, g.service_id
                """, (rs, n) -> new ServiceRow(rs.getObject("service_id", UUID.class), rs.getString("name"),
                rs.getInt("times"), rs.getLong("p")), shopId, at(from), at(to)));
    }

    /**
     * Each barber's completed visits and recorded income in [from, to): the barber a visit ended with
     * (appointments.staff_id), removed barbers too. Most visits first.
     */
    public List<BarberRow> barbers(UUID shopId, Instant from, Instant to) {
        return reads.read(jdbc -> {
            List<BarberRow> out = new ArrayList<>();
            jdbc.query("""
                    SELECT g.staff_id, st.name, st.created_at, g.visits, g.p
                    FROM (SELECT a.staff_id, count(*) AS visits,
                                 coalesce(sum((SELECT sum(s.price_paise) FROM appointment_services s
                                               WHERE s.appointment_id = a.id)), 0) AS p
                          FROM appointments a
                          WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.starts_at >= ? AND a.starts_at < ?
                          GROUP BY a.staff_id) g
                    CROSS JOIN LATERAL (SELECT x.name, x.created_at FROM salon_staff x
                                        WHERE x.id = g.staff_id OFFSET 0) st
                    ORDER BY g.visits DESC, g.p DESC, st.name, g.staff_id
                    """, rs -> {
                out.add(new BarberRow(rs.getObject("staff_id", UUID.class), rs.getString("name"),
                        instant(rs, "created_at"), rs.getInt("visits"), rs.getLong("p")));
            }, shopId, at(from), at(to));
            return out;
        });
    }

    // ---------- customers (CustomerStore's people: VISITS_WITH_KEYS, CUSTOMERS) ----------

    /** Parameters: now, shop, shop (its services). */
    private static final String RING = "WITH " + CustomerStore.VISITS_WITH_KEYS + CustomerStore.CUSTOMERS + """
            SELECT count(*) FILTER (WHERE fresh) AS fresh,
                   count(*) FILTER (WHERE NOT fresh AND away) AS away,
                   count(*) FILTER (WHERE NOT fresh AND NOT away AND regular) AS regular,
                   count(*) FILTER (WHERE NOT fresh AND NOT away AND NOT regular) AS other
            FROM c
            """;

    /**
     * Each customer's last visit, its due day by the reminder's own rule (CustomerStore.DUE_ON: on Grow and Pro their
     * own usual gap when they have one, else the visit's India end date plus the shortest non-zero come-back interval
     * of its services), leaving out customers with a booking or a walk-in kept for later still to come (keyed as in
     * VISITS_WITH_KEYS). "auto": an online customer whose come-back reminder of that visit is still to go (the
     * services' time, or on Grow and Pro their own gap's); "wa_phone": a walk-in with a number whose latest row at the
     * salon has a WhatsApp yes and whose come-back reminder of that visit is still to go (DashboardStore.due's
     * walkInPhones). Parameters: now, shop, shop (still to come), own gap three times,
     * first day, last day, how many items.
     */
    static final String DUE = "WITH " + CustomerStore.VISITS_WITH_KEYS + """
            ),
            """ + CustomerStore.UPCOMING_KEYS + """
            ,
            -- Each customer's last visit, and their id as on Customers (CustomerStore: the first completed visit's id,
            -- for the app to open their page), in one pass over v (read twice, v would be materialised with every
            -- visit's services)
            lastv AS (
                SELECT k, (array_agg(id ORDER BY starts_at DESC, id DESC))[1] AS id,
                       (array_agg(id ORDER BY starts_at, id))[1] AS ref_id,
                       -- A walk-in's name as Customers shows it (CUSTOMERS' guest_name: the latest one typed)
                       (array_agg(btrim(guest_name) ORDER BY starts_at DESC, id DESC)
                        FILTER (WHERE btrim(coalesce(guest_name, '')) <> ''))[1] AS guest_name
                FROM v WHERE k IS NOT NULL GROUP BY k
            ),
            -- MATERIALIZED: the due day is worked out once per customer (inlined, the WHERE below pasted its subquery
            -- into the filter and ran it three times per customer: Siddharth, 17 Dec 2026)
            d AS MATERIALIZED (
                SELECT l.k, l.ref_id, a.kind, a.customer_id, l.guest_name,
                       """ + CustomerStore.DUE_ON + """
                           AS due_on,
                       (SELECT ss.name
                        FROM appointment_services aps JOIN salon_services ss ON ss.id = aps.service_id
                        WHERE aps.appointment_id = a.id AND ss.return_after_days > 0
                        ORDER BY ss.return_after_days, aps.position LIMIT 1) AS service,
                       a.kind = 'BOOKING'
                           AND coalesce((SELECT p.come_back_reminders FROM salon_customer_prefs p
                                         WHERE p.user_id = a.customer_id), true)
                           AND NOT EXISTS (SELECT 1 FROM salon_offer_mutes x WHERE x.user_id = a.customer_id
                                           AND x.shop_id = a.shop_id AND x.stopped_at IS NOT NULL)
                           AND EXISTS (SELECT 1 FROM visit_follow_ups f WHERE f.appointment_id = a.id
                                       AND (f.remind_at IS NOT NULL OR (?::boolean AND f.own_gap_at IS NOT NULL)))
                           AS auto,
                       CASE WHEN a.kind = 'WALK_IN' AND w.phone IS NOT NULL
                                 AND coalesce((SELECT x.whatsapp_ok FROM walk_in_contacts x
                                               WHERE x.shop_id = a.shop_id AND x.phone = w.phone
                                               ORDER BY x.created_at DESC, x.appointment_id DESC LIMIT 1), false)
                                 AND EXISTS (SELECT 1 FROM walk_in_follow_ups f WHERE f.appointment_id = a.id
                                             AND (f.remind_at IS NOT NULL OR (?::boolean AND f.own_gap_at IS NOT NULL)))
                            THEN w.phone END AS wa_phone
                FROM lastv l JOIN appointments a ON a.id = l.id
                LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
                WHERE NOT EXISTS (SELECT 1 FROM up WHERE up.k = l.k)
            )
            SELECT d.ref_id, CASE WHEN d.kind = 'BOOKING' THEN u.name ELSE d.guest_name END AS name, d.service, d.due_on,
                   count(*) OVER () AS n_all, count(*) FILTER (WHERE d.auto) OVER () AS n_auto,
                   array_agg(d.wa_phone) FILTER (WHERE d.wa_phone IS NOT NULL) OVER () AS wa_phones
            FROM d LEFT JOIN users u ON u.id = d.customer_id
            WHERE d.due_on BETWEEN ?::date AND ?::date
            ORDER BY d.due_on, name NULLS LAST, d.k
            LIMIT ?
            """;

    /**
     * Customers by the month (India) of their first visit, and whether their second came within 60 days, for the
     * latest 3 months whose last day + 60 days is on or before the day given. Parameters: now, shop, that day.
     */
    private static final String BACK = "WITH " + CustomerStore.VISITS_WITH_KEYS + """
            ),
            r AS (
                SELECT k, starts_at, row_number() OVER (PARTITION BY k ORDER BY starts_at, id) AS i
                FROM v WHERE k IS NOT NULL
            ),
            f AS (
                SELECT k, min(starts_at) FILTER (WHERE i = 1) AS first_at, min(starts_at) FILTER (WHERE i = 2) AS second_at
                FROM r WHERE i <= 2 GROUP BY k
            ),
            m AS (
                SELECT date_trunc('month', first_at AT TIME ZONE 'Asia/Kolkata')::date AS month,
                       second_at IS NOT NULL AND second_at <= first_at + interval '60 days' AS back
                FROM f
            )
            SELECT month, count(*) FILTER (WHERE back) AS back, count(*) AS total FROM m
            WHERE (month + interval '1 month')::date - 1 + 60 <= ?::date
            GROUP BY month ORDER BY month DESC LIMIT 3
            """;

    public Ring ring(UUID shopId, Instant now) {
        return reads.read(jdbc -> jdbc.query(RING, rs -> rs.next()
                ? new Ring(rs.getInt("fresh"), rs.getInt("away"), rs.getInt("regular"), rs.getInt("other"))
                : new Ring(0, 0, 0, 0), at(now), shopId, shopId));
    }

    /**
     * The customers due from {@code from} to {@code to} (India dates), soonest first; {@code size} of them listed. The
     * Dashboard's Due is a Grow section, so it always uses the customers' own usual gap (CustomerStore.DUE_ON).
     */
    public DueList due(UUID shopId, Instant now, LocalDate from, LocalDate to, int size) {
        return reads.read(jdbc -> {
            List<Due> items = new ArrayList<>();
            int[] counts = new int[2];
            List<String> phones = new ArrayList<>();
            jdbc.query(DUE, rs -> {
                counts[0] = rs.getInt("n_all");
                counts[1] = rs.getInt("n_auto");
                if (phones.isEmpty() && rs.getArray("wa_phones") != null) {
                    for (Object p : (Object[]) rs.getArray("wa_phones").getArray()) {
                        phones.add((String) p);
                    }
                }
                items.add(new Due(rs.getObject("ref_id", UUID.class), rs.getString("name"), rs.getString("service"),
                        rs.getObject("due_on", LocalDate.class)));
            }, at(now), shopId, shopId, true, true, true, from, to, size);
            return new DueList(counts[0], counts[1], items, phones);
        });
    }

    /** The latest 3 months of new customers whose 60 days have passed by {@code today}, latest first. */
    public List<Cohort> back(UUID shopId, Instant now, LocalDate today) {
        return reads.read(jdbc -> jdbc.query(BACK, (rs, n) -> new Cohort(rs.getObject("month", LocalDate.class),
                rs.getInt("back"), rs.getInt("total")), at(now), shopId, today));
    }

    // ---------- rows ----------

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime at(Instant instant) {
        return AppointmentStore.at(instant);
    }

    /** How many people saved this salon (salon_saves, V285), those who work in it left out. Never shown under 5. */
    public int savedBy(UUID shopId) {
        Integer n = reads.read(jdbc -> jdbc.queryForObject("SELECT count(*) FROM salon_saves s WHERE s.shop_id = ? "
                + "AND NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.shop_id = s.shop_id AND m.user_id = s.user_id)",
                Integer.class, shopId));
        return n == null ? 0 : n;
    }

    /**
     * Each person's first online booking here that was done (ix_appointments_customer_done), those who work here and
     * deleted accounts left out; its id is the customer's, as on Customers. One parameter: the salon.
     */
    private static final String FIRST_ONLINE = """
            WITH f AS (
                SELECT DISTINCT ON (a.customer_id) a.id, a.customer_id, a.starts_at, a.shop_id FROM appointments a
                WHERE a.shop_id = ? AND a.status = 'COMPLETED' AND a.customer_id IS NOT NULL AND a.kind = 'BOOKING'
                ORDER BY a.customer_id, a.starts_at, a.id
            ),
            p AS (
                SELECT f.id, f.starts_at, u.name FROM f JOIN users u ON u.id = f.customer_id AND u.deleted_at IS NULL
                WHERE NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.shop_id = f.shop_id AND m.user_id = f.customer_id)
            )
            """;

    /** How many of them were first here in [from, middle), and from {@code middle} on. */
    public int[] firstOnline(UUID shopId, Instant from, Instant middle) {
        return reads.read(jdbc -> jdbc.queryForObject(FIRST_ONLINE + "SELECT count(*) FILTER (WHERE starts_at >= ? "
                        + "AND starts_at < ?), count(*) FILTER (WHERE starts_at >= ?) FROM p",
                (rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)}, shopId, at(from), at(middle), at(middle)));
    }

    /** One of them: the visit, whose id is the customer's on Customers. */
    public record FirstVisit(UUID id, String name, Instant at, List<String> services) {

        public FirstVisit {
            services = List.copyOf(services);
        }
    }

    /** Those first here in [from, to), the latest first, after {@code after} (null: the first page). */
    public List<FirstVisit> firstOnlinePage(UUID shopId, Instant from, Instant to,
                                            in.apnidukan.salon.domain.AppointmentCursor after, int limit) {
        OffsetDateTime afterStart = after == null ? null : at(after.afterStart());
        UUID afterId = after == null ? null : after.afterId();
        return reads.read(jdbc -> jdbc.query(FIRST_ONLINE + """
                        SELECT p.id, p.name, p.starts_at, ARRAY(SELECT s.name FROM appointment_services s
                            WHERE s.appointment_id = p.id ORDER BY s.position) AS services
                        FROM p WHERE starts_at >= ? AND starts_at < ?
                          AND (?::timestamptz IS NULL OR (starts_at, id) < (?::timestamptz, ?::uuid))
                        ORDER BY starts_at DESC, id DESC LIMIT ?""",
                (rs, n) -> new FirstVisit(rs.getObject("id", UUID.class), rs.getString("name"),
                        instant(rs, "starts_at"), List.of((String[]) rs.getArray("services").getArray())), shopId,
                at(from), at(to), afterStart, afterStart, afterId, limit));
    }

    /** The salon's customers (as on Customers), and those of them who booked in the app. */
    public int[] onClozest(UUID shopId) {
        return reads.read(jdbc -> jdbc.queryForObject("""
                SELECT count(*), count(*) FILTER (WHERE k LIKE 'u%') FROM (
                    SELECT DISTINCT CASE WHEN a.kind = 'BOOKING' THEN 'u' || a.customer_id::text
                                         WHEN w.phone IS NOT NULL THEN 'p' || w.phone
                                         WHEN btrim(coalesce(a.guest_name, '')) <> '' THEN 'n' || lower(btrim(a.guest_name))
                                    END AS k
                    FROM appointments a
                    LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
                    WHERE a.shop_id = ? AND a.status = 'COMPLETED') x
                WHERE k IS NOT NULL""", (rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)}, shopId));
    }
}
