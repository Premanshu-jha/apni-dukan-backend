package in.apnidukan.salon;

import in.apnidukan.common.context.ShopChangeListener;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Customers (GET /salon/customers and /salon/customers/{id}/visits) and walk-ins' phone numbers, end to end against
 * real Postgres and Redis.
 *
 * "Now" is Wednesday 16 Dec 2026, 12:00 in India. The salon offers Haircut (come back after 21 days), Beard trim
 * (7 days) and Head massage (0: no come-back interval); Ravi and Imran are its barbers. Completed visits are written
 * straight into the tables (as the automatic end leaves them), so the counts and rules can be set up exactly.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonCustomersIntegrationTest.Fakes.class})
class SalonCustomersIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired TransactionTemplate tx;
    @Autowired List<ShopChangeListener> shopListeners;
    @Autowired CustomerStore customerStore;
    @Autowired in.apnidukan.salon.service.WalkInContactPurgeJob purge;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID beard;
    UUID massage;
    UUID ravi;
    UUID imran;
    int phones;
    int bookingNumbers;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1")
                .build();
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        phones = 0;
        bookingNumbers = 0;
        owner = person("Owner");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        haircut = id(post("/salon/services", service("Haircut", 30, 15000, 21), owner));
        beard = id(post("/salon/services", service("Beard trim", 15, 8000, 7), owner));
        massage = id(post("/salon/services", service("Head massage", 20, 10000, 0), owner));
        Reply hours = put("/salon/hours", Map.of("days", week()), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        ravi = barber("Ravi");
        imran = barber("Imran");
    }

    // ---------- the Dashboard with the default settings (always on: no switch) ----------

    @Test
    void theDashboardIsOnByDefaultOverHttp() {
        Reply status = get("/salon/dashboard/status", owner);
        assertThat(status.status()).as(status.text()).isEqualTo(200);
        assertThat(field(status.body(), "enabled")).isEqualTo(true);
        // No subscription here (never approved through the trial) and no salon_plans row: Start
        assertThat(field(status.body(), "plan")).isEqualTo("START");
        Reply dashboard = get("/salon/dashboard", owner);
        assertThat(dashboard.status()).as(dashboard.text()).isEqualTo(200);
        assertThat(field(dashboard.body(), "plan")).isEqualTo("START");
    }

    // ---------- the list ----------

    @Test
    void customersAreGroupedCountedAndFilteredWithEveryonesPhone() {
        UUID srinivas = person("Srinivas Reddy");
        visit(srinivas, null, null, daysAgo(2), ravi, haircut, beard);
        visit(srinivas, null, null, daysAgo(30), imran, haircut);
        visit(srinivas, null, null, daysAgo(60), ravi, beard);
        UUID karthik = person("Karthik Rao");   // 1 visit 10 days ago: new, last time haircut
        visit(karthik, null, null, daysAgo(10), ravi, haircut, massage);
        UUID abdul = person("Abdul Sameer");    // 2 visits, the last 25 days ago: haircut every 21 days, so away
        visit(abdul, null, null, daysAgo(25), ravi, haircut);
        visit(abdul, null, null, daysAgo(80), ravi, haircut);
        UUID onlyMassage = person("Mohan");     // massage only (no come-back interval): away after 60 days
        visit(onlyMassage, null, null, daysAgo(59), imran, massage);
        // Not visits: a no-show, a cancelled booking, another salon's completed visit
        UUID noShow = person("Never Came");
        appointment(salon, noShow, null, daysAgo(3), ravi, "NO_SHOW", haircut);
        appointment(salon, noShow, null, daysAgo(4), ravi, "CANCELLED_BY_CUSTOMER", haircut);
        UUID otherOwner = person("Other Owner");
        UUID otherSalon = UUID.randomUUID();
        TestData.salon(jdbc, otherSalon, otherOwner);
        UUID otherBarber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Other', true, 0, now(), now())", otherBarber, otherSalon);
        appointment(otherSalon, karthik, null, daysAgo(1), otherBarber, "COMPLETED");
        // Walk-ins: "Raju" typed three ways is one customer, shown by the latest typed name; a number groups whatever
        // name was typed with it; no name
        // and no number: only counted
        visit(null, "Raju", null, daysAgo(40), imran, haircut);
        visit(null, " raju ", null, daysAgo(20), imran, haircut);
        visit(null, "RAJU", null, daysAgo(1), ravi, beard);
        visit(null, "Venu", "9848012345", daysAgo(5), ravi, haircut);
        visit(null, "Venu Gopal", "9848012345", daysAgo(3), ravi, haircut);
        visit(null, null, null, daysAgo(1), ravi, haircut);
        visit(null, "", null, daysAgo(2), ravi, haircut);

        Reply all = get("/salon/customers", owner);
        assertThat(all.status()).as(all.text()).isEqualTo(200);
        assertThat(field(all.body(), "counts")).isEqualTo(Map.of("all", 6, "regular", 2, "newCustomer", 2, "away", 1));
        assertThat(field(all.body(), "unnamedWalkInVisits")).isEqualTo(2);
        assertThat(field(all.body(), "next")).isNull();
        List<?> items = (List<?>) field(all.body(), "items");
        // Latest visit first
        assertThat(items.stream().map(i -> field(i, "name")).toList())
                .containsExactly("RAJU", "Srinivas Reddy", "Venu Gopal", "Karthik Rao", "Abdul Sameer", "Mohan");
        Map<?, ?> raju = (Map<?, ?>) items.get(0);
        assertThat(raju.get("kind")).isEqualTo("WALK_IN");
        assertThat(raju.get("visits")).isEqualTo(3);
        assertThat(raju.get("regular")).isEqualTo(true);
        assertThat(raju.get("phone")).isNull();
        assertThat(raju.get("usual")).isEqualTo(List.of("Haircut", "Beard trim"));
        Map<?, ?> srini = (Map<?, ?>) items.get(1);
        assertThat(srini.get("kind")).isEqualTo("ONLINE");
        assertThat(srini.get("phone")).as("an online customer's number is shown to the salon they booked")
                .isEqualTo(jdbc.queryForObject("SELECT phone FROM users WHERE name = 'Srinivas Reddy'", String.class))
                .isNotNull();
        assertThat(srini.get("firstVisitAt")).isEqualTo(daysAgo(60).toString());
        assertThat(srini.get("lastVisitAt")).isEqualTo(daysAgo(2).toString());
        assertThat(srini.get("away")).isEqualTo(false);
        Map<?, ?> venu = (Map<?, ?>) items.get(2);
        assertThat(venu.get("phone")).as("a walk-in's number, typed at the counter, is shown").isEqualTo("9848012345");
        assertThat(venu.get("visits")).isEqualTo(2);
        Map<?, ?> karthikRow = (Map<?, ?>) items.get(3);
        assertThat(karthikRow.get("newCustomer")).isEqualTo(true);
        assertThat(karthikRow.get("visits")).isEqualTo(1);
        // Once each: both are usual (the order between them is the services' ids)
        assertThat(karthikRow.get("usual")).asInstanceOf(InstanceOfAssertFactories.LIST)
                .containsExactlyInAnyOrder("Haircut", "Head massage");
        assertThat(((Map<?, ?>) items.get(4)).get("away")).isEqualTo(true);
        assertThat(((Map<?, ?>) items.get(5)).get("away")).as("59 days, no come-back interval: not yet").isEqualTo(false);
        // The no-show customer and the other salon's visit are nowhere
        assertThat(all.text()).doesNotContain("Never Came").doesNotContain(
                jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, noShow));

        assertThat(names(get("/salon/customers?filter=REGULAR", owner))).containsExactly("RAJU", "Srinivas Reddy");
        // Venu's first visit was 5 days ago
        assertThat(names(get("/salon/customers?filter=NEW", owner))).containsExactly("Venu Gopal", "Karthik Rao");
        // Srinivas: beard trim every 7 days, last 2 days ago; Raju: 1 day ago
        assertThat(names(get("/salon/customers?filter=AWAY", owner))).containsExactly("Abdul Sameer");
        // A day later Mohan is past 60 days
        CLOCK.set(NOW.plus(Duration.ofDays(2)));
        assertThat(names(get("/salon/customers?filter=AWAY", owner))).containsExactly("Abdul Sameer", "Mohan");
        CLOCK.set(NOW);

        // Search: part of the name, any case; the counts follow the search
        Reply search = get("/salon/customers?q=" + enc("  RED "), owner);
        assertThat(names(search)).containsExactly("Srinivas Reddy");
        assertThat(field(field(search.body(), "counts"), "all")).isEqualTo(1);
        Reply none = get("/salon/customers?q=" + enc("Zzz"), owner);
        assertThat(names(none)).isEmpty();
        assertThat(field(none.body(), "counts")).isEqualTo(Map.of("all", 0, "regular", 0, "newCustomer", 0, "away", 0));
        assertThat(field(get("/salon/customers?q=" + enc("x".repeat(61)), owner).body(), "code"))
                .isEqualTo("VALIDATION_FAILED");
        assertThat(field(get("/salon/customers?filter=SOMETIMES", owner).body(), "code")).isNotNull();
    }

    @Test
    void aDeletedAccountShowsWithoutANameOrNumber() {
        UUID gone = person("Gone Soon");
        visit(gone, null, null, daysAgo(3), ravi, haircut);
        jdbc.update("UPDATE users SET name = NULL, phone = NULL, deleted_at = now() WHERE id = ?", gone);
        Map<?, ?> row = (Map<?, ?>) ((List<?>) field(get("/salon/customers", owner).body(), "items")).get(0);
        assertThat(row.get("name")).isNull();
        assertThat(row.get("phone")).isNull();
        assertThat(row.get("visits")).isEqualTo(1);
    }

    @Test
    void theListIsPagedThirtyAtATimeWithoutGapsOrRepeats() {
        // 31 customers; the last two (places 30 and 31) have their last visit at the very same moment, older than
        // everyone else's, so the tie sits across the page end (the id breaks it)
        Instant same = daysAgo(60);
        for (int i = 0; i < 31; i++) {
            visit(person("Customer " + i), null, null, i >= 29 ? same : daysAgo(1 + i), ravi, haircut);
        }
        Reply first = get("/salon/customers", owner);
        List<?> page1 = (List<?>) field(first.body(), "items");
        assertThat(page1).hasSize(30);
        Map<?, ?> next = (Map<?, ?>) field(first.body(), "next");
        assertThat(next).isNotNull();
        Reply second = get("/salon/customers?afterAt=" + enc((String) next.get("afterAt")) + "&afterId="
                + next.get("afterId"), owner);
        List<?> page2 = (List<?>) field(second.body(), "items");
        assertThat(page2).hasSize(1);
        assertThat(field(second.body(), "next")).isNull();
        Set<Object> ids = new HashSet<>();
        page1.forEach(i -> ids.add(field(i, "id")));
        page2.forEach(i -> ids.add(field(i, "id")));
        assertThat(ids).hasSize(31);
        // One of the tie on each page
        assertThat(field(page1.get(29), "lastVisitAt")).isEqualTo(same.toString());
        assertThat(field(page2.get(0), "lastVisitAt")).isEqualTo(same.toString());
        // Exactly one full page: no next
        UUID lastOne = UUID.fromString((String) field(page2.get(0), "id"));
        jdbc.update("DELETE FROM appointment_services WHERE appointment_id = ?", lastOne);
        jdbc.update("DELETE FROM appointment_events WHERE appointment_id = ?", lastOne);
        jdbc.update("DELETE FROM appointments WHERE id = ?", lastOne);
        Reply exactly = get("/salon/customers", owner);
        assertThat((List<?>) field(exactly.body(), "items")).hasSize(30);
        assertThat(field(exactly.body(), "next")).isNull();
        // Half a cursor
        assertThat(field(get("/salon/customers?afterId=" + UUID.randomUUID(), owner).body(), "code"))
                .isEqualTo("VALIDATION_FAILED");
    }

    // ---------- one customer's visits ----------

    @Test
    void aCustomersVisitsNewestFirstWithServicesAndBarberPaged() {
        UUID regular = person("Srinivas Reddy");
        for (int i = 0; i < 32; i++) {
            visit(regular, null, null, daysAgo(1 + i * 3), i % 2 == 0 ? ravi : imran, i % 3 == 0 ? beard : haircut);
        }
        UUID id = UUID.fromString((String) field(((List<?>) field(get("/salon/customers", owner).body(), "items"))
                .get(0), "id"));
        Reply first = get("/salon/customers/" + id + "/visits", owner);
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        Map<?, ?> customer = (Map<?, ?>) field(first.body(), "customer");
        assertThat(customer.get("name")).isEqualTo("Srinivas Reddy");
        assertThat(customer.get("visits")).isEqualTo(32);
        assertThat(customer.get("id")).isEqualTo(id.toString());
        List<?> visits = (List<?>) field(first.body(), "items");
        assertThat(visits).hasSize(30);
        assertThat(field(visits.get(0), "at")).isEqualTo(daysAgo(1).toString());
        assertThat(field(visits.get(0), "services")).isEqualTo(List.of("Beard trim"));
        assertThat(field(visits.get(0), "barber")).isEqualTo("Ravi");
        assertThat(field(visits.get(1), "barber")).isEqualTo("Imran");
        Map<?, ?> next = (Map<?, ?>) field(first.body(), "next");
        Reply second = get("/salon/customers/" + id + "/visits?afterAt=" + enc((String) next.get("afterAt"))
                + "&afterId=" + next.get("afterId"), owner);
        assertThat(field(second.body(), "customer")).as("the customer comes on the first page only").isNull();
        assertThat((List<?>) field(second.body(), "items")).hasSize(2);
        assertThat(field(second.body(), "next")).isNull();
        assertThat(second.text()).doesNotContain("9200000");
    }

    @Test
    void aWalkInByNameOrNumberOpensWithItsOwnVisitsOnly() {
        visit(null, "Raju", null, daysAgo(9), ravi, haircut);
        visit(null, "raju", null, daysAgo(2), imran, beard);
        visit(null, "Raju", "9848012345", daysAgo(1), ravi, haircut);   // a number: another customer
        List<?> items = (List<?>) field(get("/salon/customers", owner).body(), "items");
        Map<?, ?> byNumber = (Map<?, ?>) items.get(0);
        Map<?, ?> byName = (Map<?, ?>) items.get(1);
        assertThat(byNumber.get("phone")).isEqualTo("9848012345");
        Reply nameVisits = get("/salon/customers/" + byName.get("id") + "/visits", owner);
        assertThat((List<?>) field(nameVisits.body(), "items")).hasSize(2);
        assertThat(field(field(nameVisits.body(), "customer"), "phone")).isNull();
        Reply numberVisits = get("/salon/customers/" + byNumber.get("id") + "/visits", owner);
        assertThat((List<?>) field(numberVisits.body(), "items")).hasSize(1);
        assertThat(field(field(numberVisits.body(), "customer"), "phone")).isEqualTo("9848012345");
    }

    @Test
    void anOnlineCustomersNumberIsForTheOwnerOnlyWhileHelpersSeeWalkInsTypedNumbers() {
        UUID customer = person("Srinivas Reddy");
        visit(customer, null, null, daysAgo(2), ravi, haircut);
        visit(null, "Venu Gopal", "9848012345", daysAgo(3), ravi, haircut);
        String number = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, customer);
        assertThat(number).isNotNull();
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");

        List<?> ownerSees = (List<?>) field(get("/salon/customers", owner).body(), "items");
        assertThat(field(ownerSees.get(0), "phone")).as("the owner: the online customer's number").isEqualTo(number);
        assertThat(field(ownerSees.get(1), "phone")).isEqualTo("9848012345");
        Reply helperList = get("/salon/customers", helper);
        assertThat(helperList.status()).as(helperList.text()).isEqualTo(200);
        List<?> helperSees = (List<?>) field(helperList.body(), "items");
        assertThat(field(helperSees.get(0), "kind")).isEqualTo("ONLINE");
        assertThat(field(helperSees.get(0), "phone")).as("a helper: no online customer's number").isNull();
        assertThat(field(helperSees.get(1), "phone")).as("a walk-in's typed number, as today").isEqualTo("9848012345");
        assertThat(helperList.text()).doesNotContain(number);
        // The detail too
        Object ref = field(helperSees.get(0), "id");
        Reply detail = get("/salon/customers/" + ref + "/visits", helper);
        assertThat(detail.status()).as(detail.text()).isEqualTo(200);
        assertThat(field(field(detail.body(), "customer"), "phone")).isNull();
        assertThat(detail.text()).doesNotContain(number);
        assertThat(field(field(get("/salon/customers/" + ref + "/visits", owner).body(), "customer"), "phone"))
                .isEqualTo(number);
        // A barber: nothing
        UUID barberLogin = person("Ravi");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barberLogin, ravi);
        TestData.member(jdbc, salon, barberLogin, "BARBER");
        Reply barberList = get("/salon/customers", barberLogin);
        assertThat(field(barberList.body(), "code")).isEqualTo("NOT_ALLOWED");
        assertThat(barberList.text()).doesNotContain(number).doesNotContain("9848012345");
    }

    @Test
    void onlyTheSalonsOwnerAndHelpersSeeCustomers() {
        UUID customer = person("Srinivas Reddy");
        visit(customer, null, null, daysAgo(2), ravi, haircut);
        UUID ref = UUID.fromString((String) field(((List<?>) field(get("/salon/customers", owner).body(), "items"))
                .get(0), "id"));
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(get("/salon/customers", helper).status()).isEqualTo(200);
        assertThat(get("/salon/customers/" + ref + "/visits", helper).status()).isEqualTo(200);
        // A barber: as for Bookings → History and Ratings
        UUID barberLogin = person("Ravi");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barberLogin, ravi);
        TestData.member(jdbc, salon, barberLogin, "BARBER");
        assertThat(field(get("/salon/customers", barberLogin).body(), "code")).isEqualTo("NOT_ALLOWED");
        assertThat(field(get("/salon/customers/" + ref + "/visits", barberLogin).body(), "code"))
                .isEqualTo("NOT_ALLOWED");
        // Another salon's owner can't open this salon's customer, and doesn't see them in his own list
        UUID otherOwner = person("Other Owner");
        TestData.salon(jdbc, UUID.randomUUID(), otherOwner);
        Reply foreign = get("/salon/customers/" + ref + "/visits", otherOwner);
        assertThat(foreign.status()).isEqualTo(404);
        assertThat(field(foreign.body(), "code")).isEqualTo("CUSTOMER_NOT_FOUND");
        assertThat((List<?>) field(get("/salon/customers", otherOwner).body(), "items")).isEmpty();
        // An id that is no customer's: a no-show, an unnamed walk-in, nobody's
        UUID noShow = appointment(salon, customer, null, daysAgo(4), ravi, "NO_SHOW", haircut);
        assertThat(field(get("/salon/customers/" + noShow + "/visits", owner).body(), "code"))
                .isEqualTo("CUSTOMER_NOT_FOUND");
        UUID unnamed = visit(null, null, null, daysAgo(1), ravi, haircut);
        assertThat(get("/salon/customers/" + unnamed + "/visits", owner).status()).isEqualTo(404);
        assertThat(get("/salon/customers/" + UUID.randomUUID() + "/visits", owner).status()).isEqualTo(404);
        // Signed out
        assertThat(get("/salon/customers", null).status()).isEqualTo(401);
    }

    @Test
    void aBurstOfReadsIsHeldAtSixtyAMinute() {
        for (int i = 0; i < 60; i++) {
            assertThat(get("/salon/customers", owner).status()).isEqualTo(200);
        }
        Reply over = get("/salon/customers", owner);
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(field(over.body(), "message"))
                .isEqualTo("Too many customer pages at once. Wait a few seconds and try again.");
        assertThat(Integer.parseInt(over.retryAfter())).isBetween(1, 60);
    }

    // ---------- walk-ins' numbers ----------

    @Test
    void aWalkInKeepsTheNumberAndTheWhatsAppYesWithWhenAndWho() {
        Reply added = walkIn(Map.of("name", "Venu", "phone", "+91 98480 12345", "whatsappOk", true,
                "waWords", "2026-12-17"));
        UUID id = id(added);
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM walk_in_contacts WHERE appointment_id = ?", id);
        assertThat(row.get("phone")).isEqualTo("9848012345");
        assertThat(row.get("whatsapp_ok")).isEqualTo(true);
        assertThat(((Timestamp) row.get("whatsapp_ok_at")).toInstant()).isEqualTo(NOW);
        assertThat(row.get("whatsapp_ok_by")).isEqualTo(owner);
        assertThat(row.get("shop_id")).isEqualTo(salon);
        // The number isn't on the day board's answer (only on Customers)
        assertThat(added.text()).doesNotContain("9848012345");

        // A number without the yes
        UUID plain = id(walkIn(Map.of("phone", "09848011111")));
        Map<String, Object> noYes = jdbc.queryForMap("SELECT * FROM walk_in_contacts WHERE appointment_id = ?", plain);
        assertThat(noYes.get("whatsapp_ok")).isEqualTo(false);
        assertThat(noYes.get("whatsapp_ok_at")).isNull();
        assertThat(noYes.get("whatsapp_ok_by")).isNull();
        // No number: no row
        UUID none = id(walkIn(Map.of("name", "Raju")));
        assertThat(count("walk_in_contacts WHERE appointment_id = '" + none + "'")).isZero();
    }

    @Test
    void aWrongNumberOrAYesWithoutANumberAddsNothing() {
        int before = count("appointments");
        Reply wrong = walkIn(Map.of("phone", "12345"));
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(field(wrong.body(), "code")).isEqualTo("INVALID_PHONE");
        assertThat(wrong.text()).doesNotContain("12345");
        Reply landline = walkIn(Map.of("phone", "0402345678"));
        assertThat(field(landline.body(), "code")).isEqualTo("INVALID_PHONE");
        Reply yesAlone = walkIn(Map.of("whatsappOk", true));
        assertThat(yesAlone.status()).isEqualTo(400);
        assertThat(field(field(yesAlone.body(), "details"), "whatsappOk")).isNotNull();
        assertThat(count("appointments")).isEqualTo(before);
        assertThat(count("walk_in_contacts")).isZero();
    }

    @Test
    void theSameWalkInSentTwiceKeepsOneNumber() {
        UUID key = UUID.randomUUID();
        Map<String, Object> body = walkInBody(Map.of("phone", "9848012345", "whatsappOk", true,
                "waWords", "2026-12-17"));
        Reply first = call(HttpMethod.POST, "/salon/walk-ins", body, owner, key);
        Reply again = call(HttpMethod.POST, "/salon/walk-ins", body, owner, key);
        assertThat(id(again)).isEqualTo(id(first));
        assertThat(count("walk_in_contacts")).isEqualTo(1);
    }

    @Test
    void aClosedSalonsWalkInNumbersGoToTheLockedCopy() {
        UUID visit = visit(null, "Venu", "9848012345", daysAgo(3), ravi, haircut);
        // With the number (M10): its birthday, its come-back row and a message waiting for it
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, '9848012345', 7, 14, ?, ?)", salon, owner, Timestamp.from(NOW));
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "VALUES (?, ?, '9848012345', ?, ?)", visit, salon, Timestamp.from(daysAgo(3)),
                Timestamp.from(NOW.plus(Duration.ofDays(18))));
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                + "status, created_at, updated_at) VALUES (?, ?, '9848012345', 'COME_BACK', ?, 'en', "
                + "ARRAY['Haircut'], ?, 'WAITING', ?, ?)", UUID.randomUUID(), salon, visit,
                Timestamp.from(NOW.plus(Duration.ofDays(18))), Timestamp.from(NOW), Timestamp.from(NOW));
        jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at) "
                + "VALUES (?, ?, 'P9848012345', DATE '2026-12-13', ?)", visit, salon, Timestamp.from(NOW));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at, appointment_id, "
                + "off_paise, used_at) VALUES (?, ?, 'P9848012345', 50, 'USED', ?, ?, 7500, ?)", UUID.randomUUID(),
                salon, Timestamp.from(NOW), visit, Timestamp.from(NOW));
        jdbc.update("INSERT INTO birthday_sent (shop_id, who, year, sent_at) VALUES (?, 'P9848012345', 2026, ?)",
                salon, Timestamp.from(NOW));
        Map<String, Object> kept = new HashMap<>();
        tx.executeWithoutResult(s -> shopListeners.forEach(l -> kept.putAll(l.retiring(salon, NOW))));
        assertThat(kept.get("walkInPhones").toString()).contains("9848012345");
        assertThat(kept.get("walkInBirthdays").toString()).contains("9848012345");
        assertThat(count("loyalty_visits")).isZero();
        assertThat(count("loyalty_rewards WHERE who LIKE 'P%'")).isZero();
        assertThat(count("walk_in_contacts")).isZero();
        assertThat(count("walk_in_birthdays")).isZero();
        assertThat(count("walk_in_follow_ups")).isZero();
        // Its messages go whatever their status (their values hold names), with when each number was wished (P2)
        assertThat(count("whatsapp_messages")).isZero();
        assertThat(count("birthday_sent")).isZero();
        // The walk-in's name goes from the visit, kept in the locked copy with the number (P1)
        assertThat(kept.get("walkInPhones").toString()).contains("Venu");
        assertThat(jdbc.queryForObject("SELECT guest_name FROM appointments WHERE id = ?", String.class, visit))
                .isNull();
        // With neither number nor name the visit is only counted, as any walk-in without them
        Object list = get("/salon/customers", owner).body();
        assertThat((List<?>) field(list, "items")).isEmpty();
        assertThat(field(list, "unnamedWalkInVisits")).isEqualTo(1);
    }


    // ---------- the rules at their edges ----------

    @Test
    void theShortestComeBackIntervalOfTheUsualServicesDecidesHaventComeLately() {
        // Haircut (21 days) and Beard trim (7): the 7 counts, so 10 days is too long
        UUID both = person("Both Services");
        visit(both, null, null, daysAgo(40), ravi, haircut, beard);
        visit(both, null, null, NOW.minus(Duration.ofDays(10)), ravi, haircut, beard);
        // Haircut only: 10 days is fine
        UUID haircutOnly = person("Haircut Only");
        visit(haircutOnly, null, null, NOW.minus(Duration.ofDays(10)), ravi, haircut);
        // Head massage only (no interval): 60 days, to the hour
        UUID justOver = person("Just Over");
        visit(justOver, null, null, NOW.minus(Duration.ofDays(60)).minus(Duration.ofHours(1)), ravi, massage);
        UUID justUnder = person("Just Under");
        visit(justUnder, null, null, NOW.minus(Duration.ofDays(60)).plus(Duration.ofHours(1)), ravi, massage);
        // New: a first visit 29 days 23 hours ago is new, 30 days 1 hour ago isn't (head massage: no interval, so
        // neither is away)
        UUID new29 = person("First 29");
        visit(new29, null, null, NOW.minus(Duration.ofDays(29)).minus(Duration.ofHours(23)), ravi, massage);
        UUID old31 = person("First 31");
        visit(old31, null, null, NOW.minus(Duration.ofDays(30)).plus(Duration.ofHours(-1)), ravi, massage);

        assertThat(names(get("/salon/customers?filter=AWAY", owner))).containsExactlyInAnyOrder("Both Services", "Just Over");
        assertThat(names(get("/salon/customers?filter=NEW", owner))).containsExactlyInAnyOrder("Haircut Only", "First 29");
    }

    // ---------- walk-ins' numbers: the yes, cancelling, the purge, a retried request ----------

    @Test
    void onlyTheLatestWalkInWithANumberSaysWhetherItMayBeRemindedOnWhatsApp() {
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isFalse();
        id(walkIn(Map.of("phone", "9848012345", "whatsappOk", true, "waWords", "2026-12-17")));
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isTrue();
        // A later visit that leaves the tick out (W12: not shown for a number with a yes) keeps the yes
        CLOCK.set(NOW.plus(Duration.ofMinutes(40)));
        id(walkIn(Map.of("phone", "9848012345")));
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isTrue();
        // The tick taken off (whatsappOk false): a no from then on
        CLOCK.set(NOW.plus(Duration.ofMinutes(60)));
        id(walkIn(Map.of("phone", "9848012345", "whatsappOk", false)));
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isFalse();
        // Ticked again later: yes again
        CLOCK.set(NOW.plus(Duration.ofMinutes(80)));
        id(walkIn(Map.of("phone", "9848012345", "whatsappOk", true, "waWords", "2026-12-17")));
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isTrue();
        // Another salon never sees this salon's yes
        assertThat(customerStore.whatsAppYes(UUID.randomUUID(), "9848012345")).isFalse();
    }

    @Test
    void aCancelledWalkInTakesItsNumberWithIt() {
        UUID id = id(walkIn(Map.of("phone", "9848012345", "whatsappOk", true, "waWords", "2026-12-17",
                "name", "Venu")));
        assertThat(count("walk_in_contacts")).isEqualTo(1);
        Reply cancelled = post("/salon/appointments/" + id + "/cancel", Map.of("reason", "Added by mistake"), owner);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(200);
        assertThat(count("walk_in_contacts")).isZero();
        // Pooja's G3: the name typed with it goes with the number
        assertThat(jdbc.queryForObject("SELECT guest_name FROM appointments WHERE id = ?", String.class, id)).isNull();
    }

    @Test
    void numbersOfWalkInsThatNeverBecameAVisitGoOnceTheirDayIsOver() {
        Instant yesterday = NOW.minus(Duration.ofDays(1));
        UUID noShow = appointment(salon, null, "Venu", yesterday, ravi, "NO_SHOW", haircut);
        UUID done = appointment(salon, null, "Raju", yesterday, ravi, "COMPLETED", haircut);
        UUID today = appointment(salon, null, "Ravi K", NOW.plus(Duration.ofHours(2)), ravi, "CONFIRMED", haircut);
        for (UUID a : List.of(noShow, done, today)) {
            jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, "
                    + "created_at) VALUES (?, ?, '9848012345', false, ?, ?)", a, salon, owner,
                    Timestamp.from(yesterday));
        }
        assertThat(purge.runOnce()).isEqualTo(1);
        assertThat(count("walk_in_contacts WHERE appointment_id = '" + noShow + "'")).isZero();
        assertThat(count("walk_in_contacts WHERE appointment_id = '" + done + "'")).isEqualTo(1);
        assertThat(count("walk_in_contacts WHERE appointment_id = '" + today + "'")).isEqualTo(1);
        // Pooja's G3: the no-show's name goes with its number; the visit's and today's stay
        assertThat(jdbc.queryForList("SELECT guest_name FROM appointments WHERE id IN (?, ?, ?) ORDER BY guest_name",
                String.class, noShow, done, today)).containsExactly("Raju", "Ravi K", null);
        assertThat(purge.runOnce()).isZero();
    }

    @Test
    void theSameKeyWithAnotherNumberOrYesIsAnotherRequest() {
        UUID key = UUID.randomUUID();
        Reply first = call(HttpMethod.POST, "/salon/walk-ins", walkInBody(Map.of("phone", "9848012345")), owner, key);
        id(first);
        for (Map<String, Object> other : List.<Map<String, Object>>of(Map.of("phone", "9848011111"),
                Map.of("phone", "9848012345", "whatsappOk", true, "waWords", "2026-12-17"), Map.of())) {
            Reply again = call(HttpMethod.POST, "/salon/walk-ins", walkInBody(other), owner, key);
            assertThat(field(again.body(), "code")).as(other.toString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        }
        assertThat(count("walk_in_contacts")).isEqualTo(1);
    }


    @Test
    void aWalkInStillInTheChairPastMidnightKeepsItsNumber() {
        // Started 23:40 India time on 15 Dec, still in the chair when the purge runs at 00:10 on 16 Dec
        Instant started = Instant.parse("2026-12-15T18:10:00Z");
        CLOCK.set(Instant.parse("2026-12-15T18:40:00Z"));
        UUID inChair = appointment(salon, null, "Venu", started, ravi, "IN_SERVICE", haircut);
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, '9848012345', false, ?, ?)", inChair, salon, owner, Timestamp.from(started));
        assertThat(purge.runOnce()).isZero();
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE id = ?", inChair);
        assertThat(purge.runOnce()).isZero();
        assertThat(count("walk_in_contacts")).isEqualTo(1);
    }

    @Test
    void deletingANoNeverBringsBackAnOlderYes() {
        // A yes at one visit, then a later visit with the number and the tick taken off (a no), which the salon
        // cancels
        id(walkIn(Map.of("phone", "9848012345", "whatsappOk", true, "waWords", "2026-12-17")));
        CLOCK.set(NOW.plus(Duration.ofMinutes(40)));
        UUID no = id(walkIn(Map.of("phone", "9848012345", "whatsappOk", false)));
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isFalse();
        Reply cancelled = post("/salon/appointments/" + no + "/cancel", Map.of("reason", "Added by mistake"), owner);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(200);
        // The no is gone, and it took the older yes with it: still no
        assertThat(count("walk_in_contacts")).isEqualTo(1);
        assertThat(customerStore.whatsAppYes(salon, "9848012345")).isFalse();
        assertThat(count("walk_in_contacts WHERE whatsapp_ok_at IS NULL AND whatsapp_ok_by IS NULL")).isEqualTo(1);

        // The same through the purge: a yes, then a no-show with no tick
        UUID yes = appointment(salon, null, "Raju", NOW.minus(Duration.ofDays(20)), ravi, "COMPLETED", haircut);
        UUID noShow = appointment(salon, null, "Raju", NOW.minus(Duration.ofDays(1)), ravi, "NO_SHOW", haircut);
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, whatsapp_ok_at, "
                + "whatsapp_ok_by, created_by, created_at) VALUES (?, ?, '9848011111', true, ?, ?, ?, ?)", yes, salon,
                Timestamp.from(NOW.minus(Duration.ofDays(20))), owner, owner, Timestamp.from(NOW.minus(Duration.ofDays(20))));
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, '9848011111', false, ?, ?)", noShow, salon, owner,
                Timestamp.from(NOW.minus(Duration.ofDays(1))));
        assertThat(purge.runOnce()).isEqualTo(1);
        assertThat(customerStore.whatsAppYes(salon, "9848011111")).isFalse();
        // A yes that is deleted leaves the older rows as they were (only a no takes a yes back)
    }

    @Test
    void theStoreReadsAnOnlineCustomersNumberInTheListAndForOne() {
        UUID srinivas = person("Srinivas Reddy");
        visit(srinivas, null, null, daysAgo(2), ravi, haircut);
        String phone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, srinivas);
        CustomerStore.Customer shown = customerStore.page(salon, NOW, null, CustomerFilter.ALL, null, null, 31, false)
                .items().get(0);
        assertThat(shown.userPhone()).isEqualTo(phone);
        CustomerStore.Key key = customerStore.key(salon, shown.id()).orElseThrow();
        assertThat(customerStore.one(salon, key, NOW).orElseThrow().userPhone()).isEqualTo(phone);
    }

    @Test
    void aClosedSalonsNumbersLoseTheirFirstNoticeRecordsThoughTheirMessagesAreLongGone() {
        // N4 (re-check panel): two numbers that got their first message months ago (those messages went after 90
        // days), one also held by another salon
        visit(null, null, "9848055555", daysAgo(200), ravi, haircut);
        visit(null, null, "9848066666", daysAgo(200), ravi, haircut);
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, '9848066666', false, ?, ?)", UUID.randomUUID(), UUID.randomUUID(), owner,
                Timestamp.from(daysAgo(5)));
        for (String n : List.of("9848055555", "9848066666")) {
            jdbc.update("INSERT INTO whatsapp_noticed (phone, noticed_at) VALUES (?, ?)", n,
                    Timestamp.from(daysAgo(190)));
        }
        assertThat(count("whatsapp_messages")).isZero();
        tx.executeWithoutResult(s -> shopListeners.forEach(l -> l.retiring(salon, NOW)));
        // M10: found from the numbers the salon held, not from its messages
        assertThat(count("whatsapp_noticed WHERE phone = '9848055555'")).isZero();
        assertThat(count("whatsapp_noticed WHERE phone = '9848066666'")).as("another salon holds it").isEqualTo(1);
    }

    // ---------- helpers ----------

    private static Instant daysAgo(int days) {
        return NOW.minus(Duration.ofDays(days)).minus(Duration.ofHours(1));
    }

    /** A completed visit at this salon; a walk-in (customer null) with this name and number. Returns its id. */
    private UUID visit(UUID customer, String guestName, String phone, Instant at, UUID staff, UUID... services) {
        UUID id = appointment(salon, customer, guestName, at, staff, "COMPLETED", services);
        if (phone != null) {
            jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, "
                    + "created_at) VALUES (?, ?, ?, false, ?, ?)", id, salon, phone, owner, Timestamp.from(at));
        }
        return id;
    }

    private UUID appointment(UUID shop, UUID customer, String guestName, Instant at, UUID staff, String status,
                             UUID... services) {
        UUID id = UUID.randomUUID();
        boolean booking = customer != null;
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, guest_name, "
                        + "start_code, starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, shop, staff, booking ? "BOOKING" : "WALK_IN", customer,
                booking ? String.format("T%07d", ++bookingNumbers) : null, guestName, booking ? "1234" : null,
                Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), status,
                booking ? customer : owner, Timestamp.from(at), Timestamp.from(at));
        int position = 0;
        for (UUID s : services) {
            String name = jdbc.queryForObject("SELECT name FROM salon_services WHERE id = ?", String.class, s);
            jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                    + "price_paise, price_is_from) VALUES (?, ?, ?, ?, 30, 15000, false)", id, position++, s, name);
        }
        return id;
    }

    private Reply walkIn(Map<String, Object> extra) {
        return call(HttpMethod.POST, "/salon/walk-ins", walkInBody(extra), owner, UUID.randomUUID());
    }

    private Map<String, Object> walkInBody(Map<String, Object> extra) {
        // Ravi is free now (nothing on his day); each walk-in is finished before the next so he stays free
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE status = 'IN_SERVICE'");
        Map<String, Object> body = new HashMap<>(extra);
        body.put("serviceIds", List.of(haircut));
        body.put("staffId", ravi.toString());
        return body;
    }

    private List<Object> names(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return ((List<?>) field(r.body(), "items")).stream().map(i -> field(i, "name")).toList();
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private UUID barber(String name) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0,
                "serviceIds", List.of(haircut, beard, massage)), owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", "08:00", "end", "22:00"));
        }
        Reply h = put("/salon/staff/" + id + "/hours", Map.of("version", field(s.body(), "version"), "hours", hours),
                owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        return id;
    }

    private static List<Map<String, Object>> week() {
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(Map.of("weekday", d, "open", "08:00", "close", "22:00"));
        }
        return days;
    }

    private static Map<String, Object> service(String name, int minutes, long paise, Integer returnAfterDays) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("durationMinutes", minutes);
        body.put("pricePaise", paise);
        body.put("returnAfterDays", returnAfterDays);
        return body;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        return jwt.issue(new AuthPrincipal(who, null, null, false), sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who, null);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who, null);
    }

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who, null);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who, UUID key) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path)).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
            }
            if (key != null) {
                h.set("Idempotency-Key", key.toString());
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private String base() {
        return "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1";
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text, res.getHeaders().getFirst("Retry-After"));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) field(r.body(), "id"));
    }

    private record Reply(int status, Object body, String text, String retryAfter) {
    }
}
