package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.repo.SalonSummaryStore;
import in.apnidukan.salon.service.SalonDaySummaryJob;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pro's advanced insights (api.md §5) end to end: "Did my offer work?" and the Monday summary. Real Postgres and Redis,
 * the real sign-in tokens, a clock the test moves; offers and visits written directly (past days the API refuses).
 *
 * "Now" is Thursday 17 Dec 2026, 12:00 in India. Sharma Hair is on Pro (a salon_plans row), approved on 1 Nov 2026.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, ProInsightsIntegrationTest.Clocked.class})
class ProInsightsIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    @TestConfiguration
    static class Clocked {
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
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired SalonDaySummaryJob summaries;
    @Autowired SalonSummaryStore summaryStore;

    RestClient http;
    UUID owner;
    UUID helper;
    UUID salon;
    UUID haircut;
    UUID ravi;
    int numbers;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl(base()).build();
        TestData.clean(jdbc);
        CLOCK.set(NOW);
        numbers = 0;
        owner = person("Owner");
        helper = person("Helper");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        TestData.member(jdbc, salon, helper, "HELPER");
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        approvedOn(salon, india("2026-11-01T10:00"));
        plan(salon, "PRO");
        haircut = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, "
                + "sort_order, version, created_at, updated_at) VALUES (?, ?, 'Haircut', 30, 15000, false, true, 0, 0, "
                + "now(), now())", haircut, salon);
        ravi = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Ravi', true, 0, now(), now())", ravi, salon);
    }

    // ---------- Did my offer work? ----------

    @Test
    void anEndedOffersVisitsInItsHoursAgainstTheSameHoursOnTheDaysJustBefore() {
        // 7-9 Dec, 2 PM to 5 PM: 3 days, so "usually" is 4-6 Dec, 2 PM to 5 PM
        UUID offer = offer(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 9), 14 * 60, 17 * 60, null,
                india("2026-12-01T09:00"));
        for (String t : new String[] {"2026-12-07T14:00", "2026-12-07T16:59", "2026-12-08T15:00", "2026-12-09T14:30",
                "2026-12-09T16:00"}) {
            visit("Venu", india(t));
        }
        visit("Venu", india("2026-12-07T13:59"));   // before its hours
        visit("Venu", india("2026-12-09T17:00"));   // its hours end at 5 PM
        visit("Venu", india("2026-12-10T15:00"));   // after its days
        for (String t : new String[] {"2026-12-04T14:00", "2026-12-05T16:30", "2026-12-06T15:00"}) {
            visit("Venu", india(t));
        }
        visit("Venu", india("2026-12-03T15:00"));   // before the 3 days just before
        visit("Venu", india("2026-12-05T18:00"));   // outside the hours
        cancelled(india("2026-12-08T15:30"));       // not a visit
        assertThat(result(offer, owner)).isEqualTo(Map.of("visits", 5, "usual", 3));
        assertThat(result(offer, helper)).as("helpers see it too").isEqualTo(Map.of("visits", 5, "usual", 3));
    }

    @Test
    void anOfferEndedEarlyCountsTheHoursItRanAndTheSameJustBefore() {
        // 14-20 Dec all day, ended on the 15th at noon: 14 Dec, and 15 Dec until noon; before: 12 Dec, 13 Dec to noon
        UUID offer = offer(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20), null, null,
                india("2026-12-15T12:00"), india("2026-12-10T09:00"));
        visit("Venu", india("2026-12-14T00:00"));   // midnight: the first minute of its first day
        visit("Venu", india("2026-12-15T11:59"));
        visit("Venu", india("2026-12-15T12:00"));   // ended
        visit("Venu", india("2026-12-16T10:00"));   // its days, but it was ended
        visit("Venu", india("2026-12-12T23:59"));
        visit("Venu", india("2026-12-13T11:00"));
        visit("Venu", india("2026-12-13T13:00"));   // after noon on the day mirrored
        visit("Venu", india("2026-12-11T23:59"));   // before
        assertThat(result(offer, owner)).isEqualTo(Map.of("visits", 2, "usual", 2));
    }

    @Test
    void noUsuallyWhenTheSalonWasntOnClozestForTheWholePeriodBefore() {
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approvedOn(salon, india("2026-12-05T10:00"));   // after 4 Dec, 2 PM: the period before began earlier
        UUID offer = offer(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 9), 14 * 60, 17 * 60, null,
                india("2026-12-06T09:00"));
        visit("Venu", india("2026-12-08T15:00"));
        Map<String, Object> r = result(offer, owner);
        assertThat(r).containsEntry("visits", 1).containsEntry("usual", null);
        // Approved exactly at the start of the period before: it counts
        jdbc.update("DELETE FROM shop_events WHERE shop_id = ?", salon);
        approvedOn(salon, india("2026-12-04T14:00"));
        assertThat(result(offer, owner)).containsEntry("usual", 0);
    }

    @Test
    void acrossTheNewYearTheDaysBeforeAreLastYears() {
        CLOCK.set(india("2027-01-05T12:00"));
        UUID offer = offer(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 2), null, null, null,
                india("2026-12-28T09:00"));
        visit("Venu", india("2027-01-01T00:30"));
        visit("Venu", india("2026-12-31T23:30"));   // the day before: "usually"
        visit("Venu", india("2026-12-30T10:00"));
        visit("Venu", india("2026-12-29T23:59"));   // three days before: neither
        assertThat(result(offer, owner)).isEqualTo(Map.of("visits", 1, "usual", 2));
    }

    @Test
    void onlyEndedOffersOfThisSalonOnProByItsOwnerAndHelpers() {
        UUID running = offer(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20), null, null, null,
                india("2026-12-10T09:00"));
        assertThat(get("/salon/offers/" + running + "/result", owner).code()).isEqualTo("WRONG_STATUS");
        // Its last day was yesterday: over
        UUID over = offer(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 16), null, null, null,
                india("2026-12-10T09:00"));
        assertThat(get("/salon/offers/" + over + "/result", owner).status()).isEqualTo(200);
        assertThat(get("/salon/offers/" + UUID.randomUUID() + "/result", owner).code()).isEqualTo("OFFER_NOT_FOUND");
        UUID barber = person("Ravi");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barber, ravi);
        TestData.member(jdbc, salon, barber, "BARBER");
        assertThat(get("/salon/offers/" + over + "/result", barber).code()).isEqualTo("NOT_ALLOWED");
        plan(salon, "GROW");
        assertThat(get("/salon/offers/" + over + "/result", owner).code()).isEqualTo("PLAN_FEATURE");
    }

    @Test
    void theOffersListAsksForItsEndedOffersInOneCall() {
        UUID first = offer(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 9), 14 * 60, 17 * 60, null,
                india("2026-12-01T09:00"));
        UUID second = offer(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20), null, null,
                india("2026-12-15T12:00"), india("2026-12-10T09:00"));
        UUID running = offer(LocalDate.of(2026, 12, 16), LocalDate.of(2026, 12, 20), null, null, null,
                india("2026-12-10T09:00"));
        visit("Venu", india("2026-12-08T15:00"));
        visit("Venu", india("2026-12-14T10:00"));
        Reply r = get("/salon/offers/results?ids=" + second + "," + running + "," + UUID.randomUUID() + "," + first,
                owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat((List<?>) map(r.body()).get("results")).hasSize(2);
        assertThat(map(((List<?>) map(r.body()).get("results")).get(0))).containsEntry("offerId", second.toString())
                .containsEntry("visits", 1).containsEntry("usual", 0);
        assertThat(map(((List<?>) map(r.body()).get("results")).get(1))).containsEntry("offerId", first.toString())
                .containsEntry("visits", 1).containsEntry("usual", 0);
        // The same numbers as one at a time
        assertThat(result(first, owner)).isEqualTo(Map.of("visits", 1, "usual", 0));
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 31; i++) {
            many.append(i == 0 ? "" : ",").append(UUID.randomUUID());
        }
        assertThat(get("/salon/offers/results?ids=" + many, owner).code()).isEqualTo("VALIDATION_FAILED");
        plan(salon, "GROW");
        assertThat(get("/salon/offers/results?ids=" + first, owner).code()).isEqualTo("PLAN_FEATURE");
    }

    // ---------- the Monday summary ----------

    @Test
    void mondayAtEightTheProOwnerGetsLastWeeksNumbersOnceOpeningTheDashboard() {
        // Last week: Monday 14 Dec 00:00 to Sunday 20 Dec 23:59 (India)
        visit("Ravi K", india("2026-12-14T00:05"));   // just after midnight on Monday: last week
        visit("Venu", india("2026-12-16T10:00"));
        visit("Sita", india("2026-12-20T23:50"));     // Sunday night: last week
        visit("Venu", india("2026-12-07T10:00"));     // the week before (Venu: not new)
        visit("Gopi", india("2026-12-13T23:59"));     // the week before
        CLOCK.set(india("2026-12-21T07:59"));
        summaries.runOnce();
        assertThat(count("notification_jobs WHERE type = 'SALON_WEEK_SUMMARY'")).as("not before 8").isZero();
        CLOCK.set(india("2026-12-21T08:01"));
        visit("Hari", india("2026-12-21T00:10"));     // this week: not counted
        summaries.runOnce();
        List<Map<String, Object>> sent = jdbc.queryForList("SELECT user_id, title, body, url FROM notification_jobs "
                + "WHERE type = 'SALON_WEEK_SUMMARY'");
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).containsEntry("user_id", owner).containsEntry("title", "Last week: 3 visits")
                .containsEntry("body", "The week before: 2. ₹450 recorded, 2 new customers.")
                .containsEntry("url", "/salon/dashboard");
        // Once a Monday
        CLOCK.set(india("2026-12-21T08:30"));
        summaries.runOnce();
        assertThat(count("notification_jobs WHERE type = 'SALON_WEEK_SUMMARY'")).isEqualTo(1);
        // Not on a Tuesday
        jdbc.update("DELETE FROM salon_summary_sent WHERE kind = 'WEEKLY'");
        jdbc.update("DELETE FROM salon_summary_done WHERE kind = 'WEEKLY'");
        CLOCK.set(india("2026-12-22T08:30"));
        summaries.runOnce();
        assertThat(count("notification_jobs WHERE type = 'SALON_WEEK_SUMMARY'")).isEqualTo(1);
    }

    @Test
    void theMondaySummaryGoesUntil1059AndToASalonInItsProTrial() {
        // I: the window is 8:00 to 10:59 India time; a salon in its free trial is on Pro (its subscription, no
        // salon_plans row) and gets it
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                        + "VALUES (?, ?, ?, now(), now())", salon, java.sql.Timestamp.from(india("2027-01-10T10:00")),
                java.sql.Timestamp.from(india("2027-01-14T00:00")));
        visit("Venu", india("2026-12-16T10:00"));
        CLOCK.set(india("2026-12-21T11:00"));
        summaries.runOnce();
        assertThat(count("notification_jobs WHERE type = 'SALON_WEEK_SUMMARY'")).as("11:00: too late").isZero();
        CLOCK.set(india("2026-12-21T10:59"));
        summaries.runOnce();
        assertThat(count("notification_jobs WHERE type = 'SALON_WEEK_SUMMARY' AND user_id = '" + owner + "'"))
                .as("10:59, in the Pro trial").isEqualTo(1);
    }

    @Test
    void notSentWithoutVisitsLastWeekNorBelowProNorWhenTheOwnerSwitchedItOff() {
        // A Pro salon closed all last week (visits only the week before): nothing to say
        visit("Venu", india("2026-12-08T10:00"));
        // A Grow salon with visits last week
        UUID growOwner = person("Grow owner");
        UUID grow = UUID.randomUUID();
        TestData.salon(jdbc, grow, growOwner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", grow);
        plan(grow, "GROW");
        UUID imran = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Imran', true, 0, now(), now())", imran, grow);
        visitAt(grow, imran, "Venu", india("2026-12-16T10:00"));
        // Another Pro salon whose owner switched it off
        UUID offOwner = person("Off owner");
        UUID off = UUID.randomUUID();
        TestData.salon(jdbc, off, offOwner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", off);
        plan(off, "PRO");
        UUID suresh = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Suresh', true, 0, now(), now())", suresh, off);
        visitAt(off, suresh, "Venu", india("2026-12-16T10:00"));
        Reply switched = put("/salon/summaries", Map.of("weekly", false), offOwner);
        assertThat(switched.status()).as(switched.text()).isEqualTo(200);
        assertThat(map(switched.body())).containsEntry("weekly", false).containsEntry("morning", true);

        CLOCK.set(india("2026-12-21T08:05"));
        summaries.runOnce();
        assertThat(count("notification_jobs WHERE type = 'SALON_WEEK_SUMMARY'")).isZero();
        assertThat(count("salon_summary_done WHERE kind = 'WEEKLY'")).as("the next rounds skip the search")
                .isZero();
        summaries.runOnce();
        assertThat(count("salon_summary_done WHERE kind = 'WEEKLY'")).isEqualTo(1);
    }

    @Test
    void theMondayChoiceIsAProOwnersOnly() {
        Map<String, Object> mine = map(get("/salon/summaries", owner).body());
        assertThat(mine).containsEntry("weekly", true);
        assertThat(map(get("/salon/summaries", helper).body())).containsEntry("weekly", null);
        assertThat(put("/salon/summaries", Map.of("weekly", false), helper).code()).isEqualTo("OWNER_ONLY");
        assertThat(map(put("/salon/summaries", Map.of("weekly", false), owner).body())).containsEntry("weekly", false)
                .containsEntry("evening", true);
        plan(salon, "GROW");
        assertThat(map(get("/salon/summaries", owner).body())).containsEntry("weekly", null);
        assertThat(put("/salon/summaries", Map.of("weekly", true), owner).code()).isEqualTo("PLAN_FEATURE");
        // The other two stay anyone's
        assertThat(put("/salon/summaries", Map.of("morning", false), owner).status()).isEqualTo(200);
    }

    @Test
    void aWeekAcrossTheNewYearCountsBothSides() {
        // Monday 4 Jan 2027: last week is 28 Dec to 3 Jan
        visit("Venu", india("2026-12-31T22:00"));
        visit("Sita", india("2027-01-01T00:10"));
        visit("Gopi", india("2027-01-03T23:59"));
        visit("Venu", india("2026-12-25T10:00"));   // the week before
        SalonSummaryStore.Week week = summaryStore.week(salon, india("2026-12-21T00:00"), india("2026-12-28T00:00"),
                india("2027-01-04T00:00"));
        assertThat(week).isEqualTo(new SalonSummaryStore.Week(3, 1, 45_000, 2));
    }

    // ---------- helpers ----------

    private Map<String, Object> result(UUID offer, UUID who) {
        Reply r = get("/salon/offers/" + offer + "/result", who);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return map(r.body());
    }

    private UUID offer(LocalDate starts, LocalDate ends, Integer fromMin, Integer toMin, Instant endedAt,
                       Instant createdAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, from_min, "
                        + "to_min, ended_at, notified, created_by, created_at) VALUES (?, ?, 20, true, ?, ?, ?, ?, ?, 0, ?, ?)",
                id, salon, starts, ends, fromMin, toMin, endedAt == null ? null : Timestamp.from(endedAt), owner,
                Timestamp.from(createdAt));
        return id;
    }

    private void visit(String name, Instant start) {
        visitAt(salon, ravi, name, start);
    }

    /** A completed walk-in of {@code name} (a haircut, ₹150), written as the automatic end leaves it. */
    private void visitAt(UUID shop, UUID barber, String name, Instant start) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, ?, 'COMPLETED', ?, ?, ?)",
                id, shop, barber, name, Timestamp.from(start), Timestamp.from(start.plus(Duration.ofMinutes(30))), owner,
                Timestamp.from(start), Timestamp.from(start));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 15000, false)", id, haircut);
    }

    private void cancelled(Instant start) {
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', 'X', ?, ?, 'CANCELLED_BY_SALON', "
                        + "?, ?, ?)", UUID.randomUUID(), salon, ravi, Timestamp.from(start),
                Timestamp.from(start.plus(Duration.ofMinutes(30))), owner, Timestamp.from(start), Timestamp.from(start));
    }

    private void approvedOn(UUID shop, Instant at) {
        jdbc.update("INSERT INTO shop_events (id, shop_id, at, by_admin, event) VALUES (?, ?, ?, true, 'APPROVED')",
                UUID.randomUUID(), shop, Timestamp.from(at));
    }

    private void plan(UUID shop, String plan) {
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now()) "
                + "ON CONFLICT (shop_id) DO UPDATE SET plan = EXCLUDED.plan", shop, plan);
    }

    private static Instant india(String localTime) {
        return LocalDateTime.parse(localTime).atZone(INDIA).toInstant();
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "94" + String.format("%08d", ++numbers));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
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

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path))
                .headers(h -> h.setBearerAuth(token(who)));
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
        return new Reply(status, parsed, text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    private record Reply(int status, Object body, String text) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
