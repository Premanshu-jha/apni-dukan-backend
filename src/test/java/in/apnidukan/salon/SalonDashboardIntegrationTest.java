package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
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
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Dashboard (GET /salon/dashboard and /status) end to end against real Postgres and Redis, with the setting on.
 *
 * "Now" is Wednesday 16 Dec 2026, 12:00 in India: this week is Monday 14 to Sunday 20 Dec. The salon was approved on
 * 1 May 2026 (unless a test says otherwise) and is open 8 AM to 10 PM every day. It offers Haircut (come back after
 * 21 days), Beard trim (7 days) and Head massage (0: none); Ravi and Imran are its barbers. Visits are written straight
 * into the tables (as the automatic end leaves them), each service at ₹150, so every number can be set up exactly.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonDashboardIntegrationTest.Fakes.class})
class SalonDashboardIntegrationTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final LocalDate TODAY = LocalDate.of(2026, 12, 16);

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
        approved(LocalDate.of(2026, 5, 1));
        haircut = id(post("/salon/services", service("Haircut", 21), owner));
        beard = id(post("/salon/services", service("Beard trim", 7), owner));
        massage = id(post("/salon/services", service("Head massage", 0), owner));
        Reply hours = put("/salon/hours", Map.of("days", week()), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        ravi = barber("Ravi");
        imran = barber("Imran");
    }

    // ---------- who sees it ----------

    @Test
    void onlyTheOwnerHasTheTabAndTheDashboard() {
        Reply status = get("/salon/dashboard/status", owner);
        assertThat(status.status()).as(status.text()).isEqualTo(200);
        assertThat(status.body()).isEqualTo(Map.of("enabled", true, "plan", "START"));
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(field(get("/salon/dashboard/status", helper).body(), "enabled")).isEqualTo(false);
        Reply helperReads = get("/salon/dashboard", helper);
        assertThat(helperReads.status()).isEqualTo(403);
        assertThat(field(helperReads.body(), "code")).isEqualTo("NOT_ALLOWED");
        UUID barberLogin = person("Ravi");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barberLogin, ravi);
        TestData.member(jdbc, salon, barberLogin, "BARBER");
        assertThat(field(get("/salon/dashboard", barberLogin).body(), "code")).isEqualTo("NOT_ALLOWED");
        assertThat(get("/salon/dashboard", null).status()).isEqualTo(401);
        assertThat(get("/salon/dashboard/status", null).status()).isEqualTo(401);
    }

    @Test
    void theDefaultPlanSendsVisitsAndBusyHoursOnly() {
        visit(person("Srinivas"), null, null, ist(TODAY, 9), ravi, haircut);
        Reply r = get("/salon/dashboard", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(field(r.body(), "plan")).isEqualTo("START");
        assertThat(field(r.body(), "approvedOn")).isEqualTo("2026-05-01");
        assertThat(field(r.body(), "hasAny")).isEqualTo(true);
        assertThat(field(r.body(), "visits")).isNotNull();
        assertThat(field(r.body(), "busy")).isNotNull();
        for (String section : new String[] {"customers", "due", "back", "income", "month"}) {
            assertThat(field(r.body(), section)).as(section).isNull();
        }
    }

    // ---------- Visits ----------

    @Test
    void thisWeeksVisitsCountDoneBookedAndClosedDays() {
        UUID a = person("Anil");
        visit(a, null, null, ist(LocalDate.of(2026, 12, 14), 10), ravi, haircut);
        visit(null, "Raju", null, ist(LocalDate.of(2026, 12, 14), 15), ravi, beard);
        visit(null, null, null, ist(LocalDate.of(2026, 12, 15), 11), imran, haircut);
        appointment(salon, a, null, ist(LocalDate.of(2026, 12, 15), 12), ravi, "NO_SHOW", haircut);
        appointment(salon, a, null, ist(LocalDate.of(2026, 12, 15), 13), ravi, "CANCELLED_BY_CUSTOMER", haircut);
        // Today: one done, one still to come, one whose time is over but isn't marked yet (not "booked")
        visit(null, "Venu", null, ist(TODAY, 9), ravi, haircut);
        appointment(salon, a, null, ist(TODAY, 15), ravi, "CONFIRMED", haircut);
        appointment(salon, null, "Kept for later", ist(TODAY, 11), imran, "CONFIRMED", haircut);
        appointment(salon, person("Bala"), null, ist(LocalDate.of(2026, 12, 17), 10), ravi, "CONFIRMED", haircut);
        appointment(salon, null, "Later", ist(LocalDate.of(2026, 12, 17), 10), imran, "CONFIRMED", beard);
        // Friday a closed day, Saturday under a "Closed" block, Sunday the weekly off
        jdbc.update("INSERT INTO salon_closed_days (id, shop_id, day, starts_at, ends_at, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, now())", UUID.randomUUID(), salon, LocalDate.of(2026, 12, 18),
                Timestamp.from(ist(LocalDate.of(2026, 12, 18), 0)), Timestamp.from(ist(LocalDate.of(2026, 12, 19), 0)),
                owner);
        closedBlock(LocalDate.of(2026, 12, 19));
        jdbc.update("DELETE FROM salon_hours WHERE shop_id = ? AND weekday = 7", salon);
        // Another salon's visit on Monday
        UUID otherOwner = person("Other Owner");
        UUID otherSalon = UUID.randomUUID();
        TestData.salon(jdbc, otherSalon, otherOwner);
        UUID otherBarber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Other', true, 0, now(), now())", otherBarber, otherSalon);
        appointment(otherSalon, a, null, ist(LocalDate.of(2026, 12, 14), 11), otherBarber, "COMPLETED");

        Object visits = field(dashboard("").body(), "visits");
        assertThat(field(visits, "week")).isEqualTo("2026-12-14");
        assertThat(field(visits, "thisWeek")).isEqualTo("2026-12-14");
        assertThat(field(visits, "earliestWeek")).isEqualTo("2026-09-21");
        List<?> days = (List<?>) field(visits, "days");
        assertThat(days).hasSize(7);
        assertThat(days.get(0)).isEqualTo(day("2026-12-14", 2, 0, false, false));
        assertThat(days.get(1)).isEqualTo(day("2026-12-15", 1, 0, false, false));
        assertThat(days.get(2)).isEqualTo(day("2026-12-16", 1, 1, false, false));
        assertThat(days.get(3)).isEqualTo(day("2026-12-17", 0, 2, false, false));
        assertThat(days.get(4)).isEqualTo(day("2026-12-18", 0, 0, true, false));
        assertThat(days.get(5)).isEqualTo(day("2026-12-19", 0, 0, true, false));
        assertThat(days.get(6)).isEqualTo(day("2026-12-20", 0, 0, true, false));
    }

    @Test
    void thisWeekIsReadFreshWhileTheHeavierSectionsAreKeptFiveMinutes() {
        plan("GROW");
        visit(person("Anil"), null, null, ist(LocalDate.of(2026, 12, 14), 10), ravi, haircut);
        Reply first = dashboard("");
        assertThat(((Map<?, ?>) ((List<?>) field(field(first.body(), "visits"), "days")).get(2)).get("done"))
                .isEqualTo(0);
        assertThat(field(field(first.body(), "customers"), "total")).isEqualTo(1);
        // A walk-in done a moment ago
        visit(null, "Raju", null, ist(TODAY, 11), ravi, haircut);
        Reply second = dashboard("");
        assertThat(((Map<?, ?>) ((List<?>) field(field(second.body(), "visits"), "days")).get(2)).get("done"))
                .as("this week's Visits is never cached").isEqualTo(1);
        assertThat(field(field(second.body(), "customers"), "total")).as("kept 5 minutes").isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertThat(field(field(dashboard("").body(), "customers"), "total")).isEqualTo(2);
    }

    @Test
    void anEarlierWeekAndWhereThePagerStops() {
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approved(LocalDate.of(2026, 11, 4));   // a Wednesday
        visit(person("Anil"), null, null, ist(LocalDate.of(2026, 12, 7), 10), ravi, haircut);
        visit(null, "Raju", null, ist(LocalDate.of(2026, 12, 9), 10), ravi, haircut);
        appointment(salon, person("Bala"), null, ist(TODAY, 15), ravi, "CONFIRMED", haircut);

        Object lastWeek = field(dashboard("?week=2026-12-07").body(), "visits");
        assertThat(field(lastWeek, "week")).isEqualTo("2026-12-07");
        assertThat(field(lastWeek, "earliestWeek")).isEqualTo("2026-11-02");
        List<?> days = (List<?>) field(lastWeek, "days");
        assertThat(days.get(0)).isEqualTo(day("2026-12-07", 1, 0, false, false));
        assertThat(days.get(2)).isEqualTo(day("2026-12-09", 1, 0, false, false));
        // The furthest week back: the days before approval
        List<?> first = (List<?>) field(field(dashboard("?week=2026-11-02").body(), "visits"), "days");
        assertThat(first.get(0)).isEqualTo(day("2026-11-02", 0, 0, false, true));
        assertThat(first.get(1)).isEqualTo(day("2026-11-03", 0, 0, false, true));
        assertThat(first.get(2)).isEqualTo(day("2026-11-04", 0, 0, false, false));
        for (String wrong : new String[] {"2026-10-26", "2026-12-21", "2026-12-15", "last"}) {
            Reply r = dashboard("?week=" + wrong);
            assertThat(r.status()).as(wrong).isEqualTo(400);
            assertThat(field(r.body(), "code")).isEqualTo("VALIDATION_FAILED");
            assertThat(field(r.body(), "details")).asString().contains("week");
        }
    }

    /**
     * The weekly hours keep no history, so a past week is never marked closed by today's weekly off: Sunday became the
     * weekly off now, and last weeks' Sundays show their visits as they were. Dated closed days still count.
     */
    @Test
    void aPastWeekIsNeverClosedByTodaysWeeklyOff() {
        jdbc.update("DELETE FROM salon_hours WHERE shop_id = ? AND weekday = 7", salon);
        visit(null, "Raju", null, ist(LocalDate.of(2026, 12, 6), 11), ravi, haircut);   // a Sunday, open then
        LocalDate thursday = LocalDate.of(2026, 12, 3);
        jdbc.update("INSERT INTO salon_closed_days (id, shop_id, day, starts_at, ends_at, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, now())", UUID.randomUUID(), salon, thursday,
                Timestamp.from(ist(thursday, 0)), Timestamp.from(ist(thursday.plusDays(1), 0)), owner);

        List<?> past = (List<?>) field(field(dashboard("?week=2026-11-30").body(), "visits"), "days");
        assertThat(past.get(3)).as("a dated closed day").isEqualTo(day("2026-12-03", 0, 0, true, false));
        assertThat(past.get(6)).as("today's weekly off, but open then").isEqualTo(day("2026-12-06", 1, 0, false, false));
        List<?> before = (List<?>) field(field(dashboard("?week=2026-11-23").body(), "visits"), "days");
        assertThat(before.get(6)).as("nothing that Sunday: 0, not Closed").isEqualTo(day("2026-11-29", 0, 0, false, false));
        List<?> now = (List<?>) field(field(dashboard("").body(), "visits"), "days");
        assertThat(now.get(6)).as("this week: the weekly off").isEqualTo(day("2026-12-20", 0, 0, true, false));
    }

    /** India days and months: 11:50 PM stays on its day and month, 12:10 AM is the next one's. */
    @Test
    void aVisitNearMidnightInIndiaCountsOnItsIndiaDayAndMonth() {
        plan("PRO");
        visit(null, "Late", null, at(LocalDate.of(2026, 12, 15), 23, 50), ravi, haircut);    // 18:20 UTC
        visit(null, "Early", null, at(TODAY, 0, 10), ravi, haircut);                          // 18:40 UTC the day before
        visit(null, "November", null, at(LocalDate.of(2026, 11, 30), 23, 50), ravi, haircut);
        visit(null, "December", null, at(LocalDate.of(2026, 12, 1), 0, 10), ravi, haircut);
        Map<?, ?> body = (Map<?, ?>) dashboard("").body();
        List<?> days = (List<?>) field(body.get("visits"), "days");
        assertThat(days.get(0)).isEqualTo(day("2026-12-14", 0, 0, false, false));
        assertThat(days.get(1)).isEqualTo(day("2026-12-15", 1, 0, false, false));
        assertThat(days.get(2)).isEqualTo(day("2026-12-16", 1, 0, false, false));
        List<?> lastWeek = (List<?>) field(field(dashboard("?week=2026-11-30").body(), "visits"), "days");
        assertThat(lastWeek.get(0)).isEqualTo(day("2026-11-30", 1, 0, false, false));
        assertThat(lastWeek.get(1)).isEqualTo(day("2026-12-01", 1, 0, false, false));
        assertThat(field(body.get("income"), "months")).isEqualTo(List.of(
                incomeMonth("2026-07", 0, false), incomeMonth("2026-08", 0, false),
                incomeMonth("2026-09", 0, false), incomeMonth("2026-10", 0, false),
                incomeMonth("2026-11", 15000, false), incomeMonth("2026-12", 45000, true)));
    }

    /** The week of 28 Dec 2026 to 3 Jan 2027, this week and then last week; the months across the year. */
    @Test
    void aWeekAcrossTheNewYear() {
        plan("PRO");
        CLOCK.set(Instant.parse("2026-12-30T06:30:00Z"));   // Wednesday 30 Dec, 12:00 in India
        visit(null, "Old year", null, at(LocalDate.of(2026, 12, 31), 23, 30), ravi, haircut);
        visit(null, "New year", null, at(LocalDate.of(2027, 1, 1), 0, 30), ravi, haircut);
        appointment(salon, person("Bala"), null, ist(LocalDate.of(2027, 1, 2), 10), ravi, "CONFIRMED", haircut);
        Object visits = field(dashboard("").body(), "visits");
        assertThat(field(visits, "week")).isEqualTo("2026-12-28");
        List<?> days = (List<?>) field(visits, "days");
        assertThat(days.get(3)).isEqualTo(day("2026-12-31", 1, 0, false, false));
        assertThat(days.get(4)).isEqualTo(day("2027-01-01", 1, 0, false, false));
        assertThat(days.get(5)).isEqualTo(day("2027-01-02", 0, 1, false, false));
        assertThat(days.get(6)).isEqualTo(day("2027-01-03", 0, 0, false, false));

        CLOCK.set(Instant.parse("2027-01-06T06:30:00Z"));   // a week on
        Map<?, ?> later = (Map<?, ?>) dashboard("?week=2026-12-28&month=2026-12").body();
        assertThat(field(later.get("visits"), "thisWeek")).isEqualTo("2027-01-04");
        List<?> then = (List<?>) field(later.get("visits"), "days");
        assertThat(then.get(3)).isEqualTo(day("2026-12-31", 1, 0, false, false));
        assertThat(then.get(4)).isEqualTo(day("2027-01-01", 1, 0, false, false));
        assertThat(then.get(5)).as("a past week shows no booked").isEqualTo(day("2027-01-02", 0, 0, false, false));
        assertThat(field(later.get("month"), "month")).isEqualTo("2026-12");
        assertThat(field(later.get("month"), "thisMonth")).isEqualTo("2027-01");
        assertThat(field(later.get("income"), "months")).isEqualTo(List.of(
                incomeMonth("2026-08", 0, false), incomeMonth("2026-09", 0, false),
                incomeMonth("2026-10", 0, false), incomeMonth("2026-11", 0, false),
                incomeMonth("2026-12", 15000, false), incomeMonth("2027-01", 15000, true)));
    }

    // ---------- Busy hours ----------

    /**
     * Every day from 16 Nov to 13 Dec: visits starting at 10, 11, 3 PM and 7 PM, and on Saturdays 2 more at 6 PM.
     * Tuesday 8 Dec is a closed day (nothing on it), so Tuesday counts 10 Nov instead. Monday 9 Nov is a 5th Monday:
     * not counted. Returns the visits that count.
     */
    private int fourWeeksOfVisits(LocalDate approvedOn) {
        LocalDate closed = LocalDate.of(2026, 12, 8);
        jdbc.update("INSERT INTO salon_closed_days (id, shop_id, day, starts_at, ends_at, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, now())", UUID.randomUUID(), salon, closed,
                Timestamp.from(ist(closed, 0)), Timestamp.from(ist(closed.plusDays(1), 0)), owner);
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = LocalDate.of(2026, 11, 16); d.isBefore(LocalDate.of(2026, 12, 14)); d = d.plusDays(1)) {
            if (!d.equals(closed)) {
                days.add(d);
            }
        }
        days.add(LocalDate.of(2026, 11, 10));
        days.add(LocalDate.of(2026, 11, 9));
        int counted = 0;
        for (LocalDate d : days) {
            List<Integer> hours = new ArrayList<>(List.of(10, 11, 15, 19));
            if (d.getDayOfWeek().getValue() == 6) {
                hours.addAll(List.of(18, 18));
            }
            for (int h : hours) {
                visit(null, null, null, ist(d, h), ravi, haircut);
                if (!d.equals(LocalDate.of(2026, 11, 9)) && !d.isBefore(approvedOn)) {
                    counted++;
                }
            }
        }
        // This week's visits never count
        visit(null, null, null, ist(LocalDate.of(2026, 12, 14), 12), ravi, haircut);
        return counted;
    }

    @Test
    void busyHoursCountEachWeekdaysLastFourOpenDaysInWholeVisits() {
        int counted = fourWeeksOfVisits(LocalDate.of(2026, 5, 1));
        assertThat(counted).isEqualTo(120);
        Object busy = field(dashboard("").body(), "busy");
        assertThat(field(busy, "ready")).isEqualTo(true);
        assertThat(field(busy, "visits")).isEqualTo(120);
        assertThat(field(busy, "fromHour")).isEqualTo(8);
        assertThat(field(busy, "toHour")).isEqualTo(22);
        List<?> rows = (List<?>) field(busy, "days");
        assertThat(rows).hasSize(7);
        // 8 AM to 9 PM: visits at 10, 11, 3 PM and 7 PM on 4 days each
        List<Integer> plain = Arrays.asList(0, 0, 4, 4, 0, 0, 0, 4, 0, 0, 0, 4, 0, 0);
        assertThat(rows.get(0)).as("Monday: 9 Nov not counted, this Monday's visit not counted").isEqualTo(plain);
        assertThat(rows.get(1)).as("Tuesday: the closed 8 Dec skipped, 10 Nov counted instead").isEqualTo(plain);
        assertThat(((List<?>) rows.get(5)).get(10)).as("Saturday 6 PM").isEqualTo(8);
        assertThat(field(busy, "emptiest")).isEqualTo(Map.of("weekday", 1, "from", 12, "to", 15, "visits", 0));
        assertThat(field(busy, "busiest")).isEqualTo(Map.of("weekday", 6, "from", 18, "to", 20, "visits", 12));
        assertThat(field(busy, "even")).isEqualTo(false);
    }

    @Test
    void busyHoursWaitForFourWeeksSinceApprovalAndAHundredVisits() {
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approved(LocalDate.of(2026, 11, 25));
        int counted = fourWeeksOfVisits(LocalDate.of(2026, 11, 25));
        Object busy = field(dashboard("").body(), "busy");
        assertThat(field(busy, "ready")).isEqualTo(false);
        assertThat(field(busy, "visits")).as("days before approval never count").isEqualTo(counted).isEqualTo(78);
    }

    @Test
    void theNextEmptiestTimeLeavesOutClosedDaysAndNamesAnOfferThen() {
        assertThat(field(field(dashboard("").body(), "busy"), "next")).as("not ready").isNull();
        CLOCK.advance(Duration.ofMinutes(6));
        fourWeeksOfVisits(LocalDate.of(2026, 5, 1));
        // Mondays 12 to 3 PM. On a Monday: that day until it begins, then a week later
        CLOCK.set(at(LocalDate.of(2026, 12, 14), 11, 58));
        assertThat(next()).isEqualTo(quiet("2026-12-14", null, null));
        CLOCK.set(ist(LocalDate.of(2026, 12, 14), 12));
        assertThat(next()).isEqualTo(quiet("2026-12-21", null, null));
        // Today is a Wednesday
        CLOCK.set(NOW.plus(Duration.ofMinutes(6)));
        assertThat(next()).isEqualTo(quiet("2026-12-21", null, null));
        // An offer in part of it, on another day, and one ended
        offer("2026-12-20", "2026-12-20", null, null, false);
        offer("2026-12-21", "2026-12-21", 900, 1080, false);
        offer("2026-12-21", "2026-12-21", 720, 900, true);
        assertThat(next()).isEqualTo(quiet("2026-12-21", null, null));
        UUID there = offer("2026-12-19", "2026-12-31", 840, 1080, false);
        assertThat(next()).isEqualTo(quiet("2026-12-21", null, there));
        // Closed that Monday: the one after, once customers can book so far ahead
        LocalDate closed = LocalDate.of(2026, 12, 21);
        jdbc.update("INSERT INTO salon_closed_days (id, shop_id, day, starts_at, ends_at, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, now())", UUID.randomUUID(), salon, closed,
                Timestamp.from(ist(closed, 0)), Timestamp.from(ist(closed.plusDays(1), 0)), owner);
        bookableDays(11);
        assertThat(next()).isNull();
        bookableDays(12);
        assertThat(next()).isEqualTo(quiet("2026-12-28", "2026-12-21", there));
    }

    /** The salon's web page shows the times of its first service: a day to share says the same. */
    @Test
    void aDayIsFreeWhenTheFirstServiceFits() {
        fourWeeksOfVisits(LocalDate.of(2026, 5, 1));
        LocalDate monday = LocalDate.of(2026, 12, 21);
        for (UUID b : List.of(ravi, imran)) {   // half an hour left, at 14:30
            for (int[] taken : new int[][] {{12, 0, 14, 30}, {15, 0, 23, 0}}) {
                UUID a = appointment(salon, person("Full"), null, at(monday, taken[0], taken[1]), b, "CONFIRMED", haircut);
                jdbc.update("UPDATE appointments SET ends_at = ? WHERE id = ?",
                        Timestamp.from(at(monday, taken[2], taken[3])), a);
            }
        }
        jdbc.update("UPDATE salon_services SET sort_order = CASE WHEN id = ? THEN 0 ELSE 5 END, duration_min = CASE WHEN id = ? "
                + "THEN 60 ELSE 30 END WHERE shop_id = ?", haircut, haircut, salon);
        assertThat(((List<?>) field(freeDays(), "days")).get(2)).as("a beard trim would fit, a haircut doesn't")
                .isEqualTo(freeDay("EMPTIEST", "2026-12-21", "12:00", "15:00", false));
        jdbc.update("UPDATE salon_services SET sort_order = CASE WHEN id = ? THEN 0 ELSE 5 END WHERE shop_id = ?", beard, salon);
        assertThat(((List<?>) field(freeDays(), "days")).get(2))
                .isEqualTo(freeDay("EMPTIEST", "2026-12-21", "12:00", "15:00", true));
    }

    @Test
    void theDaysToShareSayWhetherATimeIsFree() {
        fourWeeksOfVisits(LocalDate.of(2026, 5, 1));
        Object days = freeDays();
        assertThat(field(days, "takingBookings")).isEqualTo(true);
        assertThat(field(days, "days")).isEqualTo(List.of(freeDay("TODAY", "2026-12-16", null, null, true),
                freeDay("TOMORROW", "2026-12-17", null, null, true),
                freeDay("EMPTIEST", "2026-12-21", "12:00", "15:00", true)));
        // Both barbers taken for all of it
        for (UUID b : List.of(ravi, imran)) {
            UUID a = appointment(salon, person("Full"), null, ist(LocalDate.of(2026, 12, 21), 12), b, "CONFIRMED",
                    haircut);
            jdbc.update("UPDATE appointments SET ends_at = ? WHERE id = ?",
                    Timestamp.from(ist(LocalDate.of(2026, 12, 21), 15)), a);
        }
        assertThat(((List<?>) field(freeDays(), "days")).get(2))
                .isEqualTo(freeDay("EMPTIEST", "2026-12-21", "12:00", "15:00", false));
        // Late in the evening today is over
        CLOCK.set(at(TODAY, 21, 50));
        assertThat(((List<?>) field(freeDays(), "days")).stream().map(d -> field(d, "kind")).toList())
                .isEqualTo(List.of("TOMORROW", "EMPTIEST"));
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())",
                salon, Timestamp.from(ist(LocalDate.of(2026, 12, 20), 9)), owner);
        assertThat(freeDays()).isEqualTo(Map.of("takingBookings", false, "days", List.of()));
        assertThat(get("/salon/dashboard/free-days", person("Somebody")).status()).isEqualTo(404);
    }

    // ---------- New on Clozest ----------

    @Test
    void howManyUseClozestLeavesOutAWalkInWhoseNumberHasAnAccount() {
        visit(null, "Walk-in", null, daysAgo(9), ravi, haircut);
        assertThat(field(dashboard("").body(), "customersOnClozest"))
                .isEqualTo(Map.of("onClozest", Map.of("count", 0, "fewerThan5", false), "customers", 1));
        for (int i = 0; i < 4; i++) {
            visit(person("Customer " + i), null, null, daysAgo(10 + i), ravi, haircut);
        }
        // The fifth has an account, but came as a walk-in with its number: the salon isn't told that she has one
        UUID fifth = person("Meena");
        visit(null, "Meena", jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, fifth), daysAgo(8),
                ravi, haircut);
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(field(dashboard("").body(), "customersOnClozest"))
                .isEqualTo(Map.of("onClozest", fewer(), "customers", 6));
        visit(fifth, null, null, daysAgo(2), ravi, haircut);
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(field(dashboard("").body(), "customersOnClozest"))
                .isEqualTo(Map.of("onClozest", Map.of("count", 5, "fewerThan5", false), "customers", 7));
    }

    private static Map<String, Object> fewer() {
        Map<String, Object> out = new HashMap<>();
        out.put("count", null);
        out.put("fewerThan5", true);
        return out;
    }

    @Test
    void howManyAreRemindedIsNeverTold() {
        // Five are due and reminded; the next day Kiran, whom he knows, is the sixth, and then stops the salon
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        for (int i = 0; i < 5; i++) {
            UUID who = person("Customer " + i);
            followUp(visit(who, null, null, daysAgo(18).minus(Duration.ofMinutes(31L * i)), ravi, haircut), who, true);
        }
        assertThat(field(field(dashboard("").body(), "due"), "auto")).isEqualTo(0);
        UUID kiran = person("Kiran");
        followUp(visit(kiran, null, null, daysAgo(17), ravi, haircut), kiran, true);
        CLOCK.advance(Duration.ofMinutes(6));
        Object due = field(dashboard("").body(), "due");
        assertThat(field(due, "count")).isEqualTo(6);
        assertThat(field(due, "auto")).isEqualTo(0);
        jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at, stopped_at, offers_stopped) "
                + "VALUES (?, ?, now(), now(), false)", kiran, salon);
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(field(dashboard("").body(), "due")).isEqualTo(due);
    }

    @Test
    void newOnClozestIsEachPersonsFirstOnlineVisitThatWasDone() {
        UUID kiran = person("Kiran Kumar");
        UUID first = visit(kiran, null, null, ist(LocalDate.of(2026, 12, 9), 11), ravi, haircut, beard);
        visit(kiran, null, null, ist(LocalDate.of(2026, 12, 15), 11), ravi, haircut);
        // Before as a walk-in, last month online, or booked and never came
        UUID faisal = person("Faisal Khan");
        visit(null, "Faisal Khan", "9200000099", ist(LocalDate.of(2026, 10, 1), 11), ravi, haircut);
        UUID faisals = visit(faisal, null, null, ist(LocalDate.of(2026, 12, 14), 11), ravi, haircut);
        UUID sandeep = person("Sandeep Rao");
        UUID sandeeps = visit(sandeep, null, null, at(LocalDate.of(2026, 11, 30), 21, 30), ravi, haircut);
        visit(sandeep, null, null, ist(LocalDate.of(2026, 12, 3), 11), ravi, haircut);
        appointment(salon, person("Praveen"), null, ist(LocalDate.of(2026, 12, 4), 11), ravi, "NO_SHOW", haircut);
        visit(null, "Walk-in", null, ist(LocalDate.of(2026, 12, 5), 11), ravi, haircut);
        // His own helper, a deleted account, and another salon's
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        visit(helper, null, null, ist(LocalDate.of(2026, 12, 6), 11), ravi, haircut);
        UUID gone = person("Gone");
        visit(gone, null, null, ist(LocalDate.of(2026, 12, 7), 11), ravi, haircut);
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL, email = NULL, name = NULL WHERE id = ?", gone);

        Object body = dashboard("").body();
        Map<String, Object> counts = new HashMap<>(Map.of("thisMonth", 2, "lastMonth", 1));
        counts.put("since", null);
        assertThat(field(body, "newOnClozest")).isEqualTo(counts);
        // The customers of Customers: 5 online (the helper and the deleted one too) and 2 walk-ins; 3 use Clozest
        assertThat(field(body, "customersOnClozest")).isEqualTo(Map.of("onClozest", fewer(), "customers", 7));

        Object list = newCustomers("");
        assertThat(field(list, "month")).isEqualTo("2026-12");
        assertThat(field(list, "more")).isEqualTo(false);
        assertThat(field(list, "customers")).isEqualTo(List.of(
                Map.of("id", faisals.toString(), "name", "Faisal Khan", "at",
                        ist(LocalDate.of(2026, 12, 14), 11).toString(), "services", List.of("Haircut")),
                Map.of("id", first.toString(), "name", "Kiran Kumar", "at",
                        ist(LocalDate.of(2026, 12, 9), 11).toString(), "services", List.of("Haircut", "Beard trim"))));
        // The id opens the customer's own page
        assertThat(field(field(get("/salon/customers/" + first + "/visits", owner).body(), "customer"),
                "name")).isEqualTo("Kiran Kumar");
        assertThat(ids(newCustomers("?month=2026-11"))).containsExactly(sandeeps.toString());
        for (String wrong : List.of("2026-10", "2027-01", "x")) {
            assertThat(get("/salon/dashboard/new-customers?month=" + wrong, owner).status()).as(wrong).isEqualTo(400);
        }
        assertThat(get("/salon/dashboard/new-customers", helper).status()).isEqualTo(403);

        // Approved this month: no last month to compare with
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approved(LocalDate.of(2026, 12, 8));
        CLOCK.advance(Duration.ofMinutes(6));
        counts.put("lastMonth", null);
        counts.put("since", "2026-12-08");
        assertThat(field(dashboard("").body(), "newOnClozest")).isEqualTo(counts);
    }

    @Test
    void newOnClozestIsPaged() {
        for (int i = 0; i < 61; i++) {
            // Pairs at the same moment, with different barbers: the id decides
            visit(person("C" + i), null, null, at(LocalDate.of(2026, 12, 1 + i / 20), 8 + (i % 20) / 2, 0),
                    i % 2 == 0 ? ravi : imran, haircut);
        }
        List<String> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String query = "";
        while (query != null) {
            Object page = newCustomers(query);
            List<?> rows = (List<?>) field(page, "customers");
            seen.addAll(ids(page));
            sizes.add(rows.size());
            Object last = rows.get(rows.size() - 1);
            query = Boolean.TRUE.equals(field(page, "more"))
                    ? "?afterStart=" + field(last, "at") + "&afterId=" + field(last, "id") : null;
        }
        assertThat(sizes).isEqualTo(List.of(30, 30, 1));
        assertThat(seen).hasSize(61).doesNotHaveDuplicates();
    }

    private Object next() {
        CLOCK.advance(Duration.ofSeconds(1));
        Reply r = dashboard("");
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return field(field(r.body(), "busy"), "next");
    }

    private static Map<String, Object> quiet(String date, String closedOn, UUID offer) {
        Map<String, Object> m = new HashMap<>(Map.of("date", date, "from", "12:00", "until", "15:00"));
        m.put("closedOn", closedOn);
        m.put("offerId", offer == null ? null : offer.toString());
        return m;
    }

    private UUID offer(String from, String to, Integer fromMin, Integer toMin, boolean ended) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, from_min, "
                + "to_min, ended_at, notified, created_by, created_at) VALUES (?, ?, 20, true, ?, ?, ?, ?, ?, 0, ?, "
                + "now())", id, salon, LocalDate.parse(from), LocalDate.parse(to), fromMin, toMin,
                ended ? Timestamp.from(CLOCK.instant()) : null, owner);
        return id;
    }

    private void bookableDays(int days) {
        jdbc.update("INSERT INTO salon_settings (shop_id, min_lead_min, max_days_ahead, version, updated_at) "
                + "VALUES (?, 30, ?, 0, now()) ON CONFLICT (shop_id) DO UPDATE SET max_days_ahead = "
                + "EXCLUDED.max_days_ahead", salon, days);
    }

    private Object freeDays() {
        Reply r = get("/salon/dashboard/free-days", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private Map<String, Object> freeDay(String kind, String date, String from, String until, boolean free) {
        Map<String, Object> m = new HashMap<>(Map.of("kind", kind, "date", date, "free", free, "link",
                "/salons/" + salon + "?day=" + date));
        m.put("from", from);
        m.put("until", until);
        return m;
    }

    private Object newCustomers(String query) {
        Reply r = get("/salon/dashboard/new-customers" + query, owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private static List<String> ids(Object page) {
        return ((List<?>) field(page, "customers")).stream().map(c -> (String) field(c, "id")).toList();
    }

    // ---------- Grow ----------

    @Test
    void yourCustomersPutsEachOneInOneGroup() {
        plan("GROW");
        for (int i = 0; i < 3; i++) {   // new
            visit(person("New " + i), null, null, daysAgo(5), ravi, haircut);
        }
        for (int i = 0; i < 2; i++) {   // regulars who haven't come lately (haircut every 21 days)
            UUID c = person("Away " + i);
            visit(c, null, null, daysAgo(30), ravi, haircut);
            visit(c, null, null, daysAgo(60), ravi, haircut);
            visit(c, null, null, daysAgo(90), ravi, haircut);
        }
        for (int i = 0; i < 2; i++) {   // regulars coming as usual
            UUID c = person("Regular " + i);
            visit(c, null, null, daysAgo(5), ravi, haircut);
            visit(c, null, null, daysAgo(40), ravi, haircut);
            visit(c, null, null, daysAgo(70), ravi, haircut);
        }
        for (int i = 0; i < 3; i++) {   // now and then
            UUID c = person("Sometimes " + i);
            visit(c, null, null, daysAgo(10), ravi, haircut);
            visit(c, null, null, daysAgo(45), ravi, haircut);
        }
        visit(null, null, null, daysAgo(1), ravi, haircut);   // no name, no number: not a customer
        Reply r = dashboard("");
        assertThat(field(r.body(), "customers")).isEqualTo(Map.of("ready", true, "total", 10, "fresh", 3,
                "away", 2, "regular", 2, "other", 3));
        assertThat(field(r.body(), "default14")).as("Haircut has 21 days").isEqualTo(false);
    }

    @Test
    void theFourteenDayLineShowsWhileEveryActiveServiceHasTheDefault() {
        plan("GROW");
        jdbc.update("UPDATE salon_services SET return_after_days = 14 WHERE shop_id = ? AND id <> ?", salon, massage);
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", massage);
        Reply r = dashboard("");
        assertThat(field(r.body(), "default14")).isEqualTo(true);
        Map<?, ?> ring = (Map<?, ?>) field(r.body(), "customers");
        assertThat(ring.get("ready")).isEqualTo(false);
        assertThat(ring.get("total")).isEqualTo(0);
    }

    @Test
    void dueThisWeekByTheRemindersOwnRuleWithoutThoseAlreadyBooked() {
        plan("GROW");
        UUID esha = person("Esha");
        visit(esha, null, null, daysAgo(7), ravi, beard);                       // due today
        UUID deepa = person("Deepa");
        UUID deepaVisit = visit(deepa, null, null, daysAgo(5), ravi, haircut, beard);   // 7 days: Friday 18th
        followUp(deepaVisit, deepa, true);
        jdbc.update("INSERT INTO salon_customer_prefs (user_id, come_back_reminders, updated_at) "
                + "VALUES (?, false, now())", deepa);                            // turned reminders off
        UUID anil = person("Anil");
        followUp(visit(anil, null, null, daysAgo(18), ravi, haircut), anil, true);   // 19th, reminded by Clozest
        visit(null, "Raju", null, daysAgo(3), imran, beard);                     // 20th
        visit(person("Gopi"), null, null, daysAgo(15), ravi, haircut);           // 22nd: the last day
        visit(person("Farhan"), null, null, daysAgo(14), ravi, haircut);         // 23rd: too late
        UUID chetan = person("Chetan");
        visit(chetan, null, null, daysAgo(4), ravi, beard);                      // 19th, but booked already
        appointment(salon, chetan, null, ist(TODAY.plusDays(1), 10), ravi, "CONFIRMED", beard);
        visit(null, "Venu", "9848012345", daysAgo(2), imran, beard);             // 21st, kept for later already
        UUID later = appointment(salon, null, "Venu", ist(TODAY.plusDays(1), 10), imran, "CONFIRMED", beard);
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, '9848012345', false, ?, now())", later, salon, owner);
        visit(person("Imtiaz"), null, null, daysAgo(10), ravi, massage);         // no come-back interval
        UUID jaya = person("Jaya");
        visit(jaya, null, null, daysAgo(9), ravi, beard);                        // an older visit doesn't count
        visit(jaya, null, null, daysAgo(1), ravi, haircut);                      // the last one: 5 Jan
        visit(person("Kiran"), null, null, daysAgo(8), ravi, beard);             // yesterday
        UUID hari = person("Hari");
        visit(hari, null, null, daysAgo(7), ravi, beard);                        // due today, but in the chair now,
        appointment(salon, hari, null, NOW.minus(Duration.ofMinutes(45)), ravi, "IN_SERVICE", beard);   // past its end

        Object due = field(dashboard("").body(), "due");
        assertThat(field(due, "count")).isEqualTo(5);
        assertThat(field(due, "auto")).as("never told").isEqualTo(0);
        // No item says who is reminded (Deepa turned reminders off)
        List<?> items = (List<?>) field(due, "items");
        assertThat(items.stream().map(i -> {
            Map<Object, Object> m = new HashMap<>((Map<?, ?>) i);
            m.remove("id");
            return (Object) m;
        }).toList()).containsExactly(
                Map.of("name", "Esha", "service", "Beard trim", "dueOn", "2026-12-16"),
                Map.of("name", "Deepa", "service", "Beard trim", "dueOn", "2026-12-18"),
                Map.of("name", "Anil", "service", "Haircut", "dueOn", "2026-12-19"),
                Map.of("name", "Raju", "service", "Beard trim", "dueOn", "2026-12-20"));

        // "5 more" opens Customers on the same people: the DUE list, latest visit first, with its count; the chips'
        // counts are as on every other list
        Reply list = get("/salon/customers?filter=DUE", owner);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        assertThat(field(field(list.body(), "counts"), "due")).isEqualTo(5);
        assertThat(field(field(list.body(), "counts"), "all"))
                .isEqualTo(field(field(get("/salon/customers", owner).body(), "counts"), "all"));
        assertThat(((List<?>) field(list.body(), "items")).stream().map(i -> (Object) ((Map<?, ?>) i).get("name")).toList())
                .containsExactly("Raju", "Deepa", "Esha", "Gopi", "Anil");
        assertThat(field(field(get("/salon/customers", owner).body(), "counts"), "due")).as("only on DUE").isNull();
        // A search narrows it as on any chip
        Reply searched = get("/salon/customers?filter=DUE&q=esh", owner);
        assertThat(field(field(searched.body(), "counts"), "due")).isEqualTo(1);
        // Each item's id is that customer's id on Customers, so the app opens their page
        Map<Object, Object> idByName = new HashMap<>();
        for (Object c : (List<?>) field(list.body(), "items")) {
            idByName.put(((Map<?, ?>) c).get("name"), ((Map<?, ?>) c).get("id"));
        }
        for (Object i : items) {
            Map<?, ?> m = (Map<?, ?>) i;
            assertThat(m.get("id")).as((String) m.get("name")).isEqualTo(idByName.get(m.get("name")));
            assertThat(get("/salon/customers/" + m.get("id") + "/visits", owner).status()).isEqualTo(200);
        }
    }

    /** A booking left CONFIRMED after its time (never marked) isn't "still to come": that customer is still due. */
    @Test
    void aStaleConfirmedBookingDoesNotHideACustomerWhoIsDue() {
        plan("GROW");
        UUID lata = person("Lata");
        visit(lata, null, null, daysAgo(7), ravi, beard);                                     // due today
        appointment(salon, lata, null, NOW.minus(Duration.ofHours(3)), ravi, "CONFIRMED", beard);   // over, unmarked
        UUID mohan = person("Mohan");
        visit(mohan, null, null, daysAgo(7), ravi, beard);                                    // due today
        appointment(salon, mohan, null, NOW.plus(Duration.ofHours(3)), ravi, "CONFIRMED", beard);   // still to come
        Object due = field(dashboard("").body(), "due");
        assertThat(field(due, "count")).isEqualTo(1);
        assertThat(((Map<?, ?>) ((List<?>) field(due, "items")).get(0)).get("name")).isEqualTo("Lata");
        assertThat(field(field(get("/salon/customers?filter=DUE", owner).body(), "counts"), "due")).isEqualTo(1);
    }

    /** A walk-in known by number: Due names them as Customers does (the latest name typed), not by the last visit's. */
    @Test
    void aWalkInIsNamedOnDueAsOnCustomers() {
        plan("GROW");
        visit(null, "Ramu", "9848011111", daysAgo(30), ravi, haircut);
        visit(null, " ", "9848011111", daysAgo(7), ravi, beard);                               // no name typed this time
        Object due = field(dashboard("").body(), "due");
        assertThat(((Map<?, ?>) ((List<?>) field(due, "items")).get(0)).get("name")).isEqualTo("Ramu");
        Object listed = ((List<?>) field(get("/salon/customers?filter=DUE", owner).body(), "items")).get(0);
        assertThat(((Map<?, ?>) listed).get("name")).isEqualTo("Ramu");
    }

    /** The DUE list pages like the chips: 31 due, 30 on the first page, the 31st on the next, none twice. */
    @Test
    void theDueListIsPagedLikeTheChips() {
        List<String> due = new ArrayList<>();
        for (int i = 0; i < 31; i++) {
            String name = String.format("Due %02d", i);
            due.add(name);
            visit(null, name, null, daysAgo(7).minus(Duration.ofMinutes(i)), ravi, beard);     // each due today
        }
        visit(null, "Not due", null, daysAgo(1), ravi, massage);                              // no come-back interval
        Reply first = get("/salon/customers?filter=DUE", owner);
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        assertThat(field(field(first.body(), "counts"), "due")).isEqualTo(31);
        List<?> page1 = (List<?>) field(first.body(), "items");
        assertThat(page1).hasSize(30);
        Map<?, ?> next = (Map<?, ?>) field(first.body(), "next");
        assertThat(next).isNotNull();
        Reply second = get("/salon/customers?filter=DUE&afterAt=" + next.get("afterAt") + "&afterId=" + next.get("afterId"),
                owner);
        List<?> page2 = (List<?>) field(second.body(), "items");
        assertThat(page2).hasSize(1);
        assertThat(field(second.body(), "next")).isNull();
        List<Object> names = new ArrayList<>();
        for (Object c : page1) {
            names.add(((Map<?, ?>) c).get("name"));
        }
        names.add(((Map<?, ?>) page2.get(0)).get("name"));
        assertThat(names).containsExactlyInAnyOrderElementsOf(due);
    }

    @Test
    void whoComesBackCountsEachMonthsNewCustomersOnceTheirSixtyDaysHavePassed() {
        plan("GROW");
        cohort(LocalDate.of(2026, 6, 10), 2, 2);    // too old: only the latest 3 months
        cohort(LocalDate.of(2026, 7, 15), 3, 1);
        cohort(LocalDate.of(2026, 8, 5), 4, 1);
        // August: one more came again on day 60 (back), one on day 61 (not)
        UUID day60 = person("Day 60");
        visit(day60, null, null, ist(LocalDate.of(2026, 8, 5), 11), ravi, haircut);
        visit(day60, null, null, ist(LocalDate.of(2026, 10, 4), 10), ravi, haircut);
        UUID day61 = person("Day 61");
        visit(day61, null, null, ist(LocalDate.of(2026, 8, 5), 11), ravi, haircut);
        visit(day61, null, null, ist(LocalDate.of(2026, 10, 5), 11), ravi, haircut);
        cohort(LocalDate.of(2026, 9, 10), 4, 3);
        cohort(LocalDate.of(2026, 10, 10), 2, 2);   // 31 Oct + 60 days is after today: not yet
        Object back = field(dashboard("").body(), "back");
        assertThat(field(back, "ready")).isEqualTo(true);
        assertThat(field(back, "months")).isEqualTo(List.of(
                Map.of("month", "2026-09", "back", 3, "total", 4),
                Map.of("month", "2026-08", "back", 2, "total", 6),
                Map.of("month", "2026-07", "back", 1, "total", 3)));
    }

    // ---------- Pro ----------

    @Test
    void recordedIncomePerMonthAndLastMonthByThisDay() {
        plan("PRO");
        visit(null, "A", null, ist(LocalDate.of(2026, 6, 20), 11), ravi, haircut);    // before the 6 months
        visit(null, "B", null, ist(LocalDate.of(2026, 7, 20), 11), ravi, haircut);
        visit(null, "C", null, ist(LocalDate.of(2026, 11, 10), 11), ravi, haircut);
        visit(null, "D", null, ist(LocalDate.of(2026, 11, 16), 11), ravi, haircut);   // before 12:00 that day
        visit(null, "E", null, ist(LocalDate.of(2026, 11, 16), 13), ravi, haircut);   // after
        visit(null, "F", null, ist(LocalDate.of(2026, 11, 25), 11), ravi, haircut);
        visit(null, "G", null, ist(LocalDate.of(2026, 12, 2), 11), ravi, haircut);
        visit(null, "H", null, ist(TODAY, 9), ravi, haircut, beard);
        appointment(salon, null, "Not done", ist(LocalDate.of(2026, 12, 3), 11), ravi, "NO_SHOW", haircut);
        Object income = field(dashboard("").body(), "income");
        assertThat(field(income, "months")).isEqualTo(List.of(
                incomeMonth("2026-07", 15000, false), incomeMonth("2026-08", 0, false),
                incomeMonth("2026-09", 0, false), incomeMonth("2026-10", 0, false),
                incomeMonth("2026-11", 60000, false), incomeMonth("2026-12", 45000, true)));
        assertThat(field(income, "lastMonthByNowPaise")).isEqualTo(30000);
    }

    @Test
    void aYearsIncomeMonthByMonthAgreesWithTheMonthlyViewAndTurnsAtMidnightInIndia() {
        plan("PRO");
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approved(LocalDate.of(2025, 11, 20));
        visit(null, "Last of 2025", null, at(LocalDate.of(2025, 12, 31), 23, 30), ravi, haircut);
        visit(null, "First of 2026", null, at(LocalDate.of(2026, 1, 1), 0, 15), ravi, haircut, beard);
        visit(null, "July", null, ist(LocalDate.of(2026, 7, 20), 11), ravi, haircut);
        visit(null, "December", null, ist(LocalDate.of(2026, 12, 2), 11), ravi, haircut);
        appointment(salon, null, "Not done", ist(LocalDate.of(2026, 12, 3), 11), ravi, "NO_SHOW", haircut);

        Reply r = get("/salon/dashboard/income-year", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(field(r.body(), "year")).isEqualTo(2026);
        assertThat(field(r.body(), "thisYear")).isEqualTo(2026);
        assertThat(field(r.body(), "earliestYear")).isEqualTo(2025);
        List<?> months = (List<?>) field(r.body(), "months");
        assertThat(months).hasSize(12);
        assertThat(months.get(0)).isEqualTo(incomeMonth("2026-01", 30000, false));
        assertThat(months.get(11)).isEqualTo(incomeMonth("2026-12", 15000, true));
        assertThat(field(r.body(), "totalPaise")).isEqualTo(60000);
        // The same numbers as the Dashboard's own months
        assertThat(months.subList(6, 12)).isEqualTo(field(field(dashboard("").body(), "income"), "months"));

        // Approved in November 2025: their first whole months in common are the Decembers, and this one isn't over
        assertThat(field(r.body(), "comparedWithYearBefore")).isNull();

        Object before = get("/salon/dashboard/income-year?year=2025", owner).body();
        assertThat(field(before, "comparedWithYearBefore")).isNull();
        List<?> then = (List<?>) field(before, "months");
        assertThat(then).hasSize(12);
        assertThat(then.get(11)).isEqualTo(incomeMonth("2025-12", 15000, false));
        assertThat(field(then.get(9), "beforeApproval")).isEqualTo(true);    // October; approved in November
        assertThat(field(then.get(10), "beforeApproval")).isEqualTo(false);
        assertThat(field(before, "totalPaise")).isEqualTo(15000);

        // Early in a new year only its first month has begun
        CLOCK.set(at(LocalDate.of(2027, 1, 1), 0, 30));
        Object fresh = get("/salon/dashboard/income-year", owner).body();
        assertThat(field(fresh, "year")).isEqualTo(2027);
        assertThat((List<?>) field(fresh, "months")).hasSize(1);
        assertThat(field(fresh, "comparedWithYearBefore")).isNull();   // January has only begun
        Object done = get("/salon/dashboard/income-year?year=2026", owner).body();
        assertThat(field(done, "totalPaise")).isEqualTo(60000);
        assertThat(field(done, "comparedWithYearBefore")).isEqualTo(Map.of("fromMonth", 12, "toMonth", 12,
                "paise", 15000, "yearBeforePaise", 15000, "differencePaise", 0));
        visit(null, "New year", null, at(LocalDate.of(2027, 1, 5), 11, 0), ravi, haircut);
        CLOCK.set(at(LocalDate.of(2027, 3, 1), 0, 30));
        assertThat(field(get("/salon/dashboard/income-year", owner).body(), "comparedWithYearBefore")).isEqualTo(
                Map.of("fromMonth", 1, "toMonth", 2, "paise", 15000, "yearBeforePaise", 30000,
                        "differencePaise", -15000));
    }

    @Test
    void aSalonApprovedLongAgoCanLookBackFiveYearsAndNoFurther() {
        plan("PRO");
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approved(LocalDate.of(2019, 5, 20));
        visit(null, "Old", null, ist(LocalDate.of(2021, 3, 2), 11), ravi, haircut);
        visit(null, "Too old", null, ist(LocalDate.of(2020, 3, 2), 11), ravi, haircut);
        Reply r = get("/salon/dashboard/income-year", owner);
        assertThat(field(r.body(), "earliestYear")).as(r.text()).isEqualTo(2021);
        Reply last = get("/salon/dashboard/income-year?year=2021", owner);
        assertThat(last.status()).as(last.text()).isEqualTo(200);
        assertThat(field(last.body(), "totalPaise")).isEqualTo(15000);
        assertThat(field(last.body(), "comparedWithYearBefore")).isNull();   // nothing older than five years is read
        assertThat(get("/salon/dashboard/income-year?year=2020", owner).status()).isEqualTo(400);
    }

    @Test
    void theYearsIncomeIsTheOwnersOnProWithinFiveYearsAndKeptFiveMinutes() {
        Reply start = get("/salon/dashboard/income-year", owner);
        assertThat(start.status()).as(start.text()).isEqualTo(409);
        assertThat(field(start.body(), "code")).isEqualTo("PLAN_FEATURE");
        plan("PRO");
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(field(get("/salon/dashboard/income-year", helper).body(), "code")).isEqualTo("NOT_ALLOWED");
        assertThat(get("/salon/dashboard/income-year", null).status()).isEqualTo(401);
        // Approved in 2026: no earlier year, no later one, and nothing that isn't a year
        for (String bad : List.of("2025", "2027", "1900", "2020", "soon")) {
            assertThat(get("/salon/dashboard/income-year?year=" + bad, owner).status()).as(bad).isEqualTo(400);
        }
        assertThat(field(get("/salon/dashboard/income-year", owner).body(), "totalPaise")).isEqualTo(0);
        visit(null, "A", null, ist(LocalDate.of(2026, 12, 2), 11), ravi, haircut);
        assertThat(field(get("/salon/dashboard/income-year", owner).body(), "totalPaise")).isEqualTo(0);
        CLOCK.advance(java.time.Duration.ofMinutes(5).plusSeconds(1));
        assertThat(field(get("/salon/dashboard/income-year", owner).body(), "totalPaise")).isEqualTo(15000);
    }

    /** A visit booked in an offer's hours counts at the offer price saved with it, not the list price. */
    @Test
    void anOfferPricedVisitCountsAtItsOfferPrice() {
        plan("PRO");
        UUID offer = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, true, ?, ?, 0, ?, now())", offer, salon,
                LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 12), owner);
        UUID inOffer = visit(null, "In offer", null, ist(LocalDate.of(2026, 12, 11), 11), ravi, haircut);
        jdbc.update("UPDATE appointment_services SET price_paise = 12000, offer_id = ?, list_price_paise = 15000 "
                + "WHERE appointment_id = ?", offer, inOffer);
        visit(null, "List price", null, ist(LocalDate.of(2026, 12, 9), 11), ravi, haircut);
        Object income = field(dashboard("").body(), "income");
        List<?> months = (List<?>) field(income, "months");
        assertThat(months.get(5)).isEqualTo(incomeMonth("2026-12", 27000, true));
    }

    /** Two salons' owners one after the other, inside the 5 minutes: each gets only their own salon's numbers. */
    @Test
    void twoSalonsReadWithinFiveMinutesEachGetTheirOwnNumbers() {
        plan("GROW");
        visit(person("Anil"), null, null, daysAgo(3), ravi, haircut);
        UUID otherOwner = person("Other Owner");
        UUID otherSalon = UUID.randomUUID();
        TestData.salon(jdbc, otherSalon, otherOwner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", otherSalon);
        jdbc.update("INSERT INTO shop_events (id, shop_id, at, by_admin, event) VALUES (?, ?, ?, true, 'APPROVED')",
                UUID.randomUUID(), otherSalon, Timestamp.from(ist(LocalDate.of(2026, 5, 1), 10)));
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", otherSalon);
        UUID otherBarber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Other', true, 0, now(), now())", otherBarber, otherSalon);
        for (String name : new String[] {"P", "Q", "R"}) {
            appointment(otherSalon, null, name, ist(LocalDate.of(2026, 12, 14), 10), otherBarber, "COMPLETED");
        }

        Reply mine = dashboard("");
        Reply theirs = get("/salon/dashboard", otherOwner);
        Reply mineAgain = dashboard("");
        assertThat(theirs.status()).as(theirs.text()).isEqualTo(200);
        assertThat(field(field(mine.body(), "customers"), "total")).isEqualTo(1);
        assertThat(field(field(theirs.body(), "customers"), "total")).isEqualTo(3);
        assertThat(field(field(mineAgain.body(), "customers"), "total")).isEqualTo(1);
        assertThat(((Map<?, ?>) ((List<?>) field(field(theirs.body(), "visits"), "days")).get(0)).get("done"))
                .isEqualTo(3);
        assertThat(((Map<?, ?>) ((List<?>) field(field(mineAgain.body(), "visits"), "days")).get(0)).get("done"))
                .isEqualTo(0);
        // A past week, also cached: each salon's own
        assertThat(((List<?>) field(field(get("/salon/dashboard?week=2026-12-07", otherOwner).body(), "visits"),
                "days")).stream().mapToInt(d -> (Integer) ((Map<?, ?>) d).get("done")).sum()).isEqualTo(0);
        assertThat(((List<?>) field(field(dashboard("?week=2026-12-07").body(), "visits"), "days")).stream()
                .mapToInt(d -> (Integer) ((Map<?, ?>) d).get("done")).sum()).as("Anil, Sunday 13 Dec").isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(field(field(get("/salon/dashboard", otherOwner).body(), "customers"), "total")).isEqualTo(3);
    }

    @Test
    void bestServicesAndEachBarberForTheMonthChosen() {
        plan("PRO");
        UUID colour = id(post("/salon/services", service("Colour", 14), owner));
        UUID facial = id(post("/salon/services", service("Facial", 14), owner));
        UUID shave = id(post("/salon/services", service("Shave", 14), owner));
        UUID kids = id(post("/salon/services", service("Kids cut", 14), owner));
        jdbc.update("UPDATE salon_staff SET created_at = ? WHERE id = ?",
                Timestamp.from(ist(LocalDate.of(2026, 5, 1), 10)), ravi);
        jdbc.update("UPDATE salon_staff SET created_at = ? WHERE id = ?",
                Timestamp.from(ist(LocalDate.of(2026, 12, 10), 10)), imran);
        int hour = 8;
        LocalDate d = LocalDate.of(2026, 12, 11);
        for (UUID s : new UUID[] {haircut, haircut, haircut, haircut, haircut, beard, beard, beard, colour, colour}) {
            visit(null, null, null, ist(d, hour++), ravi, s);
        }
        for (UUID s : new UUID[] {facial, shave, kids, massage}) {
            visit(null, null, null, ist(d, hour++), imran, s);
        }
        // A barber removed since, and a service switched off since: both stay for the month they worked
        UUID suresh = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at, removed_at) "
                + "VALUES (?, ?, 'Suresh', true, 0, ?, now(), NULL)", suresh, salon,
                Timestamp.from(ist(LocalDate.of(2026, 5, 1), 10)));
        visit(null, null, null, ist(d, 8), suresh, shave);
        jdbc.update("UPDATE salon_staff SET active = false, removed_at = now() WHERE id = ?", suresh);
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", shave);
        visit(null, null, null, ist(LocalDate.of(2026, 11, 20), 10), ravi, haircut);
        // Renamed since: shown by its name now
        jdbc.update("UPDATE salon_services SET name = 'Haircut & wash' WHERE id = ?", haircut);

        Object month = field(dashboard("").body(), "month");
        assertThat(field(month, "month")).isEqualTo("2026-12");
        assertThat(field(month, "thisMonth")).isEqualTo("2026-12");
        assertThat(field(month, "earliestMonth")).isEqualTo("2026-07");
        assertThat(field(month, "ready")).isEqualTo(true);
        assertThat(field(month, "visits")).isEqualTo(15);
        // By income, then times, then name: the 5 named, the rest together
        assertThat(field(month, "services")).isEqualTo(List.of(
                serviceRow("Haircut & wash", 5, 75000), serviceRow("Beard trim", 3, 45000),
                serviceRow("Colour", 2, 30000), serviceRow("Shave", 2, 30000), serviceRow("Facial", 1, 15000)));
        assertThat(field(month, "other")).isEqualTo(serviceRow(null, 2, 30000));
        assertThat(field(month, "barbers")).isEqualTo(List.of(barberRow("Ravi", 10, 150000, null),
                barberRow("Imran", 4, 60000, "2026-12-10"), barberRow("Suresh", 1, 15000, null)));

        Object november = field(dashboard("?month=2026-11").body(), "month");
        assertThat(field(november, "month")).isEqualTo("2026-11");
        assertThat(field(november, "ready")).as("1 visit: waits for 10").isEqualTo(false);
        assertThat(field(november, "barbers")).isEqualTo(List.of(barberRow("Ravi", 1, 15000, null)));
        for (String wrong : new String[] {"2026-06", "2027-01", "dec"}) {
            assertThat(dashboard("?month=" + wrong).status()).as(wrong).isEqualTo(400);
        }
    }

    // ---------- empty, limits ----------

    @Test
    void aSalonWithNothingYetHasTheEmptyStateUntilItsFirstBooking() {
        Reply empty = dashboard("");
        assertThat(field(empty.body(), "hasAny")).isEqualTo(false);
        assertThat(field(field(empty.body(), "busy"), "ready")).isEqualTo(false);
        // A booking for later today: at once, though the rest is kept 5 minutes
        appointment(salon, person("Bala"), null, ist(TODAY, 15), ravi, "CONFIRMED", haircut);
        assertThat(field(dashboard("").body(), "hasAny")).isEqualTo(true);
    }

    @Test
    void aBurstOfReadsIsHeldAtSixtyAMinute() {
        for (int i = 0; i < 60; i++) {
            assertThat(dashboard("").status()).isEqualTo(200);
        }
        Reply over = dashboard("");
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_REQUESTS");
        // Words the partner app already has in every language
        assertThat(field(over.body(), "message"))
                .isEqualTo("Too many salon pages at once. Wait a few seconds and try again.");
        assertThat(Integer.parseInt(over.retryAfter())).isBetween(1, 60);
    }

    // ---------- helpers ----------

    private Reply dashboard(String query) {
        Reply r = get("/salon/dashboard" + query, owner);
        if (r.status() == 200) {
            assertThat(r.body()).isInstanceOf(Map.class);
        }
        return r;
    }

    private static Map<String, Object> day(String date, int done, int booked, boolean closed, boolean before) {
        return Map.of("date", date, "done", done, "booked", booked, "closed", closed, "beforeApproval", before);
    }

    private static Map<String, Object> incomeMonth(String month, long paise, boolean soFar) {
        return Map.of("month", month, "paise", (int) paise, "soFar", soFar, "beforeApproval", false);
    }

    private static Map<String, Object> serviceRow(String name, int count, long paise) {
        Map<String, Object> m = new HashMap<>();
        m.put("name", name);
        m.put("count", count);
        m.put("paise", (int) paise);
        return m;
    }

    private static Map<String, Object> barberRow(String name, int visits, long paise, String from) {
        Map<String, Object> m = new HashMap<>();
        m.put("name", name);
        m.put("visits", visits);
        m.put("paise", (int) paise);
        m.put("from", from);
        return m;
    }

    /** New customers whose first visit was on {@code first}, {@code back} of them coming again 30 days later. */
    private void cohort(LocalDate first, int total, int back) {
        for (int i = 0; i < total; i++) {
            UUID c = person("Cohort " + first + " " + i);
            visit(c, null, null, ist(first, 11), ravi, haircut);
            if (i < back) {
                visit(c, null, null, ist(first.plusDays(30), 11), ravi, haircut);
            }
        }
    }

    private void plan(String plan) {
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now())", salon, plan);
    }

    private void approved(LocalDate day) {
        jdbc.update("INSERT INTO shop_events (id, shop_id, at, by_admin, event) VALUES (?, ?, ?, true, 'APPROVED')",
                UUID.randomUUID(), salon, Timestamp.from(ist(day, 10)));
    }

    private void followUp(UUID appointmentId, UUID customer, boolean pending) {
        jdbc.update("INSERT INTO visit_follow_ups (appointment_id, customer_id, shop_id, completed_at, prompt_at, "
                + "remind_at) VALUES (?, ?, ?, now(), NULL, ?)", appointmentId, customer, salon,
                pending ? Timestamp.from(NOW.plus(Duration.ofDays(2))) : null);
    }

    private void closedBlock(LocalDate day) {
        UUID closure = UUID.randomUUID();
        for (UUID staff : new UUID[] {ravi, imran}) {
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, closure_id, starts_at, "
                    + "ends_at, status, created_by, created_at, updated_at) "
                    + "VALUES (?, ?, ?, 'BLOCK', 'CLOSED', ?, ?, ?, 'BLOCKED', ?, now(), now())", UUID.randomUUID(),
                    salon, staff, closure, Timestamp.from(ist(day, 8)), Timestamp.from(ist(day, 22)), owner);
        }
    }

    private static Instant ist(LocalDate day, int hour) {
        return day.atTime(hour, 0).atZone(IST).toInstant();
    }

    private static Instant at(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute).atZone(IST).toInstant();
    }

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

    private static Map<String, Object> service(String name, Integer returnAfterDays) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("durationMinutes", 30);
        body.put("pricePaise", 15000);
        body.put("returnAfterDays", returnAfterDays);
        return body;
    }

    private String token(UUID who) {
        return jwt.issue(new AuthPrincipal(who, null, null, false), sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path)).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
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
