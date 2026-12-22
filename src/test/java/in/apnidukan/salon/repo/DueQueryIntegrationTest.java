package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Due lists: the Dashboard's (DashboardStore.DUE) and the Customers "Due" chip (CustomerStore's DUE list).
 * <ul>
 *   <li>DUE gives exactly the same rows with its {@code d} CTE MATERIALIZED (the due day worked out once per customer:
 *       Siddharth, 17 Dec 2026) as inlined, with and without the own gap;</li>
 *   <li>on Grow and Pro a customer with 3+ visit days is due after their own usual gap (as their come-back reminder),
 *       on Start after the services' days; both lists name the same people and the same count;</li>
 *   <li>a visit that ends after midnight India time counts from its India end date.</li>
 * </ul>
 * The salon has every kind of customer: online customers, walk-ins by number and by name only, a walk-in with neither,
 * a service with 0 days (never due), a customer with a booking still to come (not due), and due days on both sides of
 * the range.
 *
 * "Now" is Thursday 17 Dec 2026, 12:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest
class DueQueryIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final LocalDate FROM = LocalDate.of(2026, 12, 17);
    static final LocalDate TO = FROM.plusDays(6);

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired CustomerStore customers;
    @Autowired DashboardStore dashboard;

    UUID owner;
    UUID salon;
    UUID barber;
    UUID haircut;
    UUID beard;
    UUID free;
    int numbers;

    @BeforeEach
    void setUp() {
        TestData.clean(jdbc);
        numbers = 0;
        owner = person("Owner");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Raju', true, 0, now(), now())", barber, salon);
        haircut = service("Haircut", 21);
        beard = service("Beard", 7);
        free = service("Head massage", 0);
        // Online customers: due on 21 Dec (haircut on 30 Nov), 18 Dec (beard on 11 Dec), 22 Dec (haircut on 1 Dec),
        // and long ago (haircut on 1 Oct: due 22 Oct, before the range)
        visit(person("Anil"), null, null, at("2026-11-30T10:00"), haircut);
        visit(person("Bala"), null, null, at("2026-12-11T10:00"), beard);
        visit(person("Chandu"), null, null, at("2026-12-01T10:00"), haircut);
        visit(person("Dev"), null, null, at("2026-10-01T10:00"), haircut);
        // Two visits: the last one sets the day (beard on 12 Dec: 19 Dec)
        UUID esh = person("Esh");
        visit(esh, null, null, at("2026-11-20T10:00"), haircut);
        visit(esh, null, null, at("2026-12-12T10:00"), beard);
        // Only a 0-day service last: never due
        visit(person("Farid"), null, null, at("2026-12-10T10:00"), free);
        // Due but with a booking still to come: not due
        UUID gopi = person("Gopi");
        visit(gopi, null, null, at("2026-11-29T10:00"), haircut);
        UUID ahead = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'CONFIRMED', ?, now(), now())",
                ahead, salon, barber, gopi, "TB" + String.format("%06d", 999_999), Timestamp.from(NOW.plus(Duration.ofDays(1))),
                Timestamp.from(NOW.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(30))), gopi);
        // Walk-ins: by number (two visits, the latest a haircut on 30 Nov: 21 Dec), by name only, neither
        visit(null, "9848012345", "Venu", at("2026-11-02T10:00"), beard);
        visit(null, "9848012345", "Venu", at("2026-11-30T18:00"), haircut);
        visit(null, null, "Raghu", at("2026-12-13T10:00"), beard);
        visit(null, null, null, at("2026-12-13T11:00"), beard);
        // Two with the same due day and name order (the list's order is by day, name, key)
        visit(null, "9848012346", "Anil", at("2026-11-30T11:00"), haircut);
        // Own gaps (Grow and Pro): Hari comes every 10 days (due 11 Dec by his gap, 22 Dec by the haircut's 21);
        // the walk-in Isha every 7 days (due today, 17 Dec, by her gap; 31 Dec by the haircut's)
        UUID hari = person("Hari");
        for (String day : new String[] {"2026-11-01", "2026-11-11", "2026-11-21", "2026-12-01"}) {
            visit(hari, null, null, at(day + "T10:00"), haircut);
        }
        for (String day : new String[] {"2026-11-26", "2026-12-03", "2026-12-10"}) {
            visit(null, "9848012399", "Isha", at(day + "T10:00"), haircut);
        }
        // A beard at 11:40 PM on 16 Dec ends at 12:10 AM on the 17th (India): due 24 Dec, after the range
        UUID kiran = person("Kiran");
        visit(kiran, null, null, at("2026-12-02T10:00"), beard);
        visit(kiran, null, null, at("2026-12-16T23:40"), beard);
    }

    @Test
    void theMaterializedDueDayGivesTheSameRowsAsTheInlinedOne() {
        String inlined = DashboardStore.DUE.replace("d AS MATERIALIZED (", "d AS (");
        assertThat(inlined).as("the CTE is still there to inline").isNotEqualTo(DashboardStore.DUE);
        for (boolean ownGap : new boolean[] {true, false}) {
            for (int size : new int[] {1, 3, 100}) {
                assertThat(rows(DashboardStore.DUE, ownGap, FROM, TO, size)).as("own gap " + ownGap + ", page " + size)
                        .isEqualTo(rows(inlined, ownGap, FROM, TO, size));
            }
            // A range with nobody in it: nothing, the same both ways
            LocalDate june = LocalDate.of(2027, 6, 1);
            assertThat(rows(DashboardStore.DUE, ownGap, june, june.plusDays(6), 10)).isEmpty();
            assertThat(rows(inlined, ownGap, june, june.plusDays(6), 10)).isEmpty();
        }
    }

    @Test
    void theCustomersDueListKeptFromPullingUpTheLastVisitGivesTheSameRows() {
        // OFFSET 0 on the LATERAL only stops Postgres from turning it into a hash join over every completed visit
        // (16.9 s on a 60k-visit salon on Pro); the rows, their order and the count are the same with and without it
        assertThat(CustomerStore.LIST_DUE.split("OFFSET 0", -1)).as("one OFFSET 0, on the last visit's LATERAL")
                .hasSize(2);
        String pulledUp = CustomerStore.LIST_DUE.replace("OFFSET 0", "");
        for (boolean ownGap : new boolean[] {true, false}) {
            for (int size : new int[] {1, 3, 100}) {
                List<String> kept = customerRows(CustomerStore.LIST_DUE, ownGap, size);
                assertThat(kept).as("own gap " + ownGap + ", page " + size).isNotEmpty()
                        .isEqualTo(customerRows(pulledUp, ownGap, size));
            }
        }
        // The next page after the first row, the same both ways too
        String first = customerRows(CustomerStore.LIST_DUE, true, 1).get(0);
        String[] cursor = first.split("\\|");
        assertThat(customerRows(CustomerStore.LIST_DUE, true, Instant.parse(cursor[2]), UUID.fromString(cursor[1]), 100))
                .isEqualTo(customerRows(pulledUp, true, Instant.parse(cursor[2]), UUID.fromString(cursor[1]), 100))
                .doesNotContain(first).hasSize(7);
    }

    @Test
    void theOwnGapReadsTheLatestVisitsInIndexOrderSoItsLimitStopsTheReads() {
        // F4 (Siddharth): an online customer's and a number's other visits come from an index already in the order
        // wanted (V184, V185): no sort of all their visits before the LIMIT 50
        UUID last = jdbc.queryForObject("SELECT id FROM appointments WHERE shop_id = ? AND customer_id IS NOT NULL "
                + "AND status = 'COMPLETED' ORDER BY starts_at DESC LIMIT 1", UUID.class, salon);
        String[][] cases = {
            {VisitFollowUpStore.BOOKING_VISITS, "online customer (V184)"},
            {VisitFollowUpStore.WALK_IN_VISITS, "number (V185)"}};
        for (String[] c : cases) {
            String sql = "SELECT " + VisitFollowUpStore.ownGapAt(c[0]) + " FROM appointments a "
                    + "LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id WHERE a.id = ?";
            String json = new org.springframework.transaction.support.TransactionTemplate(transactions).execute(t -> {
                jdbc.execute("ANALYZE appointments, walk_in_contacts");
                jdbc.execute("SET LOCAL enable_seqscan = off");
                jdbc.execute("SET LOCAL enable_bitmapscan = off");
                // Siddharth: with a few rows the planner may pick another index and a tiny top-N sort; with sorts off,
                // a sort can appear only when no ordered index exists, which is what this test is about
                jdbc.execute("SET LOCAL enable_sort = off");
                return jdbc.queryForObject("EXPLAIN (FORMAT JSON) " + sql, String.class, last);
            });
            // On this small table Postgres may take another index already in start order (ix_appointments_shop_completed);
            // what matters is that the visits come in index order and are never sorted before the LIMIT
            assertThat(json).as(c[1]).contains("\"Alias\": \"x\"").contains("Index");
            List<String> sortKeys = new java.util.ArrayList<>();
            sortKeys(new tools.jackson.databind.ObjectMapper().readTree(json), sortKeys);
            assertThat(sortKeys).as("no sort of the visits read: " + c[1])
                    .noneMatch(k -> k.contains("x.ends_at") || k.contains("x.starts_at") || k.contains("wx.created_at"));
        }
    }

    @Test
    void aRegularsOldVisitsAreFoundFromTheVisitsWithOneRewardProbeEachNotByGroupingEveryReward() {
        // F2 (Siddharth): LoyaltyStore.forgetOld's first statement probes ix_loyalty_rewards_shop_who_earned (V181)
        String json = new org.springframework.transaction.support.TransactionTemplate(transactions).execute(t -> {
            jdbc.execute("ANALYZE appointments, walk_in_contacts");
            jdbc.execute("SET LOCAL enable_seqscan = off");
            jdbc.execute("SET LOCAL enable_bitmapscan = off");
            jdbc.execute("SET LOCAL enable_sort = off");
            return jdbc.queryForObject("EXPLAIN (FORMAT JSON) " + LoyaltyStore.FORGET_BEFORE_LATEST_REWARD,
                    String.class, java.sql.Timestamp.from(NOW), 5000);
        });
        assertThat(json).contains("\"Index Name\": \"ix_loyalty_rewards_shop_who_earned\"");
        // The one aggregate is the IN's own (by ctid): nothing groups the rewards by customer
        List<String> groupKeys = new java.util.ArrayList<>();
        keys(new tools.jackson.databind.ObjectMapper().readTree(json), "Group Key", groupKeys);
        assertThat(groupKeys).noneMatch(k -> k.contains("shop_id") || k.contains("who"));
    }

    private static void sortKeys(tools.jackson.databind.JsonNode node, List<String> out) {
        keys(node, "Sort Key", out);
    }

    /** Every value of this plan field (a list of keys) anywhere in the plan. */
    private static void keys(tools.jackson.databind.JsonNode node, String field, List<String> out) {
        if (node.isObject() && node.has(field)) {
            node.get(field).forEach(k -> out.add(k.asString()));
        }
        node.forEach(child -> keys(child, field, out));
    }

    @Test
    void growAndProUseTheCustomersOwnGapAndStartTheServicesDays() {
        // Anil, Bala, Chandu, Esh, Venu, Raghu and the walk-in Anil are due either way; not Dev (before the range),
        // Farid (0 days), Gopi (booked), Kiran (24 Dec, from the India end date), nor the walk-in with neither a
        // number nor a name
        List<String> grow = names(rows(DashboardStore.DUE, true, FROM, TO, 100));
        assertThat(grow).containsExactly("Isha", "Bala", "Esh", "Raghu", "Anil", "Anil", "Venu", "Chandu");
        List<String> start = names(rows(DashboardStore.DUE, false, FROM, TO, 100));
        assertThat(start).containsExactly("Bala", "Esh", "Raghu", "Anil", "Anil", "Venu", "Chandu", "Hari");
        assertThat(rows(DashboardStore.DUE, true, FROM, TO, 100).get(0)).startsWith("Isha|Haircut|2026-12-17|8|");
        assertThat(rows(DashboardStore.DUE, false, FROM, TO, 100).get(7)).startsWith("Hari|Haircut|2026-12-22|8|");

        // The Customers "Due" chip names the same people, with the same count (latest visit first)
        CustomerStore.Page onGrow = customers.page(salon, NOW, null, CustomerFilter.DUE, null, null, 100, true);
        assertThat(onGrow.counts().due()).isEqualTo(8);
        assertThat(onGrow.items().stream().map(CustomerStore.Customer::name).sorted().toList())
                .isEqualTo(grow.stream().sorted().toList());
        CustomerStore.Page onStart = customers.page(salon, NOW, null, CustomerFilter.DUE, null, null, 100, false);
        assertThat(onStart.counts().due()).isEqualTo(8);
        assertThat(onStart.items().stream().map(CustomerStore.Customer::name).sorted().toList())
                .isEqualTo(start.stream().sorted().toList());
        // The other chips' counts don't depend on the plan
        assertThat(onGrow.counts().all()).isEqualTo(onStart.counts().all());
    }

    @Test
    void theOwnGapIsTheMedianOfTheLastFiveGapsWithin7To180Days() {
        // D1: VisitFollowUpStore.ownGapAt (the come-back reminder's own gap) and the Dashboard's Due list (DUE with the
        // own gap) give the same day. Each customer's last visit is set so its own gap lands on 17 Dec (in the range);
        // the haircut's 21 days would not
        Map<String, String[]> visits = new java.util.LinkedHashMap<>();
        visits.put("Gap 9", new String[] {"2026-10-25", "2026-11-24", "2026-11-29", "2026-12-08"});   // 30, 5, 9 -> 9
        visits.put("Gap 7", new String[] {"2026-12-06", "2026-12-08", "2026-12-10"});                 // 2, 2 -> 7
        visits.put("Gap 180", new String[] {"2025-04-26", "2025-12-02", "2026-06-20"});               // 220, 200 -> 180
        // Eight visits, gaps 90, 90, 8, 8, 8, 40, 40: only the last six days (five gaps) count -> 8; all seven -> 40
        visits.put("Gap 8", new String[] {"2026-02-28", "2026-05-29", "2026-08-27", "2026-09-04", "2026-09-12",
                "2026-09-20", "2026-10-30", "2026-12-09"});
        Map<String, UUID> who = new java.util.LinkedHashMap<>();
        visits.forEach((name, days) -> {
            UUID customer = person(name);
            who.put(name, customer);
            for (String day : days) {
                visit(customer, null, null, at(day + "T10:00"), haircut);
            }
        });
        Instant expected = at("2026-12-17T10:00");
        for (Map.Entry<String, UUID> c : who.entrySet()) {
            UUID last = jdbc.queryForObject("SELECT id FROM appointments WHERE customer_id = ? ORDER BY starts_at DESC "
                    + "LIMIT 1", UUID.class, c.getValue());
            java.sql.Timestamp ownGap = jdbc.queryForObject("SELECT " + VisitFollowUpStore.ownGapAt(
                    VisitFollowUpStore.BOOKING_VISITS) + " FROM appointments a WHERE a.id = ?", java.sql.Timestamp.class,
                    last);
            assertThat(ownGap).as(c.getKey() + ": the reminder").isNotNull();
            assertThat(ownGap.toInstant()).as(c.getKey() + ": the reminder").isEqualTo(expected);
        }
        List<String> due = rows(DashboardStore.DUE, true, FROM, TO, 100);
        for (String name : who.keySet()) {
            assertThat(due).as(name + ": Due").anyMatch(r -> r.startsWith(name + "|Haircut|2026-12-17|"));
        }
    }

    @Test
    void theOwnGapMovesWithMidnightInIndia() {
        // Isha's own gap is 7 days: due 17 Dec. Asked at 11:59 PM on the 16th (India) for 16-22 Dec she is in; at
        // 12:01 AM on the 18th for 18-24 Dec she is out, and Kiran (24 Dec, from his visit's India end date) is in
        Instant lateOn16 = at("2026-12-16T23:59");
        assertThat(names(rows(DashboardStore.DUE, true, lateOn16, LocalDate.of(2026, 12, 16), LocalDate.of(2026, 12, 22),
                100))).contains("Isha");
        assertThat(names(rows(DashboardStore.DUE, true, at("2026-12-18T00:01"), LocalDate.of(2026, 12, 18),
                LocalDate.of(2026, 12, 24), 100))).doesNotContain("Isha").contains("Kiran");
    }

    @Test
    void walkInsClozestRemindsOnWhatsAppAreNamedForTheAutoCount() {
        // Isha: her latest row has a yes, and her last visit's come-back reminder is still to go: Clozest reminds her
        yes("9848012399");
        followUp("9848012399", true);
        // Venu: a yes, but that visit's reminder already went (the times cleared): not again
        yes("9848012345");
        followUp("9848012345", false);
        // The walk-in Anil (9848012346): no yes
        followUp("9848012346", true);
        DashboardStore.DueList due = dashboard.due(salon, NOW, FROM, TO, 3);
        assertThat(due.walkInPhones()).containsExactly("9848012399");
        assertThat(due.items()).hasSize(3);   // the numbers are of the whole range, not only the items shown
        assertThat(due.auto()).as("online customers only").isZero();
        // A later row without the yes (said no at the counter): not reminded any more
        UUID later = UUID.randomUUID();
        Instant at = NOW.minus(Duration.ofHours(1));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', 'Isha', ?, ?, 'CANCELLED_BY_SALON', "
                        + "?, ?, ?)", later, salon, barber, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))),
                owner, Timestamp.from(at), Timestamp.from(at));
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, '9848012399', false, ?, ?)", later, salon, owner, Timestamp.from(at));
        assertThat(dashboard.due(salon, NOW, FROM, TO, 3).walkInPhones()).isEmpty();
    }

    private void yes(String phone) {
        jdbc.update("UPDATE walk_in_contacts SET whatsapp_ok = true, whatsapp_ok_at = created_at, whatsapp_ok_by = ?, "
                + "wa_words = 'V1', wa_language = 'en' WHERE phone = ?", owner, phone);
    }

    /** The come-back row of the number's last visit (as the automatic end writes it), its time still set or not. */
    private void followUp(String phone, boolean waiting) {
        UUID last = jdbc.queryForObject("SELECT w.appointment_id FROM walk_in_contacts w JOIN appointments a "
                + "ON a.id = w.appointment_id WHERE w.phone = ? AND a.status = 'COMPLETED' ORDER BY a.starts_at DESC "
                + "LIMIT 1", UUID.class, phone);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "VALUES (?, ?, ?, ?, ?)", last, salon, phone, Timestamp.from(NOW),
                waiting ? Timestamp.from(NOW.plus(Duration.ofDays(3))) : null);
    }

    // ---------- helpers ----------

    private List<String> rows(String sql, boolean ownGap, LocalDate from, LocalDate to, int size) {
        return rows(sql, ownGap, NOW, from, to, size);
    }

    /** The statement's rows as "name|service|due on|count|auto|id". Parameters as DashboardStore.due sets them. */
    private List<String> rows(String sql, boolean ownGap, Instant now, LocalDate from, LocalDate to, int size) {
        return jdbc.query(sql, (rs, n) -> rs.getString("name") + "|" + rs.getString("service") + "|"
                        + rs.getObject("due_on", LocalDate.class) + "|" + rs.getInt("n_all") + "|" + rs.getInt("n_auto")
                        + "|" + rs.getObject("ref_id", UUID.class),
                java.time.OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC), salon, salon, ownGap, ownGap, ownGap, from,
                to, size);
    }

    private List<String> customerRows(String sql, boolean ownGap, int size) {
        return customerRows(sql, ownGap, null, null, size);
    }

    /** The Customers DUE statement's rows as "name|ref id|last visit|due count", with CustomerStore.page's parameters. */
    private List<String> customerRows(String sql, boolean ownGap, Instant afterAt, UUID afterId, int size) {
        java.time.OffsetDateTime after = afterAt == null ? null
                : java.time.OffsetDateTime.ofInstant(afterAt, java.time.ZoneOffset.UTC);
        return jdbc.query(sql, (rs, n) -> rs.getString("name") + "|" + rs.getObject("ref_id", UUID.class) + "|"
                        + rs.getObject("last_at", java.time.OffsetDateTime.class).toInstant() + "|" + rs.getLong("n_due"),
                java.time.OffsetDateTime.ofInstant(NOW, java.time.ZoneOffset.UTC), salon, salon, null, null, salon,
                ownGap, FROM, FROM.plusDays(CustomerFilter.DUE_DAYS - 1L), after, after, afterId, size);
    }

    private static List<String> names(List<String> rows) {
        return rows.stream().map(r -> r.substring(0, r.indexOf('|'))).toList();
    }

    private static Instant at(String indiaTime) {
        return java.time.LocalDateTime.parse(indiaTime).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant();
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "93" + String.format("%08d", ++numbers));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private UUID service(String name, int days) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, "
                + "sort_order, version, created_at, updated_at, return_after_days) VALUES (?, ?, ?, 30, 15000, false, "
                + "true, 0, 0, now(), now(), ?)", id, salon, name, days);
        return id;
    }

    /** A completed visit: an online booking ({@code customer}) or a walk-in (number and name optional). */
    private void visit(UUID customer, String phone, String name, Instant start, UUID service) {
        UUID id = UUID.randomUUID();
        Timestamp s = Timestamp.from(start);
        Timestamp e = Timestamp.from(start.plus(Duration.ofMinutes(30)));
        if (customer != null) {
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                            + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'COMPLETED', ?, ?, ?)",
                    id, salon, barber, customer, "TB" + String.format("%06d", ++numbers), s, e, customer, s, s);
        } else {
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                            + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, ?, 'COMPLETED', ?, ?, ?)",
                    id, salon, barber, name, s, e, owner, s, s);
            if (phone != null) {
                jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, "
                        + "created_at) VALUES (?, ?, ?, false, ?, ?)", id, salon, phone, owner, s);
            }
        }
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) SELECT ?, 0, id, name, 30, 15000, false FROM salon_services WHERE id = ?",
                id, service);
    }
}
