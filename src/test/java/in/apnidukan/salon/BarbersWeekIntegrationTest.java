package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.LeaveRequestJob;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Barbers' week and leave requests (Grow and Pro; docs/grow-pro/api.md §3) end to end: real Postgres and Redis, the
 * real sign-in tokens and a clock the test moves.
 *
 * "Now" is Thursday 17 Dec 2026, 10:30 in India; this week is Monday 14 to Sunday 20 Dec. Sharma Hair is on Grow (a
 * salon_plans row), open Monday to Saturday 9 AM to 9 PM (Sunday is its weekly closed day). Raju works 10–2 and 3–8
 * Monday to Saturday, Suresh 9–9 Monday to Saturday, Imran 12–9 Tuesday to Saturday (off on Mondays). Raju and Suresh
 * have their own sign-ins; Imran has none.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, BarbersWeekIntegrationTest.Fakes.class})
class BarbersWeekIntegrationTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final Instant NOW = Instant.parse("2026-12-17T05:00:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final LocalDate TODAY = LocalDate.of(2026, 12, 17);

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
    @Autowired LeaveRequestJob job;

    RestClient http;
    UUID owner;
    UUID helper;
    UUID salon;
    UUID haircut;
    UUID raju;
    UUID suresh;
    UUID imran;
    UUID rajuLogin;
    UUID sureshLogin;
    int phones;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory()).build();
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        phones = 0;
        owner = person("Owner");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        jdbc.update("INSERT INTO shop_events (id, shop_id, at, by_admin, event) VALUES (?, ?, ?, true, 'APPROVED')",
                UUID.randomUUID(), salon, Timestamp.from(ist(LocalDate.of(2026, 5, 1), 10)));
        haircut = id(post("/salon/services", service(), owner));
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 6; d++) {
            days.add(Map.of("weekday", d, "open", "09:00", "close", "21:00"));
        }
        Reply hours = put("/salon/hours", Map.of("days", days), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        raju = barber("Raju", 1, List.of("10:00", "14:00", "15:00", "20:00"));
        suresh = barber("Suresh", 1, List.of("09:00", "21:00"));
        imran = barber("Imran", 2, List.of("12:00", "21:00"));
        rajuLogin = login(raju, "Raju");
        sureshLogin = login(suresh, "Suresh");
        helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
    }

    // ---------- Barbers' week ----------

    @Test
    void theWeekShowsEachBarbersHoursOffLeaveBreaksAndTheClosedDays() {
        holiday(LocalDate.of(2026, 12, 18));
        Reply brk = post("/salon/staff/" + raju + "/blocks", Map.of("type", "BREAK",
                "startAt", ist(TODAY, 16).toString(), "endAt", ist(TODAY, 17).toString()), owner);
        assertThat(brk.status()).as(brk.text()).isBetween(200, 201);
        Reply leave = post("/salon/staff/" + suresh + "/blocks", Map.of("type", "LEAVE",
                "startAt", ist(LocalDate.of(2026, 12, 19), 0).toString(),
                "endAt", ist(LocalDate.of(2026, 12, 20), 0).toString()), owner);
        assertThat(leave.status()).as(leave.text()).isBetween(200, 201);

        Reply r = get("/salon/week", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        Map<String, Object> week = map(r.body());
        assertThat(week).containsEntry("monday", "2026-12-14").containsEntry("sunday", "2026-12-20")
                .containsEntry("earliestMonday", "2026-09-21").containsEntry("latestMonday", "2027-03-15")
                .containsEntry("past", false).containsEntry("busy", null).containsEntry("requests", List.of());
        List<Map<String, Object>> days = list(week.get("days"));
        assertThat(days).hasSize(7);
        assertThat(days.get(0)).containsEntry("day", "2026-12-14").containsEntry("closed", false)
                .containsEntry("closedReason", null);
        assertThat(line(days.get(0), "Raju")).containsEntry("hours", List.of(Map.of("from", "10:00", "to", "14:00"),
                Map.of("from", "15:00", "to", "20:00"))).containsEntry("off", false).containsEntry("leave", false)
                .containsEntry("breaks", 0);
        assertThat(line(days.get(0), "Imran")).as("off on Mondays").containsEntry("hours", List.of())
                .containsEntry("off", true);
        assertThat(line(days.get(3), "Raju")).as("today's break").containsEntry("breaks", 1);
        assertThat(days.get(4)).as("the holiday").containsEntry("closed", true).containsEntry("closedReason",
                "HOLIDAY");
        assertThat(line(days.get(5), "Suresh")).as("Saturday's leave").containsEntry("leave", true);
        assertThat(line(days.get(4), "Suresh")).containsEntry("leave", false);
        assertThat(line(days.get(6), "Suresh")).as("ends at Sunday 00:00").containsEntry("leave", false);
        assertThat(days.get(6)).as("the weekly closed day").containsEntry("closed", true)
                .containsEntry("closedReason", "WEEKLY_OFF");
        // Every active barber, the same order every day (the setup's: added first, then id)
        List<Object> order = list(days.get(0).get("barbers")).stream().map(b -> b.get("name")).toList();
        assertThat(order).containsExactlyInAnyOrder("Raju", "Suresh", "Imran");
        assertThat(days).allSatisfy(d -> assertThat(list(d.get("barbers")).stream().map(b -> b.get("name"))
                .toList()).isEqualTo(order));
        // A removed break no longer shows
        Reply removed = delete("/salon/staff/" + raju + "/blocks/" + id(brk), owner);
        assertThat(removed.status()).as(removed.text()).isBetween(200, 204);
        assertThat(line(list(map(get("/salon/week", owner).body()).get("days")).get(3), "Raju"))
                .containsEntry("breaks", 0);
    }

    @Test
    void weeksGoBack12AndForwardToTheWeekOf90DaysAheadAndMustStartOnMonday() {
        assertThat(get("/salon/week?monday=2026-09-21", owner).status()).isEqualTo(200);
        assertThat(get("/salon/week?monday=2027-03-15", owner).status()).isEqualTo(200);
        for (String bad : List.of("2026-09-14", "2027-03-22", "2026-12-15", "monday", "2026-13-01")) {
            Reply r = get("/salon/week?monday=" + bad, owner);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(r.code()).as(bad).isEqualTo("VALIDATION_FAILED");
            assertThat(map(map(r.body()).get("details"))).as(bad).containsKey("monday");
        }
        // A week across the year shows both
        Map<String, Object> newYear = map(get("/salon/week?monday=2026-12-28", owner).body());
        assertThat(newYear).containsEntry("sunday", "2027-01-03");
        assertThat(list(newYear.get("days")).get(6)).containsEntry("day", "2027-01-03");
    }

    @Test
    void thisWeekStartsAtMondayMidnightIndiaTime() {
        CLOCK.set(LocalDate.of(2026, 12, 20).atTime(23, 59).atZone(IST).toInstant());
        assertThat(map(get("/salon/week", owner).body())).containsEntry("monday", "2026-12-14");
        CLOCK.set(LocalDate.of(2026, 12, 21).atTime(0, 1).atZone(IST).toInstant());
        Map<String, Object> next = map(get("/salon/week", owner).body());
        assertThat(next).containsEntry("monday", "2026-12-21").containsEntry("earliestMonday", "2026-09-28");
        assertThat(map(get("/salon/week?monday=2026-12-14", owner).body())).containsEntry("past", true);
    }

    @Test
    void aPastWeekShowsOnlyOffLeaveAndBreaksAndNoWeeklyClosedDay() {
        LocalDate wednesday = LocalDate.of(2026, 12, 9);
        block(raju, "LEAVE", ist(wednesday, 0), ist(wednesday.plusDays(1), 0));
        block(suresh, "BREAK", ist(wednesday, 13), ist(wednesday, 14));
        block(suresh, "BREAK", ist(wednesday, 17), ist(wednesday, 18));
        holiday(LocalDate.of(2026, 12, 11));
        Map<String, Object> week = map(get("/salon/week?monday=2026-12-07", owner).body());
        assertThat(week).containsEntry("past", true).containsEntry("busy", null);
        List<Map<String, Object>> days = list(week.get("days"));
        assertThat(line(days.get(2), "Raju")).containsEntry("hours", null).containsEntry("off", null)
                .containsEntry("leave", true);
        assertThat(line(days.get(2), "Suresh")).containsEntry("breaks", 2).containsEntry("leave", false);
        // Monday is Imran's day off today, but nobody knows what it was then: not worked out from today's hours
        assertThat(line(days.get(0), "Imran")).containsEntry("hours", null).containsEntry("off", null);
        assertThat(days.get(4)).as("a dated holiday").containsEntry("closedReason", "HOLIDAY");
        assertThat(days.get(6)).as("today's weekly hours aren't put on a past week").containsEntry("closed", false);
    }

    @Test
    void ownerAndHelpersSeeTheWeekBarbersAndStartDont() {
        assertThat(get("/salon/week", helper).status()).isEqualTo(200);
        Reply barber = get("/salon/week", rajuLogin);
        assertThat(barber.status()).isEqualTo(403);
        assertThat(barber.code()).isEqualTo("NOT_ALLOWED");
        assertThat(get("/salon/week", null).status()).isEqualTo(401);
        start();
        Reply onStart = get("/salon/week", owner);
        assertThat(onStart.status()).isEqualTo(409);
        assertThat(onStart.code()).isEqualTo("PLAN_FEATURE");
    }

    @Test
    void aBarberWhoSwitchedOffWorkingHereIsntListedAndNoBarbersMeansEmptyDays() {
        switchOff(imran);
        List<Map<String, Object>> days = list(map(get("/salon/week", owner).body()).get("days"));
        assertThat(list(days.get(1).get("barbers")).stream().map(b -> b.get("name")).toList())
                .containsExactlyInAnyOrder("Raju", "Suresh");
        switchOff(raju);
        switchOff(suresh);
        Map<String, Object> week = map(get("/salon/week", owner).body());
        assertThat(list(week.get("days"))).allSatisfy(d -> assertThat(d.get("barbers")).isEqualTo(List.of()));
        assertThat(week.get("busy")).isNull();
    }

    @Test
    void theBusyLineShowsWhenFewerThanAllBarbersWorkTheBusiestTime() {
        busyWeeks();
        // This week: Suresh is on leave on Saturday, the busiest time (6 to 8 PM)
        Reply leave = post("/salon/staff/" + suresh + "/blocks", Map.of("type", "LEAVE",
                "startAt", ist(LocalDate.of(2026, 12, 19), 0).toString(),
                "endAt", ist(LocalDate.of(2026, 12, 20), 0).toString()), owner);
        assertThat(leave.status()).as(leave.text()).isBetween(200, 201);
        assertThat(map(get("/salon/week", owner).body()).get("busy")).isEqualTo(Map.of("day", "SATURDAY",
                "from", "18:00", "to", "20:00", "working", 2, "total", 3));
        // Next week everyone works then: no line
        assertThat(map(get("/salon/week?monday=2026-12-21", owner).body()).get("busy")).isNull();
        // Raju's Saturday ends at 7 PM from now: he doesn't work all of it, so 2 of 3 next week too
        Reply staff = get("/salon/staff", owner);
        Object version = list(staff.body()).stream().filter(s -> raju.toString().equals(s.get("id")))
                .findFirst().orElseThrow().get("version");
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int d = 1; d <= 6; d++) {
            hours.add(Map.of("weekday", d, "start", "10:00", "end", "14:00"));
            hours.add(Map.of("weekday", d, "start", "15:00", "end", d == 6 ? "19:00" : "20:00"));
        }
        Reply changed = put("/salon/staff/" + raju + "/hours", Map.of("version", version, "hours", hours), owner);
        assertThat(changed.status()).as(changed.text()).isEqualTo(200);
        assertThat(map(get("/salon/week?monday=2026-12-21", owner).body()).get("busy")).isEqualTo(Map.of(
                "day", "SATURDAY", "from", "18:00", "to", "20:00", "working", 2, "total", 3));
        // The salon closed that Saturday: no line (nobody works, nothing to say)
        holiday(LocalDate.of(2026, 12, 26));
        assertThat(map(get("/salon/week?monday=2026-12-21", owner).body()).get("busy")).isNull();
    }

    @Test
    void noBusyLineBeforeTheDashboardsBusyHoursAreReady() {
        // Leave on the busiest time but not enough visits counted yet (the Dashboard's 100)
        Reply leave = post("/salon/staff/" + suresh + "/blocks", Map.of("type", "LEAVE",
                "startAt", ist(LocalDate.of(2026, 12, 19), 0).toString(),
                "endAt", ist(LocalDate.of(2026, 12, 20), 0).toString()), owner);
        assertThat(leave.status()).as(leave.text()).isBetween(200, 201);
        for (int i = 0; i < 20; i++) {
            visit(ist(LocalDate.of(2026, 12, 12), 18), raju);
        }
        assertThat(map(get("/salon/week", owner).body()).get("busy")).isNull();
    }

    // ---------- asking ----------

    @Test
    void aBarberAsksTheOwnerIsToldAndTheRequestWaitsAtTheTopOfTheWeek() {
        Reply ask = ask(rajuLogin, "2026-12-24", "2026-12-26");
        assertThat(ask.status()).as(ask.text()).isEqualTo(201);
        Map<String, Object> req = map(ask.body());
        assertThat(req).containsEntry("staffId", raju.toString()).containsEntry("name", "Raju")
                .containsEntry("from", "2026-12-24").containsEntry("to", "2026-12-26").containsEntry("days", 3)
                .containsEntry("status", "WAITING").containsEntry("decidedAt", null);
        assertThat(Instant.parse((String) req.get("askedAt"))).isEqualTo(NOW);
        assertThat(jdbc.queryForList("SELECT user_id, url, title, body FROM notification_jobs "
                + "WHERE type = 'SALON_LEAVE_REQUESTED' AND channel = 'PUSH'")).singleElement().satisfies(n -> {
                    assertThat(n.get("user_id")).isEqualTo(owner);
                    assertThat(n.get("url")).isEqualTo("/salon/week");
                    assertThat(n.get("title")).isEqualTo("Raju asked for leave");
                    assertThat(n.get("body")).isEqualTo("24 Dec – 26 Dec. Open Staff week to answer.");
                });
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_REQUESTED' AND channel = 'SMS'")).isZero();
        assertThat(list(map(get("/salon/week", owner).body()).get("requests"))).singleElement()
                .isEqualTo(req);
        assertThat(list(map(get("/salon/week", helper).body()).get("requests"))).hasSize(1);
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).isEqualTo(req);
        // Oldest first
        CLOCK.set(NOW.plusSeconds(60));
        assertThat(ask(sureshLogin, "2026-12-31", "2026-12-31").status()).isEqualTo(201);
        assertThat(list(map(get("/salon/week", owner).body()).get("requests")).stream().map(x -> x.get("name"))
                .toList()).containsExactly("Raju", "Suresh");
    }

    @Test
    void mineIsNullBeforeTheFirstRequest() {
        Reply mine = get("/salon/leave-requests/mine", rajuLogin);
        assertThat(mine.status()).isEqualTo(200);
        assertThat(mine.text()).isEqualTo("null");
        assertThat(mine.contentType()).startsWith("application/json");
    }

    @Test
    void askingChecksTheDaysAndTheLength() {
        assertInvalid(ask(rajuLogin, "2026-12-26", "2026-12-24"), "to");
        assertInvalid(ask(rajuLogin, "2026-12-16", "2026-12-18"), "from");
        assertInvalid(ask(rajuLogin, "2027-03-10", "2027-03-18"), "to");   // 91 days ahead
        Reply tooLong = ask(rajuLogin, "2027-01-01", "2027-01-31");        // 31 days
        assertThat(tooLong.status()).isEqualTo(409);
        assertThat(tooLong.code()).isEqualTo("LEAVE_TOO_LONG");
        Reply reason = post("/salon/leave-requests", Map.of("from", "2027-01-01", "to", "2027-01-02",
                "reason", "wedding"), rajuLogin);
        assertThat(reason.status()).as("no reason field").isEqualTo(400);
        assertThat(reason.code()).isEqualTo("UNKNOWN_FIELD");
        assertThat(count("leave_requests")).isZero();
        assertThat(ask(rajuLogin, TODAY.toString(), "2027-01-15").status()).as("30 days from today")
                .isEqualTo(201);
        // E1: the last day can be today + 90 days exactly (17 Mar 2027); the 91st is refused above
        jdbc.update("DELETE FROM leave_requests");
        assertThat(ask(rajuLogin, TODAY.plusDays(88).toString(), TODAY.plusDays(90).toString()).status())
                .as("to today + 90").isEqualTo(201);
    }

    @Test
    void onlyABarberWithHisOwnSignInAsksAndOnlyOnGrowOrPro() {
        for (UUID who : List.of(owner, helper)) {
            Reply r = ask(who, "2026-12-24", "2026-12-24");
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.code()).isEqualTo("NOT_ALLOWED");
        }
        assertThat(get("/salon/leave-requests/mine", owner).code()).isEqualTo("NOT_ALLOWED");
        start();
        Reply onStart = ask(rajuLogin, "2026-12-24", "2026-12-24");
        assertThat(onStart.status()).isEqualTo(409);
        assertThat(onStart.code()).isEqualTo("PLAN_FEATURE");
        assertThat(count("leave_requests")).isZero();
    }

    @Test
    void oneRequestAtATimeEvenWhenAskedTwiceAtOnce() throws Exception {
        String first = id(ask(rajuLogin, "2026-12-24", "2026-12-26")).toString();
        Reply again = ask(rajuLogin, "2027-01-05", "2027-01-06");
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("LEAVE_REQUEST_WAITING");
        assertThat(map(map(again.body()).get("details"))).containsEntry("id", first);

        // Suresh taps twice at the same moment: exactly one waits
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Reply>> replies = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Callable<Reply> call = () -> {
                    go.await();
                    return ask(sureshLogin, "2027-01-05", "2027-01-06");
                };
                replies.add(pool.submit(call));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Reply> f : replies) {
                statuses.add(f.get().status());
            }
            assertThat(statuses).containsOnly(201, 409).containsOnlyOnce(201);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("leave_requests WHERE staff_id = '" + suresh + "' AND status = 'WAITING'")).isEqualTo(1);
    }

    @Test
    void theBarberTakesItBackAndTheOwnerCanNoLongerAnswerIt() {
        UUID id = id(ask(rajuLogin, "2026-12-24", "2026-12-26"));
        Reply other = delete("/salon/leave-requests/" + id, sureshLogin);
        assertThat(other.status()).as("another barber's").isEqualTo(404);
        assertThat(delete("/salon/leave-requests/" + id, owner).code()).isEqualTo("NOT_ALLOWED");
        assertThat(delete("/salon/leave-requests/" + id, rajuLogin).status()).isEqualTo(204);
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).containsEntry("status", "TAKEN_BACK");
        assertThat(list(map(get("/salon/week", owner).body()).get("requests"))).isEmpty();
        for (String answer : List.of("approve", "decline")) {
            Reply late = post("/salon/leave-requests/" + id + "/" + answer, null, owner);
            assertThat(late.status()).as(answer).isEqualTo(409);
            assertThat(late.code()).isEqualTo("WRONG_STATUS");
            assertThat(map(map(late.body()).get("details"))).containsEntry("status", "TAKEN_BACK");
        }
        assertThat(delete("/salon/leave-requests/" + id, rajuLogin).code()).isEqualTo("WRONG_STATUS");
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();
        // And he may ask again
        assertThat(ask(rajuLogin, "2026-12-28", "2026-12-28").status()).isEqualTo(201);
    }

    // ---------- answering ----------

    @Test
    void approvingMakesTodaysLeaveForThoseWholeDaysAndTellsTheBarber() {
        UUID id = id(ask(rajuLogin, "2026-12-24", "2026-12-26"));
        for (UUID who : List.of(helper, rajuLogin)) {
            Reply r = post("/salon/leave-requests/" + id + "/approve", null, who);
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.code()).isEqualTo("OWNER_ONLY");
        }
        CLOCK.set(NOW.plusSeconds(120));
        Reply ok = post("/salon/leave-requests/" + id + "/approve", null, owner);
        assertThat(ok.status()).as(ok.text()).isEqualTo(200);
        assertThat(map(ok.body())).containsEntry("status", "APPROVED");
        assertThat(Instant.parse((String) map(ok.body()).get("decidedAt"))).isEqualTo(NOW.plusSeconds(120));
        Map<String, Object> block = jdbc.queryForMap("SELECT staff_id, block_type, starts_at, ends_at, created_by "
                + "FROM appointments WHERE kind = 'BLOCK' AND status = 'BLOCKED'");
        assertThat(block.get("staff_id")).isEqualTo(raju);
        assertThat(block.get("block_type")).isEqualTo("LEAVE");
        assertThat(((Timestamp) block.get("starts_at")).toInstant()).isEqualTo(ist(LocalDate.of(2026, 12, 24), 0));
        assertThat(((Timestamp) block.get("ends_at")).toInstant()).isEqualTo(ist(LocalDate.of(2026, 12, 27), 0));
        assertThat(block.get("created_by")).isEqualTo(owner);
        assertThat(jdbc.queryForObject("SELECT block_id FROM leave_requests WHERE id = ?", UUID.class, id))
                .isNotNull();
        List<Map<String, Object>> days = list(map(get("/salon/week?monday=2026-12-21", owner).body()).get("days"));
        assertThat(days.stream().map(d -> line(d, "Raju").get("leave")).toList())
                .containsExactly(false, false, false, true, true, true, false);
        assertThat(jdbc.queryForList("SELECT user_id, url, title, body FROM notification_jobs "
                + "WHERE type = 'SALON_LEAVE_APPROVED'")).singleElement().satisfies(n -> {
                    assertThat(n.get("user_id")).isEqualTo(rajuLogin);
                    assertThat(n.get("url")).isEqualTo("/salon/leave");
                    assertThat(n.get("title")).isEqualTo("Your leave is approved");
                    assertThat(n.get("body")).isEqualTo("24 Dec – 26 Dec");
                });
        Reply twice = post("/salon/leave-requests/" + id + "/decline", null, owner);
        assertThat(twice.code()).isEqualTo("WRONG_STATUS");
        assertThat(map(map(twice.body()).get("details"))).containsEntry("status", "APPROVED");
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).containsEntry("status", "APPROVED");
        assertThat(delete("/salon/leave-requests/" + id, rajuLogin).code()).isEqualTo("WRONG_STATUS");
    }

    @Test
    void bookingsInTheWayStopTheApprovalAsTodaysLeaveAndNothingIsSaved() {
        UUID id = id(ask(rajuLogin, "2026-12-24", "2026-12-26"));
        UUID booking = booking(raju, ist(LocalDate.of(2026, 12, 25), 11));
        Reply r = post("/salon/leave-requests/" + id + "/approve", null, owner);
        assertThat(r.status()).as(r.text()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("BLOCK_CONFLICTS");
        assertThat(list(map(map(r.body()).get("details")).get("appointments"))).singleElement()
                .satisfies(a -> assertThat(a.get("id")).isEqualTo(booking.toString()));
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).containsEntry("status", "WAITING");
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_APPROVED'")).isZero();
        // The owner moves the booking away, then approves
        jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_SALON' WHERE id = ?", booking);
        assertThat(post("/salon/leave-requests/" + id + "/approve", null, owner).status()).isEqualTo(200);
    }

    @Test
    void decliningTellsTheBarberAndIsAnsweredOnce() {
        UUID id = id(ask(rajuLogin, "2026-12-24", "2026-12-24"));
        assertThat(post("/salon/leave-requests/" + id + "/decline", null, helper).code()).isEqualTo("OWNER_ONLY");
        Reply no = post("/salon/leave-requests/" + id + "/decline", null, owner);
        assertThat(no.status()).as(no.text()).isEqualTo(200);
        assertThat(map(no.body())).containsEntry("status", "DECLINED").containsEntry("days", 1);
        assertThat(jdbc.queryForList("SELECT user_id, url, title, body FROM notification_jobs "
                + "WHERE type = 'SALON_LEAVE_DECLINED'")).singleElement().satisfies(n -> {
                    assertThat(n.get("user_id")).isEqualTo(rajuLogin);
                    assertThat(n.get("url")).isEqualTo("/salon/leave");
                    assertThat(n.get("title")).isEqualTo("Your leave request wasn't approved");
                    assertThat(n.get("body")).isEqualTo("24 Dec");
                });
        assertThat(post("/salon/leave-requests/" + id + "/approve", null, owner).code()).isEqualTo("WRONG_STATUS");
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();
        // Another salon's owner can't see it at all
        UUID other = person("Other owner");
        UUID otherSalon = UUID.randomUUID();
        TestData.salon(jdbc, otherSalon, other);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", otherSalon);
        Reply theirs = post("/salon/leave-requests/" + id + "/approve", null, other);
        assertThat(theirs.status()).isEqualTo(404);
        assertThat(theirs.code()).isEqualTo("NOT_FOUND");
    }

    @Test
    void approvingOnItsFirstDayIsTodaysLeaveFromMidnightSoABreakEarlierThatDayIsInTheWay() {
        // Decided: as the owner's own Add leave, the leave starts at 00:00 of its first day
        UUID breakEarlier = UUID.randomUUID();
        Instant nine = ist(TODAY, 9);
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BLOCK', 'BREAK', ?, ?, 'BLOCKED', ?, ?, ?)",
                breakEarlier, salon, raju, Timestamp.from(nine), Timestamp.from(nine.plusSeconds(1800)), rajuLogin,
                Timestamp.from(ist(TODAY, 8)), Timestamp.from(ist(TODAY, 8)));
        UUID id = id(ask(rajuLogin, TODAY.toString(), "2026-12-18"));
        Reply r = post("/salon/leave-requests/" + id + "/approve", null, owner);
        assertThat(r.status()).as(r.text()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("BLOCK_CONFLICTS");
        assertThat(list(map(map(r.body()).get("details")).get("appointments"))).singleElement()
                .satisfies(a -> assertThat(a.get("id")).isEqualTo(breakEarlier.toString()));
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).containsEntry("status", "WAITING");
        assertThat(count("appointments WHERE kind = 'BLOCK' AND block_type = 'LEAVE'")).isZero();
    }

    // ---------- lapsing and closing ----------

    @Test
    void aRequestStillWaitingAfterItsLastDayLapsesAndTheBarberIsToldItWasntAnswered() {
        UUID id = id(ask(rajuLogin, TODAY.toString(), TODAY.toString()));
        CLOCK.set(TODAY.atTime(23, 59).atZone(IST).toInstant());
        assertThat(job.runOnce()).as("its last day hasn't ended").isZero();
        CLOCK.set(TODAY.plusDays(1).atStartOfDay(IST).toInstant().plusSeconds(60));
        // Before the job: answered as lapsed, gone from the week
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).containsEntry("status", "LAPSED");
        assertThat(list(map(get("/salon/week", owner).body()).get("requests"))).isEmpty();
        Reply late = post("/salon/leave-requests/" + id + "/approve", null, owner);
        assertThat(late.code()).isEqualTo("WRONG_STATUS");
        assertThat(map(map(late.body()).get("details"))).containsEntry("status", "LAPSED");
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();

        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM leave_requests WHERE id = ?", String.class, id))
                .isEqualTo("LAPSED");
        assertThat(jdbc.queryForList("SELECT user_id, url, title, body FROM notification_jobs "
                + "WHERE type = 'SALON_LEAVE_LAPSED'")).singleElement().satisfies(n -> {
                    assertThat(n.get("user_id")).isEqualTo(rajuLogin);
                    assertThat(n.get("url")).isEqualTo("/salon/leave");
                    assertThat(n.get("title")).isEqualTo("Leave request not answered");
                    assertThat(n.get("body")).isEqualTo("17 Dec. Ask the owner.");
                });
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_DECLINED'")).as("never a no").isZero();
        assertThat(job.runOnce()).as("told once").isZero();
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_LAPSED'")).isEqualTo(1);
    }

    @Test
    void askingAgainLapsesOneWhoseLastDayEndedSoItNeverBlocksANewRequest() {
        UUID old = id(ask(rajuLogin, TODAY.toString(), TODAY.toString()));
        CLOCK.set(TODAY.plusDays(1).atTime(9, 0).atZone(IST).toInstant());
        Reply ask = ask(rajuLogin, "2026-12-28", "2026-12-29");
        assertThat(ask.status()).as(ask.text()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT status FROM leave_requests WHERE id = ?", String.class, old))
                .isEqualTo("LAPSED");
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_LAPSED' AND user_id = '" + rajuLogin + "'"))
                .isEqualTo(1);
        assertThat(job.runOnce()).isZero();
    }

    @Test
    void waitingRequestsCloseWhenTheSalonDropsToStartAndTheBarberIsTold() {
        UUID id = id(ask(rajuLogin, "2026-12-24", "2026-12-26"));
        assertThat(job.runOnce()).as("still on Grow").isZero();
        start();
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM leave_requests WHERE id = ?", String.class, id))
                .isEqualTo("CLOSED");
        assertThat(jdbc.queryForList("SELECT user_id, url, title, body FROM notification_jobs "
                + "WHERE type = 'SALON_LEAVE_CLOSED'")).singleElement().satisfies(n -> {
                    assertThat(n.get("user_id")).isEqualTo(rajuLogin);
                    assertThat(n.get("url")).isEqualTo("/salon/leave");
                    assertThat(n.get("title")).isEqualTo("Leave request closed");
                    assertThat(n.get("body")).isEqualTo("24 Dec – 26 Dec. Ask the owner.");
                });
        // His own still shows what happened, on Start too
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).containsEntry("status", "CLOSED");
        assertThat(post("/salon/leave-requests/" + id + "/approve", null, owner).code()).isEqualTo("PLAN_FEATURE");
        assertThat(job.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_CLOSED'")).isEqualTo(1);
    }

    /** Nikhil's A4: Raju left with a request waiting, and his profile is Kavitha's now. */
    @Test
    void aWaitingRequestOfTheOneBeforeNeverBecomesTheNextOnes() {
        UUID id = id(ask(rajuLogin, "2026-12-24", "2026-12-26"));
        assertThat(rename(raju, "Rajesh", true).status()).isEqualTo(200);
        assertThat(map(get("/salon/leave-requests/mine", rajuLogin).body())).as("a corrected name").containsEntry("status", "WAITING");
        Reply next = rename(raju, "Kavitha", false);
        assertThat(next.status()).as(next.text()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM leave_requests WHERE id = ?", String.class, id)).isEqualTo("CLOSED");
        assertThat(list(map(get("/salon/week", owner).body()).get("requests"))).isEmpty();
        Reply late = post("/salon/leave-requests/" + id + "/approve", null, owner);
        assertThat(late.code()).as(late.text()).isEqualTo("WRONG_STATUS");
        assertThat(map(map(late.body()).get("details"))).containsEntry("status", "CLOSED");
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();
        assertThat(count("notification_jobs WHERE type = 'SALON_LEAVE_CLOSED'")).as("no message, as with a removal").isZero();

        UUID kavitha = login(raju, "Kavitha");
        assertThat(get("/salon/leave-requests/mine", kavitha).text()).as("not hers").isEqualTo("null");
        assertThat(ask(kavitha, "2027-01-05", "2027-01-06").status()).isEqualTo(201);
    }

    /** Nikhil's B1: he left by himself, or his sign-in was taken away, so nothing is asked about the next name. */
    @Test
    void aWaitingRequestOfSomebodyWhoseSignInIsGoneEndsWithTheNextName() {
        for (boolean leftByHimself : new boolean[] {true, false}) {
            UUID barber = leftByHimself ? raju : suresh;
            UUID who = leftByHimself ? rajuLogin : sureshLogin;
            UUID id = id(ask(who, "2026-12-24", "2026-12-26"));
            Reply gone = leftByHimself ? post("/shops/me/leave", Map.of(), who) : delete("/salon/staff/" + barber + "/login", owner);
            assertThat(gone.status()).as(gone.text()).isBetween(200, 204);
            assertThat(unasked(barber, leftByHimself ? "RAJU" : "SURESH").status()).isEqualTo(200);
            assertThat(status(id)).as("only capitals: the same name").isEqualTo("WAITING");

            Reply next = unasked(barber, leftByHimself ? "Kavitha" : "Lakshmi");
            assertThat(next.status()).as(next.text()).isEqualTo(200);
            assertThat(status(id)).isEqualTo("CLOSED");
            assertThat(list(map(get("/salon/week", owner).body()).get("requests"))).isEmpty();
            UUID theirs = login(barber, "Next");
            assertThat(get("/salon/leave-requests/mine", theirs).text()).isEqualTo("null");
            Reply asked = ask(theirs, "2027-01-05", "2027-01-06");
            assertThat(asked.status()).as(asked.text()).isEqualTo(201);
            assertThat(delete("/salon/leave-requests/" + id(asked), theirs).status()).isEqualTo(204);
        }
    }

    private String status(UUID request) {
        return jdbc.queryForObject("SELECT status FROM leave_requests WHERE id = ?", String.class, request);
    }

    /** Another name, without samePerson. */
    private Reply unasked(UUID barber, String name) {
        return call(HttpMethod.PATCH, "/salon/staff/" + barber, Map.of("version", version(barber), "name", name), owner);
    }

    /** Two servers: he asks at the very moment his profile becomes somebody else's. */
    @Test
    void askingAtTheMomentOfTheNewPersonLeavesNothingWaiting() throws Exception {
        for (int i = 0; i < 6; i++) {
            UUID who = i == 0 ? rajuLogin : login(raju, "Barber " + i);
            String name = "Person " + (char) ('A' + i);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Reply> asked = pool.submit(() -> {
                    go.await();
                    return ask(who, "2026-12-24", "2026-12-26");
                });
                Future<Reply> renamed = pool.submit(() -> {
                    go.await();
                    return rename(raju, name, false);
                });
                go.countDown();
                assertThat(asked.get().status()).as(asked.get().text()).isIn(201, 401, 403, 404, 409);
                if (renamed.get().status() != 200) {
                    assertThat(renamed.get().code()).as(renamed.get().text()).isEqualTo("TRY_AGAIN");
                    assertThat(rename(raju, name, false).status()).isEqualTo(200);
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(count("leave_requests WHERE staff_id = '" + raju + "' AND status = 'WAITING'")).isZero();
        }
    }

    @Test
    void theJobGoesThroughManySalonsAPageAtATime() {
        // Salons on Start with a waiting request each, more than one page (the batch is 200): all close
        for (int i = 0; i < 205; i++) {
            UUID shop = UUID.randomUUID();
            UUID requestId = UUID.randomUUID();
            jdbc.update("INSERT INTO leave_requests (id, shop_id, staff_id, from_day, to_day, status, asked_by, "
                    + "asked_at) VALUES (?, ?, ?, ?, ?, 'WAITING', ?, now())", requestId, shop, UUID.randomUUID(),
                    TODAY.plusDays(3), TODAY.plusDays(4), owner);
        }
        UUID ours = id(ask(rajuLogin, "2026-12-24", "2026-12-26"));
        assertThat(job.runOnce()).isEqualTo(205);
        assertThat(count("leave_requests WHERE status = 'CLOSED'")).isEqualTo(205);
        assertThat(jdbc.queryForObject("SELECT status FROM leave_requests WHERE id = ?", String.class, ours))
                .as("Grow keeps it").isEqualTo("WAITING");
    }

    // ---------- helpers ----------

    private Reply ask(UUID who, String from, String to) {
        return post("/salon/leave-requests", Map.of("from", from, "to", to), who);
    }

    private static void assertInvalid(Reply r, String field) {
        assertThat(r.status()).as(r.text()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(map(map(r.body()).get("details"))).containsKey(field);
    }

    private void start() {
        jdbc.update("UPDATE salon_plans SET plan = 'START' WHERE shop_id = ?", salon);
    }

    private void holiday(LocalDate day) {
        jdbc.update("INSERT INTO salon_closed_days (id, shop_id, day, starts_at, ends_at, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, now())", UUID.randomUUID(), salon, day,
                Timestamp.from(ist(day, 0)), Timestamp.from(ist(day.plusDays(1), 0)), owner);
    }

    private Object version(UUID barber) {
        return list(get("/salon/staff", owner).body()).stream()
                .filter(s -> barber.toString().equals(s.get("id"))).findFirst().orElseThrow().get("version");
    }

    private Reply rename(UUID barber, String name, boolean samePerson) {
        return call(HttpMethod.PATCH, "/salon/staff/" + barber, Map.of("version", version(barber), "name", name, "samePerson", samePerson), owner);
    }

    private void switchOff(UUID barber) {
        Object version = version(barber);
        Reply r = call(HttpMethod.PATCH, "/salon/staff/" + barber, Map.of("version", version, "active", false), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    /**
     * Four weeks before this one with visits at 10, 11, 3 PM and 7 PM every open day, and two more at 6 PM on
     * Saturdays: the Dashboard's busiest window is Saturday 6 to 8 PM (as SalonDashboardIntegrationTest).
     */
    private void busyWeeks() {
        for (LocalDate d = LocalDate.of(2026, 11, 16); d.isBefore(LocalDate.of(2026, 12, 14)); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() == 7) {
                continue;
            }
            List<Integer> hours = new ArrayList<>(List.of(10, 11, 15, 19));
            if (d.getDayOfWeek().getValue() == 6) {
                hours.addAll(List.of(18, 18));
            }
            for (int h : hours) {
                visit(ist(d, h), suresh);
            }
        }
    }

    private void visit(Instant at, UUID staff) {
        appointment("WALK_IN", "COMPLETED", at, staff, null);
    }

    private UUID booking(UUID staff, Instant at) {
        UUID customer = person("Customer");
        return appointment("BOOKING", "CONFIRMED", at, staff, customer);
    }

    private UUID appointment(String kind, String status, Instant at, UUID staff, UUID customer) {
        UUID id = UUID.randomUUID();
        boolean booking = customer != null;
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, guest_name, "
                        + "start_code, starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, salon, staff, kind, customer, booking ? "T" + String.format("%07d", ++phones) : null, null,
                booking ? "1234" : null, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), status,
                booking ? customer : owner, Timestamp.from(at), Timestamp.from(at));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 15000, false)", id, haircut);
        return id;
    }

    private void block(UUID staff, String type, Instant from, Instant to) {
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'BLOCK', ?, ?, ?, 'BLOCKED', ?, ?, ?)",
                UUID.randomUUID(), salon, staff, type, Timestamp.from(from), Timestamp.from(to), owner,
                Timestamp.from(from), Timestamp.from(from));
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "94" + String.format("%08d", ++phones));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private UUID login(UUID barber, String name) {
        UUID login = person(name);
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", login, barber);
        TestData.member(jdbc, salon, login, "BARBER");
        return login;
    }

    /** A barber with these shifts ("HH:MM" pairs) on each day from {@code firstDay} to Saturday. */
    private UUID barber(String name, int firstDay, List<String> shifts) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", List.of(haircut)),
                owner);
        assertThat(s.status()).as(s.text()).isEqualTo(200);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = firstDay; day <= 6; day++) {
            for (int i = 0; i < shifts.size(); i += 2) {
                hours.add(Map.of("weekday", day, "start", shifts.get(i), "end", shifts.get(i + 1)));
            }
        }
        Reply h = put("/salon/staff/" + id + "/hours", Map.of("version", map(s.body()).get("version"), "hours",
                hours), owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        return id;
    }

    private static Map<String, Object> service() {
        Map<String, Object> body = new HashMap<>();
        body.put("name", "Haircut");
        body.put("durationMinutes", 30);
        body.put("pricePaise", 15000);
        body.put("returnAfterDays", 21);
        return body;
    }

    private static Map<String, Object> line(Map<String, Object> day, String name) {
        return list(day.get("barbers")).stream().filter(b -> name.equals(b.get("name"))).findFirst().orElseThrow();
    }

    private static Instant ist(LocalDate day, int hour) {
        return day.atTime(hour, 0).atZone(IST).toInstant();
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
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

    private Reply delete(String path, UUID who) {
        return call(HttpMethod.DELETE, path, null, who);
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
        Object parsed = text.isBlank() || "null".equals(text.trim()) ? Map.of() : JSON.readValue(text, Object.class);
        String type = res.getHeaders().getContentType() == null ? "" : res.getHeaders().getContentType().toString();
        return new Reply(status, parsed, text, type);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object json) {
        return (List<Map<String, Object>>) json;
    }

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) map(r.body()).get("id"));
    }

    private record Reply(int status, Object body, String text, String contentType) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
