package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.OfferMessageJob;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When an offer's message goes and to whom (V283), end to end against real Postgres: 9:00 to 20:35, at most one a week
 * from a salon to a person, everything checked again as it goes, and a big salon's in slices.
 *
 * "Now" is Thursday 10 Dec 2026, 10:00 in India. The salon is open every day 10:00-21:00; Raju does its haircut (₹200)
 * and beard trim (₹100), at these prices since 1 September.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, OfferMessagesIntegrationTest.Fakes.class})
class OfferMessagesIntegrationTest {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    static final Instant SEPTEMBER = at("2026-09-01T10:00");
    static final Instant NOW = at("2026-12-10T10:00");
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
        registry.add("app.jobs.offer-prices-batch", () -> "2");   // the job's paging is gone through
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired AutoEndJob autoEnd;
    @Autowired in.apnidukan.salon.repo.OfferMessageStore messages;
    @Autowired List<in.apnidukan.common.context.AccountDeletionListener> deletions;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired OfferMessageJob job;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID beard;
    UUID raju;
    int phones;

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
        phones = 0;
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        CLOCK.set(SEPTEMBER);
        haircut = add("Haircut", 20000);
        beard = add("Beard trim", 10000);
        Reply hours = put("/salon/hours", Map.of("days", week("10:00", "21:00")), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        raju = barber("Raju", List.of(haircut, beard), "10:00", "21:00");
        CLOCK.set(NOW);
    }

    // ---------- when ----------

    @Test
    void inTheDayItGoesWithinTheMinuteAndOnlyOnceAWeek() {
        UUID asha = person();
        completedVisit(asha);
        Map<String, Object> first = offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null);
        Object plan = field(preview(first), "message");
        assertThat(field(plan, "goes")).isEqualTo(true);
        assertThat(field(plan, "now")).isEqualTo(true);
        assertThat(field(plan, "at")).isEqualTo(NOW.toString());
        assertThat(field(plan, "customers")).isEqualTo(1);
        assertThat(field(plan, "alreadyHad")).isEqualTo(Map.of("count", 0, "fewerThan5", false));
        assertThat(field(plan, "why")).isNull();
        Reply published = publish(first);
        assertThat(field(published.body(), "message")).isEqualTo(message("WAITING", NOW, 1));
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER'")).isZero();
        CLOCK.advance(Duration.ofSeconds(20));
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(job.runOnce()).isZero();
        assertThat(field(listed(offerId(published)), "message"))
                .isEqualTo(message("SENT", NOW.plusSeconds(20), 1));

        // Another offer in the same week: she had one; somebody new gets it
        Map<String, Object> second = offer(20, List.of(beard), "2026-12-17", "2026-12-31", null, null);
        CLOCK.set(at("2026-12-16T20:00"));
        plan = field(preview(second), "message");
        assertThat(field(plan, "goes")).isEqualTo(false);
        assertThat(field(plan, "why")).isEqualTo("ALL_HAD_ONE");
        assertThat(field(plan, "at")).isNull();
        assertThat(field(plan, "alreadyHad")).isEqualTo(few());
        visitOf(person(), at("2026-10-06T12:00"));
        plan = field(preview(second), "message");
        assertThat(field(plan, "customers")).isEqualTo(1);
        assertThat(field(plan, "alreadyHad")).isEqualTo(few());
        // Seven days later (counted in India days: earlier in the day too) it is her turn again
        CLOCK.set(at("2026-12-17T09:00"));
        assertThat(field(field(preview(second), "message"), "customers")).isEqualTo(2);
        publish(second);
        assertThat(job.runOnce()).isEqualTo(2);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER' AND user_id = '" + asha + "'")).isEqualTo(2);
        assertThat(count("salon_message_turns WHERE last_on <> '2026-12-17'")).isZero();
    }

    @Test
    void lateOnesWaitForNineAndEndingOneFirstUsesUpNobodysWeek() {
        UUID asha = person();
        completedVisit(asha);
        Map<String, Object> body = offer(20, List.of(haircut), "2026-12-10", "2026-12-12", null, null);
        CLOCK.set(at("2026-12-10T08:59"));
        assertThat(field(field(preview(body), "message"), "at")).isEqualTo(at("2026-12-10T09:00").toString());
        CLOCK.set(at("2026-12-10T20:34"));
        assertThat(field(field(preview(body), "message"), "now")).isEqualTo(true);
        CLOCK.set(at("2026-12-10T20:35"));
        Object plan = field(preview(body), "message");
        assertThat(field(plan, "goes")).isEqualTo(true);
        assertThat(field(plan, "now")).isEqualTo(false);
        Reply held = publish(body);
        assertThat(field(held.body(), "message")).isEqualTo(message("WAITING", at("2026-12-11T09:00"), 1));
        assertThat(field(held.body(), "notified")).isEqualTo(1);
        assertThat(job.runOnce()).isZero();
        // A second one meanwhile: the same people get the first
        Map<String, Object> other = offer(20, List.of(beard), "2026-12-11", "2026-12-12", null, null);
        assertThat(field(field(preview(other), "message"), "why")).isEqualTo("ANOTHER_WAITING");
        assertThat(field(publish(other).body(), "message")).isEqualTo(message("NONE", null, 0));

        Reply ended = post("/salon/offers/" + offerId(held) + "/end", Map.of(), owner);
        assertThat(field(ended.body(), "message")).isEqualTo(message("NONE", null, 0));
        assertThat(field(ended.body(), "notified")).isEqualTo(0);
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isZero();
        assertThat(count("salon_message_turns")).isZero();

        CLOCK.set(at("2026-12-10T21:30"));
        Reply again = publish(offer(25, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        CLOCK.set(at("2026-12-11T08:59"));
        assertThat(job.runOnce()).isZero();
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(field(listed(offerId(again)), "message")).isEqualTo(message("SENT", at("2026-12-11T09:00"), 1));
    }

    @Test
    void noMessageWhenItIsOverBeforeNineOrThereIsNobody() {
        CLOCK.set(at("2026-12-10T20:40"));
        Map<String, Object> tonight = offer(20, List.of(haircut), "2026-12-10", "2026-12-10", null, null);
        assertThat(field(field(preview(tonight), "message"), "why")).isEqualTo("OVER_BEFORE");
        assertThat(field(field(preview(offer(20, List.of(haircut), "2026-12-10", "2026-12-11", null, null)),
                "message"), "why")).isEqualTo("NO_CUSTOMERS");
        completedVisit(person());
        CLOCK.set(at("2026-12-10T20:40"));
        Reply published = publish(tonight);
        assertThat(published.status()).as(published.text()).isEqualTo(201);
        assertThat(field(published.body(), "message")).isEqualTo(message("NONE", null, 0));
        assertThat(count("salon_offer_messages")).isZero();
        // Nothing lower: that is why, whatever the hour
        CLOCK.set(at("2026-12-11T10:00"));
        assertThat(field(field(preview(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null)),
                "message"), "why")).isEqualTo("NOTHING_LOWER");
    }

    // ---------- checked again as it goes ----------

    @Test
    void everythingIsCheckedAgainAsItGoes() {
        UUID asha = person();
        completedVisit(asha);
        // Suspended meanwhile
        heldAndRun(() -> jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon), 0);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        // Nobody does the haircut any more
        heldAndRun(() -> skills(List.of(beard)), 0);
        skills(List.of(haircut, beard));
        // She stopped the salon
        heldAndRun(() -> put("/salons/" + salon + "/messages", Map.of("on", false), asha), 0);
        put("/salons/" + salon + "/messages", Map.of("on", true), asha);
        assertThat(count("salon_message_turns")).as("nobody's week was used").isZero();
        assertThat(count("salon_offers WHERE notified <> 0")).isZero();
        // As it was: it goes
        heldAndRun(() -> { }, 1);
        // His list price fell to the offer price: nothing is lower
        jdbc.update("DELETE FROM salon_message_turns");
        heldAndRun(() -> edit(haircut, Map.of("pricePaise", 15000)), 0);
        assertThat(count("salon_message_turns")).isZero();
    }

    @Test
    void aFullOfferTellsNobodyAndAPausedSalonsWaits() {
        UUID asha = person();
        completedVisit(asha);
        UUID ben = person();
        CLOCK.set(at("2026-12-10T21:30"));
        // One haircut fits in it, and Ben books it
        Reply small = publish(offer(20, List.of(haircut), "2026-12-12", "2026-12-12", "11:00", "11:15"));
        assertThat(field(field(small.body(), "message"), "state")).isEqualTo("WAITING");
        Reply booked = book(ben, at("2026-12-12T11:00"), haircut);
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isZero();
        assertThat(field(listed(offerId(small)), "message")).isEqualTo(message("NONE", null, 0));

        Reply paused = publish(offer(20, List.of(beard), "2026-12-11", "2026-12-13", null, null));
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, ?)",
                salon, Timestamp.from(at("2026-12-11T21:00")), owner, Timestamp.from(CLOCK.instant()));
        assertThat(job.runOnce()).isZero();
        assertThat(field(listed(offerId(paused)), "message")).isEqualTo(message("WAITING", at("2026-12-12T09:00"), 1));
        CLOCK.set(at("2026-12-12T09:00"));
        assertThat(job.runOnce()).isEqualTo(1);
    }

    // ---------- many ----------

    @Test
    void aBigSalonsGoesInRoundsToEachOnceAndStopsWhereItIsEnded() throws Exception {
        for (int i = 0; i < 650; i++) {
            visitOf(person(), at("2026-10-01T10:00").minus(Duration.ofHours(i)));
        }
        Reply published = publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(field(field(published.body(), "message"), "customers")).isEqualTo(650);
        // Two servers at the same moment (a lease that ran out): nobody gets two
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = two.submit(job::runOnce);
            Future<Integer> b = two.submit(job::runOnce);
            assertThat(a.get() + b.get()).isEqualTo(650);
        } finally {
            two.shutdownNow();
        }
        assertThat(count("(SELECT DISTINCT user_id FROM notification_jobs WHERE type = 'BOOKING_OFFER') x"))
                .isEqualTo(650);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER' AND channel = 'PUSH'")).isEqualTo(650);

        // One server: 600 a round; ended after the first
        CLOCK.advance(Duration.ofDays(7));
        Reply next = publish(offer(20, List.of(beard), "2026-12-18", "2026-12-19", null, null));
        assertThat(job.runOnce()).isEqualTo(600);
        assertThat(field(field(listed(offerId(next)), "message"), "customers")).isEqualTo(600);
        Reply ended = post("/salon/offers/" + offerId(next) + "/end", Map.of(), owner);
        assertThat(field(ended.body(), "notified")).isEqualTo(600);
        assertThat(field(field(ended.body(), "message"), "state")).isEqualTo("SENT");
        assertThat(job.runOnce()).isZero();
        assertThat(count("salon_message_turns WHERE last_on = '2026-12-17'")).isEqualTo(600);
    }

    @Test
    void turnsGoWithTheAccountAndAfterTheirWeek() {
        UUID asha = person();
        UUID ben = person();
        visitOf(asha, at("2026-10-05T12:00"));
        visitOf(ben, at("2026-10-06T12:00"));
        publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(job.runOnce()).isEqualTo(2);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(
                t -> deletions.forEach(l -> l.accountDeleted(asha, CLOCK.instant())));
        assertThat(count("salon_message_turns WHERE user_id = '" + asha + "'")).isZero();
        CLOCK.set(at("2026-12-16T22:00"));
        job.runOnce();
        assertThat(count("salon_message_turns")).isEqualTo(1);
        CLOCK.set(at("2026-12-17T22:00"));
        job.runOnce();
        assertThat(count("salon_message_turns")).isZero();
    }

    /** An offer published at 21:30, {@code meanwhile}, and the round at 9:00 the next day; then it is ended. */
    private void heldAndRun(Runnable meanwhile, int goes) {
        CLOCK.set(at("2026-12-10T21:30"));
        Reply held = publish(offer(25, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(field(field(held.body(), "message"), "state")).as(held.text()).isEqualTo("WAITING");
        meanwhile.run();
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isEqualTo(goes);
        assertThat(count("salon_offer_messages WHERE due_at IS NOT NULL")).isZero();
        jdbc.update("DELETE FROM salon_offer_messages");
        jdbc.update("DELETE FROM salon_offer_services");
        jdbc.update("DELETE FROM salon_offer_prices");
        jdbc.update("DELETE FROM salon_offers");
    }

    private static Map<String, Object> message(String state, Instant at, int customers) {
        Map<String, Object> m = new HashMap<>();
        m.put("state", state);
        m.put("at", at == null ? null : at.toString());
        m.put("customers", customers);
        return m;
    }

    private static Map<String, Object> few() {
        Map<String, Object> m = new HashMap<>();
        m.put("count", null);
        m.put("fewerThan5", true);
        return m;
    }

    private Object listed(UUID offer) {
        return ((List<?>) get("/salon/offers", owner).body()).stream()
                .filter(o -> offer.toString().equals(field(field(o, "offer"), "id"))).findFirst().orElseThrow();
    }

    /** An online booking of theirs, done. */
    private void visitOf(UUID customer, Instant at) {
        Timestamp t = Timestamp.from(at);
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'COMPLETED', ?, ?, ?)", UUID.randomUUID(),
                salon, raju, customer, String.format("OM%06d", ++phones), t,
                Timestamp.from(at.plus(Duration.ofMinutes(30))), customer, t, t);
    }

    // ---------- helpers ----------

    private static Instant at(String local) {
        return LocalDateTime.parse(local).atZone(INDIA).toInstant();
    }

    private UUID add(String name, long paise) {
        return id(post("/salon/services", service(name, 30, paise, 21), owner));
    }

    private void edit(UUID service, Map<String, Object> change) {
        Map<String, Object> body = new HashMap<>(change);
        body.put("version", jdbc.queryForObject("SELECT version FROM salon_services WHERE id = ?", Long.class, service));
        Reply r = call(HttpMethod.PATCH, "/salon/services/" + service, body, owner, null);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    /** Raju does these services from now on. */
    private void skills(List<UUID> services) {
        Reply r = put("/salon/staff/" + raju + "/services", Map.of("version", jdbc.queryForObject(
                "SELECT version FROM salon_staff WHERE id = ?", Long.class, raju), "serviceIds", services), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private Object preview(Map<String, Object> offer) {
        Reply r = post("/salon/offers/preview", offer, owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private Reply publish(Map<String, Object> offer) {
        return post("/salon/offers", offer, owner);
    }

    private static UUID offerId(Reply published) {
        assertThat(published.status()).as(published.text()).isEqualTo(201);
        return UUID.fromString((String) field(field(published.body(), "offer"), "id"));
    }

    /** A haircut in October, booked and done: a past customer. */
    private void completedVisit(UUID customer) {
        CLOCK.set(at("2026-10-05T10:00"));
        UUID b = id(book(customer, at("2026-10-05T12:00"), haircut));
        CLOCK.set(at("2026-10-05T12:00"));
        assertThat(post("/salon/appointments/" + b + "/start", Map.of("withoutCode", true), owner).status())
                .isEqualTo(200);
        CLOCK.set(at("2026-10-05T12:30"));
        autoEnd.runOnce();
        CLOCK.set(NOW);
    }

    private static Map<String, Object> offer(int percent, List<UUID> services, String from, String to, String start,
                                             String end) {
        Map<String, Object> body = new HashMap<>();
        body.put("percentOff", percent);
        body.put("serviceIds", services.stream().map(UUID::toString).toList());
        body.put("startsOn", from);
        body.put("endsOn", to);
        if (start != null) {
            body.put("from", start);
        }
        if (end != null) {
            body.put("until", end);
        }
        return body;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
        return id;
    }

    private UUID barber(String name, List<UUID> services, String from, String to) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", services), owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", from, "end", to));
        }
        Reply h = put("/salon/staff/" + id + "/hours", Map.of("version", field(s.body(), "version"), "hours", hours),
                owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        return id;
    }

    private static List<Map<String, Object>> week(String open, String close) {
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(day(d, open, close));
        }
        return days;
    }

    private static Map<String, Object> day(int weekday, String open, String close) {
        return Map.of("weekday", weekday, "open", open, "close", close);
    }

    private Reply book(UUID who, Instant start, UUID... services) {
        Map<String, Object> body = new HashMap<>();
        body.put("salonId", salon.toString());
        body.put("serviceIds", List.of(services));
        body.put("startAt", start.toString());
        return call(HttpMethod.POST, "/bookings", body, who, UUID.randomUUID());
    }

    private static Map<String, Object> service(String name, int minutes, long paise, Integer returnAfterDays) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("durationMinutes", minutes);
        body.put("pricePaise", paise);
        if (returnAfterDays != null) {
            body.put("returnAfterDays", returnAfterDays);
        }
        return body;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        boolean admin = !"NONE".equals(jdbc.queryForObject("SELECT admin_role FROM users WHERE id = ?", String.class,
                who));
        return jwt.issue(new AuthPrincipal(who, null, null, admin), sessions.currentGeneration(who)).token();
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
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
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

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Map<?, ?> byService(Object list, UUID serviceId) {
        return ((List<?>) list).stream().map(x -> (Map<?, ?>) x)
                .filter(x -> serviceId.toString().equals(x.get("serviceId"))).findFirst().orElseThrow();
    }

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) field(r.body(), "id"));
    }

    private record Reply(int status, Object body, String text) {
    }
}
