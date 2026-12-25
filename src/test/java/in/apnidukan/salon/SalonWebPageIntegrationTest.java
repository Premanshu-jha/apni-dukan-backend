package in.apnidukan.salon;

import in.apnidukan.common.context.PaymentsReady;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.WebPageDoor;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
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

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The salon web page's data (GET /web/salons/{id}), end to end against real Postgres and Redis: what it says and never
 * says, each day's case, offers, who may read it, and how little a shared link costs.
 *
 * "Now" is Wednesday 16 Dec 2026, 12:00 in India. Sharma Hair is open every day 10:00-21:00; Ravi does its haircut (30
 * minutes) and hair colour (2 hours). Every read is made half a minute after the last, so nothing kept is seen, except
 * where a test says so.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonWebPageIntegrationTest.Fakes.class})
class SalonWebPageIntegrationTest {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    static final Instant NOW = at("2026-12-16T12:00");
    static final Instant OCTOBER = at("2026-10-01T10:00");
    static final TestClock CLOCK = new TestClock(NOW);
    static final AtomicInteger STATEMENTS = new AtomicInteger();
    static final AtomicInteger BOOKINGS = new AtomicInteger();
    static final String SECRET = "a-made-up-secret-of-the-website-1";
    static final String THURSDAY = "2026-12-17";

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }

        /** Payments are set up, so a salon whose subscription lapsed takes no bookings. */
        @Bean
        @Primary
        PaymentsReady paymentsReady() {
            return () -> true;
        }

        /** Counts the statements the requests prepare (as MySalonsIntegrationTest). */
        @Bean
        static BeanPostProcessor countStatements() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof DataSource ds) || Proxy.isProxyClass(bean.getClass())) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                            (proxy, method, args) -> {
                                Object result = call(ds, method, args);
                                return result instanceof Connection c ? counted(c) : result;
                            });
                }
            };
        }

        private static Connection counted(Connection c) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement")
                                && !Thread.currentThread().getName().startsWith("scheduling-")) {
                            STATEMENTS.incrementAndGet();
                        }
                        return call(c, method, args);
                    });
        }

        private static Object call(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.salon.web-page.secret", () -> SECRET);
        registry.add("app.policy.salon-page-version", () -> "2026-12-20");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired in.apnidukan.common.context.SalonPageConsent pageConsent;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID colour;
    UUID ravi;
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
        CLOCK.set(OCTOBER);   // its prices are older than any 30 days here
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = 'Sharma Hair', "
                + "category = 'MENS_SALON' WHERE id = ?", salon);
        haircut = service("Haircut", 30, 20000, 2);
        colour = service("Hair colour", 120, 80000, 1);
        ok(put("/salon/hours", Map.of("days", week()), owner));
        ravi = barber("Ravi Kumar", List.of(haircut, colour));
        CLOCK.set(NOW);
    }

    // ---------- what it says ----------

    @Test
    void theLinkSaysWhatTheSalonTellsEveryoneAndNothingElse() {
        Reply r = page("");
        Map<?, ?> page = (Map<?, ?>) ok(r);
        assertThat(keys(page)).containsExactlyInAnyOrder("id", "name", "area", "city", "category", "rating", "hours",
                "takingBookings", "pausedUntil", "mapLink", "services", "registration", "frontPhotoUrl",
                "insidePhotoUrls", "previewPhotoUrl", "card", "link", "shopNumber", "day", "keepSeconds", "address", "level",
                "brand", "praise", "week", "holidays", "today", "bookableUntil", "timesBusy");
        assertThat(field(page, "timesBusy")).isEqualTo(false);
        for (String later : List.of("address", "level", "brand", "praise", "holidays")) {
            assertThat(field(page, later)).as(later + ": its owner hasn't agreed to that").isNull();
        }
        assertThat(field(page, "card")).isNull();
        assertThat(field(page, "link")).isNull();
        assertThat(field(page, "id")).isEqualTo(salon.toString());
        assertThat(field(page, "name")).isEqualTo("Sharma Hair");
        assertThat(field(page, "area")).isEqualTo("Kondapur");
        assertThat(field(page, "city")).isEqualTo("Hyderabad");
        assertThat(field(page, "category")).isEqualTo("MENS_SALON");
        assertThat(field(page, "rating")).isEqualTo(map("average", null, "count", 0, "fewerThan5", false));
        assertThat(field(page, "hours")).isEqualTo(map("openNow", true, "openUntil", "21:00", "opensAt", null,
                "closedToday", false));
        assertThat(field(page, "takingBookings")).isEqualTo(true);
        assertThat((String) field(page, "mapLink")).startsWith("https://www.google.com/maps/dir/");
        assertThat(field(page, "registration")).isEqualTo(map("paper", "NOT_TOLD"));
        assertThat(field(page, "frontPhotoUrl")).as("no public store in this test").isNull();
        assertThat(field(page, "insidePhotoUrls")).isEqualTo(List.of());
        assertThat(field(page, "day")).isNull();
        assertThat(field(page, "keepSeconds")).isEqualTo(300);
        List<?> services = (List<?>) field(page, "services");
        assertThat(services).extracting(s -> field(s, "name") + " " + field(s, "pricePaise") + " " + field(s, "offer"))
                .containsExactly("Hair colour 80000 null", "Haircut 20000 null");

        // Not the people, their phones, the owner, the street, nor anything to sign in with; the shop's number only for the
        // Play Store link
        String phone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, owner);
        String code = jdbc.queryForObject("SELECT shop_code::text FROM shops WHERE id = ?", String.class, salon);
        String withDay = page("?day=" + THURSDAY).text();
        assertThat(field(page, "shopNumber").toString()).isEqualTo(code);
        for (String text : List.of(r.text().replace("\"shopNumber\":" + code, ""),
                withDay.replace("\"shopNumber\":" + code, ""))) {
            assertThat(text).doesNotContain("Ravi", ravi.toString(), "Test Owner", owner.toString(), "Shop 4", phone,
                    "\"" + code, ":" + code, "phone", "staff");
        }
        assertThat(r.cacheControl()).as("only our website keeps it, never a cache on the way").contains("no-store");
    }

    @Test
    void theShortLinkIsTheSamePageAndTheShopNumberIsNone() {
        String code = (String) field(ok(get("/shops/me", owner)), "linkCode");
        assertThat(code).matches("[2-9a-km-np-z]{7}");
        assertThat(ok(read("/web/salons/" + code + "?day=" + THURSDAY, SECRET))).isEqualTo(ok(page("?day=" + THURSDAY)));
        assertThat(read("/web/salons/" + code.toUpperCase(java.util.Locale.ROOT), SECRET).status()).isEqualTo(200);
        String number = jdbc.queryForObject("SELECT shop_code::text FROM shops WHERE id = ?", String.class, salon);
        assertThat(code(read("/web/salons/" + number, SECRET))).isEqualTo("SALON_NOT_FOUND");
        // A new shop has its own at once, in the answer that made it
        Map<String, Object> shop = new HashMap<>(Map.of("name", "New Look", "ownerName", "Asha Rao", "addressLine",
                "Shop 5, Main Road", "area", "Kondapur", "city", "Hyderabad", "pincode", "500084", "latitude", 17.465,
                "longitude", 78.364, "type", "SALON"));
        UUID other = person();
        Object made = post("/shops", shop, other).body();
        assertThat((String) field(made, "linkCode")).matches("[2-9a-km-np-z]{7}").isNotEqualTo(code);
        assertThat(field(ok(get("/shops/me", other)), "linkCode")).isEqualTo(field(made, "linkCode"));
        assertThat(code(read("/web/salons/" + field(made, "linkCode"), SECRET))).as("a draft").isEqualTo("SALON_NOT_FOUND");
        // A kirana's owner gets none
        UUID grocer = person();
        TestData.shop(jdbc, UUID.randomUUID(), grocer);
        Object kirana = ok(get("/shops/me", grocer));
        assertThat(field(kirana, "type")).isEqualTo("KIRANA");
        assertThat(field(kirana, "linkCode")).isNull();
    }

    @Test
    void ratingsUnderFiveAreNeverANumber() {
        rated(4, 18);
        assertThat(field(ok(page("")), "rating")).isEqualTo(map("average", null, "count", null, "fewerThan5", true));
        rated(5, 23);
        assertThat(field(ok(page("")), "rating")).isEqualTo(map("average", 4.6, "count", 5, "fewerThan5", false));
    }

    @Test
    void openNowUntilWhenAndKeptNoLongerThanThat() {
        CLOCK.set(at("2026-12-16T08:00"));
        assertThat(field(ok(page("")), "hours")).isEqualTo(map("openNow", false, "openUntil", null, "opensAt", "10:00",
                "closedToday", false));
        CLOCK.set(at("2026-12-16T09:58").minusSeconds(31));
        assertThat(field(ok(page("")), "keepSeconds")).isEqualTo(120);
        CLOCK.set(at("2026-12-16T20:58").minusSeconds(31));
        Object late = ok(page(""));
        assertThat(field(field(late, "hours"), "openUntil")).isEqualTo("21:00");
        assertThat(field(late, "keepSeconds")).isEqualTo(120);
        CLOCK.set(at("2026-12-16T21:30"));
        assertThat(field(ok(page("")), "hours")).isEqualTo(map("openNow", false, "openUntil", null, "opensAt", null,
                "closedToday", false));
        CLOCK.set(at("2026-12-17T12:00"));
        closed("2026-12-17");
        assertThat(field(ok(page("")), "hours")).isEqualTo(map("openNow", false, "openUntil", null, "opensAt", null,
                "closedToday", true));
    }

    @Test
    void theRegistrationLineSaysWhichPaperNeverItsNumber() {
        String gst = "27AAPFU0939F1ZV";
        ok(put("/salon/registration", Map.of("kind", "GST", "number", gst), owner));
        assertThat(field(ok(page("")), "registration")).isEqualTo(map("paper", "GST"));
        ok(put("/salon/registration", Map.of("kind", "NONE"), owner));
        assertThat(field(ok(page("")), "registration")).isEqualTo(map("paper", "NONE_GIVEN"));
    }

    // ---------- the salon's own card ----------

    @Test
    void theCardForTheNextVisitIsThereOnlyWhileItGoesOut() {
        plan("GROW");
        assertThat(field(ok(page("")), "card")).isNull();
        Map<String, Object> chair = map("design", 2, "line", "CHAIR", "showPhone", true, "link", "@newlook");
        ok(put("/salon/cards/BIRTHDAY", Map.of("design", 6, "line", "WARM"), owner));
        assertThat(field(ok(page("")), "card")).as("a wish is hers alone").isNull();
        ok(put("/salon/cards/NEXT_VISIT", chair, owner));
        shows(2);
        Object page = ok(page(""));
        assertThat(field(page, "card")).isEqualTo(map("design", 2, "line", "CHAIR", "words", null, "services", List.of(),
                "photoUrl", null, "madeWithAi", false));
        assertThat(field(page, "link")).isEqualTo(Map.of("site", "INSTAGRAM", "page", "PAGE", "url",
                "https://www.instagram.com/newlook/"));
        assertThat(field(page, "keepSeconds")).isEqualTo(300);
        assertThat(page("").text()).as("his number isn't on the web").doesNotContain(jdbc.queryForObject(
                "SELECT phone FROM users WHERE id = ?", String.class, owner));

        // Stopped and on again; Start and Grow again
        ok(put("/salon/cards/NEXT_VISIT/on", Map.of("on", false), owner));
        shows(null);
        ok(put("/salon/cards/NEXT_VISIT/on", Map.of("on", true), owner));
        shows(2);
        jdbc.update("DELETE FROM salon_plans");
        shows(null);
        plan("PRO");
        shows(2);
        // Paused: until it takes bookings again
        ok(post("/salon/pause", Map.of("until", at("2026-12-16T18:00").toString()), owner));
        shows(null);
        CLOCK.set(at("2026-12-16T18:00"));
        shows(2);
        // No service has a come-back time: no reminders, so no card
        jdbc.update("UPDATE salon_services SET return_after_days = 0 WHERE shop_id = ?", salon);
        shows(null);
        jdbc.update("UPDATE salon_services SET return_after_days = 21 WHERE shop_id = ?", salon);
        shows(2);
        // Our team takes it off
        UUID support = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", support);
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards WHERE is_current AND kind = 'NEXT_VISIT'", UUID.class);
        String token = jwt.issue(new AuthPrincipal(support, null, null, true), sessions.currentGeneration(support)).token();
        int off = http.post().uri("/admin/salon-cards/" + card + "/take-off").headers(h -> h.setBearerAuth(token))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", "LINK"))
                .exchange((rq, res) -> res.getStatusCode().value());
        assertThat(off).isEqualTo(200);
        shows(null);
    }

    /** The design of the card on the page, half a minute after the last look; its link comes and goes with it. */
    private void shows(Integer design) {
        Object page = ok(page(""));
        Object card = field(page, "card");
        assertThat(card == null ? null : field(card, "design")).isEqualTo(design);
        assertThat(field(page, "link") == null).isEqualTo(design == null);
    }

    private void plan(String plan) {
        jdbc.update("DELETE FROM salon_plans");
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now())", salon, plan);
    }

    // ---------- the day ----------

    @Test
    void aFreeDayHasEveryStartAndTheThreeTheFirstPageReads() {
        Object page = ok(page("?day=" + THURSDAY + "&service=" + haircut));
        assertThat(field(page, "keepSeconds")).isEqualTo(60);
        Object day = field(page, "day");
        assertThat(keys(day)).containsExactlyInAnyOrder("asked", "state", "free", "days");
        assertThat(field(day, "asked")).isEqualTo(THURSDAY);
        assertThat(field(day, "state")).isEqualTo("FREE");
        Object free = field(day, "free");
        assertThat(keys(free)).containsExactlyInAnyOrder("date", "service", "times", "starts");
        List<String> starts = starts(day);
        assertThat(starts).hasSize(43).startsWith("10:00 20000", "10:15 20000", "10:30 20000").endsWith("20:30 20000");
        assertThat(field(free, "date")).isEqualTo(THURSDAY);
        assertThat(field(field(free, "service"), "name")).isEqualTo("Haircut");
        assertThat(times(day)).containsExactly("10:00 20000", "10:30 20000", "11:00 20000");
        assertThat(field(((List<?>) field(free, "times")).get(0), "startAt")).isEqualTo(at("2026-12-17T10:00").toString());

        // The same times as the app offers, which leaves out what is taken
        booked("2026-12-17T10:00", "2026-12-17T10:45");
        assertThat(starts(field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day"))).hasSize(40)
                .startsWith("10:45 20000", "11:00 20000");
        assertThat(times(field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day")))
                .containsExactly("10:45 20000", "11:15 20000", "11:45 20000");
        // Today: not before the salon's half an hour's notice
        assertThat(times(field(ok(page("?day=2026-12-16&service=" + haircut)), "day")).get(0)).isEqualTo("12:45 20000");
    }

    @Test
    void theTimesAreForTheServiceNamedElseTheFirst() {
        Object day = field(ok(page("?day=" + THURSDAY)), "day");
        assertThat(field(field(field(day, "free"), "service"), "name")).isEqualTo("Hair colour");
        assertThat(times(day)).containsExactly("10:00 80000", "12:00 80000", "14:00 80000");
        // One that isn't there, or another salon's: the first
        UUID theirs = anotherSalonsService();
        for (UUID other : List.of(UUID.randomUUID(), theirs)) {
            assertThat(field(ok(page("?day=" + THURSDAY + "&service=" + other)), "day")).isEqualTo(day);
        }
    }

    @Test
    void aDayThatFilledUpGivesTheFirstDayThatHasATime() {
        booked("2026-12-17T10:00", "2026-12-17T21:00");
        Object day = field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day");
        assertThat(field(day, "state")).isEqualTo("FULL");
        assertThat(field(field(day, "free"), "date")).as("today first").isEqualTo("2026-12-16");
        booked("2026-12-16T12:00", "2026-12-16T21:00");
        day = field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day");
        assertThat(field(field(day, "free"), "date")).isEqualTo("2026-12-18");
        assertThat(times(day)).hasSize(3);
        // Full as far as it takes bookings
        for (int d = 18; d <= 23; d++) {
            booked("2026-12-" + d + "T10:00", "2026-12-" + d + "T21:00");
        }
        day = field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day");
        assertThat(field(day, "state")).isEqualTo("FULL");
        assertThat(field(day, "free")).isNull();
    }

    @Test
    void aDayThatIsOverClosedOrTooFarSaysSo() {
        assertThat(state("2026-12-09")).isEqualTo("OVER 2026-12-16");   // opened a week later
        assertThat(state("2026-12-24")).isEqualTo("NOT_YET 2026-12-16");   // it takes 7 days ahead
        assertThat(state("2026-12-23")).isEqualTo("FREE 2026-12-23");
        closed("2026-12-20");
        assertThat(state("2026-12-20")).isEqualTo("CLOSED 2026-12-16");
        CLOCK.set(at("2026-12-16T21:30"));
        assertThat(state("2026-12-16")).isEqualTo("OVER 2026-12-17");
        CLOCK.set(at("2026-12-17T00:05"));   // still the 16th in UTC
        assertThat(state("2026-12-16")).isEqualTo("OVER 2026-12-17");
        for (String wrong : List.of("tomorrow", "2026-02-30", "17-12-2026")) {
            Reply r = page("?day=" + wrong);
            assertThat(r.status()).isEqualTo(400);
            assertThat(code(r)).isEqualTo("VALIDATION_FAILED");
        }
        // Anything else in the link changes nothing
        assertThat(page("?day=" + THURSDAY + "&from=1001&utm_source=x").status()).isEqualTo(200);
    }

    @Test
    void aPausedOrLapsedSalonGivesNoTimes() {
        ok(post("/salon/pause", Map.of("until", at("2026-12-16T18:00").toString()), owner));
        Object page = ok(page("?day=" + THURSDAY));
        assertThat(field(page, "takingBookings")).isEqualTo(false);
        assertThat(field(page, "pausedUntil")).isEqualTo(at("2026-12-16T18:00").toString());
        assertThat(field(page, "day")).isNull();
        CLOCK.set(at("2026-12-16T18:00"));
        page = ok(page("?day=" + THURSDAY));
        assertThat(field(page, "takingBookings")).isEqualTo(true);
        assertThat(field(page, "pausedUntil")).isNull();
        assertThat(field(page, "day")).isNotNull();

        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                + "VALUES (?, ?, ?, now(), now())", salon, Timestamp.from(OCTOBER), Timestamp.from(NOW));
        page = ok(page("?day=" + THURSDAY));
        assertThat(field(page, "takingBookings")).isEqualTo(false);
        assertThat(field(page, "pausedUntil")).as("nothing about its payments").isNull();
        assertThat(field(page, "day")).isNull();
    }

    @Test
    void onlyALiveSalonHasAPage() {
        for (String status : List.of("DRAFT", "PENDING_VISIT", "SUSPENDED", "CLOSED")) {
            jdbc.update("UPDATE shops SET status = ? WHERE id = ?", status, salon);
            Reply r = page("?day=" + THURSDAY);
            assertThat(r.status()).as(status).isEqualTo(404);
            assertThat(code(r)).isEqualTo("SALON_NOT_FOUND");
            assertThat(r.text()).doesNotContain("Sharma");
        }
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        assertThat(page("").status()).isEqualTo(200);
        jdbc.update("UPDATE shops SET type = 'KIRANA', category = NULL WHERE id = ?", salon);
        assertThat(page("").status()).as("a kirana").isEqualTo(404);
        assertThat(code(read("/web/salons/" + UUID.randomUUID(), SECRET))).isEqualTo("SALON_NOT_FOUND");
        // The salon Google's reviewers use
        UUID tester = person();
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", tester);
        UUID test = UUID.randomUUID();
        TestData.salon(jdbc, test, tester);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", test);
        assertThat(read("/web/salons/" + test, SECRET).status()).isEqualTo(404);
    }

    @Test
    void theNextDaysEachSayHowTheyLookForThisService() {
        closed("2026-12-19");
        booked("2026-12-18T10:00", "2026-12-18T21:00");
        Object page = ok(page("?service=" + haircut));
        assertThat(field(page, "today")).isEqualTo("2026-12-16");
        assertThat(field(page, "bookableUntil")).isEqualTo("2026-12-23");
        Object day = field(page, "day");
        assertThat(field(day, "asked")).as("a service without a day: today").isEqualTo("2026-12-16");
        assertThat(field(day, "state")).isEqualTo("FREE");
        assertThat(days(day)).containsExactly("16 FREE", "17 FREE", "18 FULL", "19 CLOSED", "20 FREE", "21 FREE", "22 FREE",
                "23 FREE");
        // Room for a haircut, none for two hours of colour
        jdbc.update("DELETE FROM appointments WHERE kind = 'BOOKING'");
        booked("2026-12-18T11:00", "2026-12-18T20:30");
        assertThat(days(field(ok(page("?service=" + haircut)), "day"))).contains("18 FREE");
        assertThat(days(field(ok(page("?service=" + colour)), "day"))).contains("18 FULL");
        // Thirty days ahead: two weeks of them
        jdbc.update("INSERT INTO salon_settings (shop_id, min_lead_min, max_days_ahead, version, updated_at) VALUES (?, 30, 30, 0, "
                + "now()) ON CONFLICT (shop_id) DO UPDATE SET max_days_ahead = 30", salon);
        jdbc.update("UPDATE salon_versions SET version = version + 1, setup_version = setup_version + 1 WHERE shop_id = ?", salon);
        page = ok(page("?service=" + haircut));
        assertThat(field(page, "bookableUntil")).isEqualTo("2027-01-15");
        assertThat(days(field(page, "day"))).hasSize(14).endsWith("29 FREE");
        assertThat(field(ok(page("")), "day")).as("neither a day nor a service").isNull();
    }

    @Test
    void closedTodayOrOverForTodayNamesTheFirstFreeDayWithAllItsTimes() {
        agrees(owner, "PARTNER", "2026-12-20");
        CLOCK.set(at("2026-12-16T21:30"));
        Object day = field(ok(page("?service=" + haircut)), "day");
        assertThat(field(day, "asked") + " " + field(day, "state")).isEqualTo("2026-12-16 OVER");
        assertThat(days(day)).startsWith("16 OVER", "17 FREE");
        assertThat(field(field(day, "free"), "date")).isEqualTo(THURSDAY);
        assertThat(starts(day)).hasSize(43);
        // Five minutes after midnight in India, still the 16th in UTC
        CLOCK.set(at("2026-12-17T00:05"));
        Object page = ok(page("?service=" + haircut));
        assertThat(field(page, "today")).isEqualTo(THURSDAY);
        assertThat(field(field(page, "day"), "asked") + " " + field(field(page, "day"), "state")).isEqualTo(THURSDAY + " FREE");
        CLOCK.set(at("2026-12-17T12:00"));
        closed(THURSDAY);
        page = ok(page("?service=" + haircut));
        assertThat(field(field(page, "hours"), "closedToday")).isEqualTo(true);
        assertThat(field(page, "holidays")).isEqualTo(List.of(THURSDAY));
        day = field(page, "day");
        assertThat(field(day, "state")).isEqualTo("CLOSED");
        assertThat(days(day)).startsWith("17 CLOSED", "18 FREE");
        assertThat(field(field(day, "free"), "date")).isEqualTo("2026-12-18");
    }

    @Test
    void theWeekIsTheSalonsNotOneServicesStaff() {
        jdbc.update("DELETE FROM salon_hours WHERE shop_id = ? AND weekday = 2", salon);   // Ravi still has his Tuesdays
        List<?> week = (List<?>) field(ok(page("")), "week");
        assertThat(week).hasSize(7);
        assertThat(week.get(0)).isEqualTo(map("day", 1, "open", "10:00", "close", "21:00"));
        assertThat(week.get(1)).isEqualTo(map("day", 2, "open", null, "close", null));
        closed("2026-12-20");
        closed("2027-02-01");
        agrees(owner, "PARTNER", "2026-12-20");
        assertThat(field(ok(page("")), "holidays")).as("as far as it takes bookings").isEqualTo(List.of("2026-12-20"));
        // The same as in the app
        Object inApp = ok(get("/salons/" + salon, person()));
        assertThat((List<?>) field(inApp, "hours")).hasSize(6);
        assertThat(field(inApp, "closedDates")).isEqualTo(List.of("2026-12-20"));
        // Paused: all of it stays, but no day
        ok(post("/salon/pause", Map.of("until", at("2026-12-16T18:00").toString()), owner));
        Object paused = ok(page("?service=" + haircut));
        assertThat(field(paused, "day")).isNull();
        assertThat((List<?>) field(paused, "week")).hasSize(7);
        assertThat((List<?>) field(paused, "services")).hasSize(2);
    }

    @Test
    void aSalonWithoutAnyHours() {
        jdbc.update("DELETE FROM salon_hours WHERE shop_id = ?", salon);
        jdbc.update("DELETE FROM staff_hours WHERE staff_id = ?", ravi);
        jdbc.update("UPDATE salon_versions SET version = version + 1, setup_version = setup_version + 1 WHERE shop_id = ?", salon);
        Object page = ok(page("?service=" + haircut));
        assertThat(field(page, "week")).isEqualTo(List.of());
        assertThat(field(field(page, "hours"), "openNow")).isNull();
        Object day = field(page, "day");
        assertThat(field(day, "state")).isEqualTo("CLOSED");
        assertThat(field(day, "free")).isNull();
        assertThat(days(day)).allMatch(d -> d.endsWith("CLOSED"));
    }

    /** POLICY_SALON_PAGE_VERSION not set, as on a server nobody set it on: free times yes, address and the like no. */
    @Test
    void withNoVersionSetEveryFreeTimeIsThereAndNothingThatWaitsForTheOwner() {
        rated(5, 23);
        jdbc.update("UPDATE shops SET level = 'PREMIUM' WHERE id = ?", salon);
        closed("2026-12-20");
        agrees(owner, "PARTNER", "2027-01-04");
        Object rules = org.springframework.test.util.AopTestUtils.getTargetObject(pageConsent);
        Object set = org.springframework.test.util.ReflectionTestUtils.getField(rules, "salonPageVersion");
        org.springframework.test.util.ReflectionTestUtils.setField(rules, "salonPageVersion", null);
        try {
            Object page = ok(page("?day=" + THURSDAY + "&service=" + haircut));
            assertThat(starts(field(page, "day"))).hasSize(43);
            assertThat(times(field(page, "day"))).hasSize(3);
            for (String waits : List.of("address", "level", "brand", "praise", "holidays")) {
                assertThat(field(page, waits)).as(waits).isNull();
            }
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(rules, "salonPageVersion", set);
        }
    }

    /** Open round the clock, the shortest service: a quarter of an hour apart, so never more than 96. */
    @Test
    void aDayRoundTheClockHasAtMost96FreeTimes() {
        jdbc.update("UPDATE salon_hours SET open_min = 0, close_min = 1440 WHERE shop_id = ?", salon);
        jdbc.update("UPDATE staff_hours SET start_min = 0, end_min = 1440 WHERE staff_id = ?", ravi);
        jdbc.update("UPDATE salon_services SET duration_min = 5 WHERE id = ?", haircut);
        jdbc.update("UPDATE salon_versions SET version = version + 1, setup_version = setup_version + 1 WHERE shop_id = ?", salon);
        assertThat(starts(field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day"))).hasSize(96)
                .startsWith("00:00 20000").endsWith("23:45 20000");
    }

    /** Anybody can read the page: a lady who runs a parlour at home must have agreed to that first. */
    @Test
    void whatThePolicyDidntNameIsThereOnceItsOwnerAgreed() {
        rated(5, 23);
        jdbc.update("UPDATE salon_rating_totals SET clean = 4 WHERE shop_id = ?", salon);
        jdbc.update("UPDATE shops SET level = 'PREMIUM' WHERE id = ?", salon);
        closed("2026-12-20");
        List<String> later = List.of("address", "level", "praise", "holidays");
        agrees(owner, "PARTNER", "2026-12-19");
        agrees(owner, "CUSTOMER", "2026-12-20");
        agrees(person(), "PARTNER", "2026-12-20");
        Object before = ok(page("?service=" + haircut));
        assertThat(later).allSatisfy(f -> assertThat(field(before, f)).as(f).isNull());
        assertThat((List<?>) field(before, "week")).as("named already, as free times").hasSize(7);
        assertThat(days(field(before, "day"))).contains("20 CLOSED");
        // Every free time, for each service and day, also of the next free day: they don't wait for her
        for (String query : List.of("?service=" + haircut, "?service=" + colour, "?day=" + THURSDAY + "&service=" + haircut,
                "?day=2026-12-20&service=" + haircut)) {
            Object free = field(field(ok(page(query)), "day"), "free");
            assertThat((List<?>) field(free, "times")).as(query).hasSize(3);
            assertThat((List<?>) field(free, "starts")).as(query).hasSizeGreaterThan(20);
        }
        agrees(owner, "PARTNER", "2027-01-04");
        Object day = field(ok(page("?day=2026-12-20&service=" + haircut)), "day");
        assertThat(starts(day)).as("today's, as the 20th is closed").hasSizeGreaterThan(20);
        assertThat(times(day)).hasSize(3);
        Object page = ok(page(""));
        assertThat(later).allSatisfy(f -> assertThat(field(page, f)).as(f).isNotNull());
        assertThat(field(page, "address")).isEqualTo(map("line", "Shop 4, Main Road", "area", "Kondapur", "city",
                "Hyderabad", "pincode", "500084"));
        jdbc.update("UPDATE shops SET address_line = 'Flat 3, call 98480 12345' WHERE id = ?", salon);
        assertThat(field(ok(page("")), "address")).as("a phone number isn't an address").isEqualTo(map("line", null, "area",
                "Kondapur", "city", "Hyderabad", "pincode", "500084"));
    }

    @Test
    void whatCustomersPraiseFromFiveRatingsOn() {
        agrees(owner, "PARTNER", "2026-12-20");
        rated(4, 18);
        jdbc.update("UPDATE salon_rating_totals SET clean = 4, on_time = 1 WHERE shop_id = ?", salon);
        assertThat(field(ok(page("")), "praise")).as("one of them would know who").isEqualTo(List.of());
        jdbc.update("UPDATE salon_rating_totals SET ratings = 5 WHERE shop_id = ?", salon);
        jdbc.update("UPDATE shops SET level = 'PREMIUM' WHERE id = ?", salon);
        Object page = ok(page(""));
        assertThat(field(page, "praise")).isEqualTo(List.of(map("tag", "CLEAN", "count", 4), map("tag", "ON_TIME", "count", 1)));
        assertThat(field(page, "level")).isEqualTo("PREMIUM");
    }

    // ---------- offers ----------

    @Test
    void anOfferThatIsReallyLowerComesWithItsLowestPriceAndItsHours() {
        agrees(owner, "PARTNER", "2026-12-20");
        offer("2026-12-17", "10:00", "11:00");
        Object page = ok(page("?day=" + THURSDAY + "&service=" + haircut));
        Object offer = field(service(page, haircut), "offer");
        assertThat(field(offer, "startsOn")).isEqualTo(THURSDAY);
        assertThat(field(offer, "from")).isEqualTo("10:00");
        assertThat(field(offer, "until")).isEqualTo("11:00");
        Object price = field(offer, "price");
        assertThat(field(price, "offerPricePaise")).isEqualTo(16000);
        assertThat(field(price, "lowestPricePaise")).isEqualTo(20000);
        assertThat(field(price, "lowestPeriod")).isEqualTo("LAST_30_DAYS");
        assertThat(field(price, "lower")).isEqualTo(true);
        assertThat(field(service(page, colour), "offer")).isNull();
        // The same price as in the app
        Object inApp = ((List<?>) ok(get("/salons/" + salon + "/services", person()))).stream()
                .filter(s -> haircut.toString().equals(field(s, "id"))).findFirst().orElseThrow();
        assertThat(field(inApp, "offerPrice")).isEqualTo(price);
        Object day = field(page, "day");
        assertThat(field(field(field(day, "free"), "service"), "offer")).isEqualTo(offer);
        assertThat(times(day)).containsExactly("10:00 16000", "10:30 16000", "11:00 20000");
        assertThat(starts(day)).startsWith("10:00 16000", "10:15 16000", "10:30 16000", "10:45 16000", "11:00 20000");
        // Another day, and that day once its hours are full, have no offer to name
        assertThat(field(field(field(field(ok(page("?day=2026-12-18&service=" + haircut)), "day"), "free"), "service"),
                "offer")).isNull();
        booked("2026-12-17T10:00", "2026-12-17T11:00");
        assertThat(field(field(field(field(ok(page("?day=" + THURSDAY + "&service=" + haircut)), "day"), "free"),
                "service"), "offer")).isNull();
        // Its last hour is over
        CLOCK.set(at("2026-12-17T11:00"));
        assertThat(field(service(ok(page("")), haircut), "offer")).isNull();
    }

    @Test
    void aPriceThatIsNoLowerThanBeforeIsJustThePrice() {
        CLOCK.set(at("2026-12-03T10:00"));
        offer("2026-12-04", null, null);
        CLOCK.set(NOW);
        offer("2026-12-17", null, null);   // the same again: lower than nothing in the last 30 days
        Reply r = page("?day=" + THURSDAY + "&service=" + haircut);
        assertThat(field(service(ok(r), haircut), "offer")).isNull();
        Object day = field(ok(r), "day");
        assertThat(field(field(field(day, "free"), "service"), "offer")).isNull();
        assertThat(times(day)).as("what she pays").containsExactly("10:00 16000", "10:30 16000", "11:00 16000");
        assertThat(r.text()).doesNotContain("lowestPricePaise");
    }

    @Test
    void thePageIsKeptNoLongerThanAnOfferThatEndsToday() {
        offer("2026-12-16", "14:00", "15:00");
        CLOCK.set(at("2026-12-16T14:57").minusSeconds(31));
        assertThat(field(ok(page("")), "keepSeconds")).isEqualTo(180);
        CLOCK.set(at("2026-12-16T15:01"));
        assertThat(field(ok(page("")), "keepSeconds")).isEqualTo(300);
    }

    // ---------- who may read it, and what it costs ----------

    @Test
    void onlyOurWebsiteMayReadItSignedInOrNot() {
        for (String wrong : new String[] {null, "", "wrong", SECRET + "x"}) {
            Reply r = read("/web/salons/" + salon, wrong);
            assertThat(r.status()).isEqualTo(403);
            assertThat(code(r)).isEqualTo("BAD_SECRET");
            assertThat(r.text()).doesNotContain("Sharma", SECRET);
        }
        assertThat(get("/web/salons/" + salon, owner).status()).isEqualTo(403);
        int posted = http.post().uri("/web/salons/" + salon).header(WebPageDoor.HEADER, SECRET)
                .exchange((rq, res) -> res.getStatusCode().value());
        assertThat(posted).isEqualTo(401);
        // The secret opens nothing else
        assertThat(read("/salons/" + salon, SECRET).status()).isEqualTo(401);
    }

    @Test
    void allItsReadsTogetherHaveALimitThatNobodyBookingFeels() {
        CLOCK.advance(Duration.ofDays(2));   // later than any other test here: the live salons are read again
        assertThat(page("").status()).isEqualTo(200);
        // Made-up links use up only their own small number, whatever else is asked
        for (int i = 0; i < 130; i++) {
            assertThat(read("/web/salons/" + UUID.randomUUID(), SECRET).status()).as("link " + i).isEqualTo(i < 120 ? 404 : 429);
        }
        assertThat(redis.opsForValue().get("rl:salon-web-page")).as("the one page worked out").isEqualTo("1");
        redis.opsForValue().set("rl:salon-web-page", "1200", Duration.ofSeconds(40));
        assertThat(read("/web/salons/" + salon, SECRET).status()).as("still kept: costs nothing").isEqualTo(200);
        Reply r = page("?day=" + THURSDAY);
        assertThat(r.status()).isEqualTo(429);
        assertThat(code(r)).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(Integer.parseInt(r.retryAfter())).isBetween(1, 40);
        assertThat(get("/salons/" + salon, person()).status()).isEqualTo(200);
    }

    @Test
    void openedDaysOfOneSalonTakeNobodysPage() {
        Object plain = ok(page(""));
        for (String key : List.of("rl:salon-web-page-days:" + salon, "rl:salon-web-page-days")) {
            redis.opsForValue().set(key, "1200", Duration.ofSeconds(40));
            Object page = ok(page("?day=" + THURSDAY + "&service=" + haircut));
            assertThat(field(page, "timesBusy")).as(key).isEqualTo(true);
            assertThat(field(page, "day")).isNull();
            assertThat(field(page, "services")).isEqualTo(field(plain, "services"));
            assertThat(field(page, "week")).isEqualTo(field(plain, "week"));
            redis.delete(key);
        }
        assertThat(field(ok(page("?day=" + THURSDAY)), "timesBusy")).isEqualTo(false);
    }

    @Test
    void aLinkOpenedByAHundredPeopleIsReadOnce() throws Exception {
        String path = "/web/salons/" + salon + "?day=" + THURSDAY;
        rated(5, 23);
        CLOCK.advance(Duration.ofMinutes(5));
        STATEMENTS.set(0);
        assertThat(read(path, SECRET).status()).isEqualTo(200);
        assertThat(STATEMENTS.get()).as("once in half a minute for each salon").isBetween(1, 25);
        STATEMENTS.set(0);
        ExecutorService many = Executors.newFixedThreadPool(20);
        try {
            List<Future<Reply>> all = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                all.add(many.submit(() -> read(path, SECRET)));
            }
            for (Future<Reply> f : all) {
                assertThat(f.get().status()).isEqualTo(200);
            }
        } finally {
            many.shutdownNow();
        }
        assertThat(STATEMENTS.get()).isZero();
        // A booking made meanwhile shows half a minute later at the latest
        booked("2026-12-17T10:00", "2026-12-17T21:00");
        CLOCK.advance(Duration.ofSeconds(30));
        assertThat(field(field(ok(read(path, SECRET)), "day"), "state")).isEqualTo("FULL");
    }

    // ---------- helpers ----------

    /** Half a minute after the last read, so nothing kept is seen. */
    private Reply page(String query) {
        CLOCK.advance(Duration.ofSeconds(31));
        return read("/web/salons/" + salon + query, SECRET);
    }

    private Reply read(String path, String secret) {
        return http.get().uri(path).headers(h -> {
            if (secret != null) {
                h.set(WebPageDoor.HEADER, secret);
            }
        }).exchange((rq, res) -> read(res));
    }

    /** The day's state and the date its free times are of. */
    private String state(String day) {
        Object d = field(ok(page("?day=" + day + "&service=" + haircut)), "day");
        assertThat(field(d, "asked")).isEqualTo(day);
        return field(d, "state") + " " + field(field(d, "free"), "date");
    }

    private static List<String> times(Object day) {
        return ((List<?>) field(field(day, "free"), "times")).stream()
                .map(t -> field(t, "time") + " " + field(t, "pricePaise")).toList();
    }

    private static List<String> starts(Object day) {
        return ((List<?>) field(field(day, "free"), "starts")).stream()
                .map(t -> field(t, "time") + " " + field(t, "pricePaise")).toList();
    }

    /** "16 FREE", "17 FULL"... */
    private static List<String> days(Object day) {
        return ((List<?>) field(day, "days")).stream()
                .map(d -> field(d, "date").toString().substring(8) + " " + field(d, "state")).toList();
    }

    private void agrees(UUID who, String side, String version) {
        jdbc.update("INSERT INTO policy_consents (user_id, side, version, adult, accepted_at) VALUES (?, ?, ?, true, now())", who,
                side, version);
    }

    private static Object service(Object page, UUID id) {
        return ((List<?>) field(page, "services")).stream().filter(s -> id.toString().equals(field(s, "id"))).findFirst()
                .orElseThrow();
    }

    private void offer(String day, String from, String until) {
        Map<String, Object> body = new HashMap<>(Map.of("percentOff", 20, "serviceIds", List.of(haircut.toString()),
                "startsOn", day, "endsOn", day));
        if (from != null) {
            body.put("from", from);
            body.put("until", until);
        }
        Reply r = post("/salon/offers", body, owner);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
    }

    private void closed(String day) {
        Reply r = post("/salon/closures", Map.of("date", day), owner);
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
    }

    /** Ravi is taken then. */
    private void booked(String from, String to) {
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'CONFIRMED', ?, now(), now())",
                UUID.randomUUID(), salon, ravi, owner, String.format("WP%06d", BOOKINGS.incrementAndGet()),
                Timestamp.from(at(from)), Timestamp.from(at(to)), owner);
    }

    private void rated(int ratings, int stars) {
        jdbc.update("INSERT INTO salon_rating_totals (shop_id, ratings, stars_sum, on_time, clean, friendly, skilled, "
                + "good_value) VALUES (?, ?, ?, 0, 0, 0, 0, 0) ON CONFLICT (shop_id) DO UPDATE SET ratings = "
                + "EXCLUDED.ratings, stars_sum = EXCLUDED.stars_sum", salon, ratings, stars);
    }

    private UUID anotherSalonsService() {
        UUID other = person();
        UUID theirs = UUID.randomUUID();
        TestData.salon(jdbc, theirs, other);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", theirs);
        return id(post("/salon/services", Map.of("name", "Facial", "durationMinutes", 60, "pricePaise", 90000,
                "returnAfterDays", 21), other));
    }

    private UUID service(String name, int minutes, long paise, int order) {
        return id(post("/salon/services", Map.of("name", name, "durationMinutes", minutes, "pricePaise", paise,
                "returnAfterDays", 21, "sortOrder", order), owner));
    }

    private UUID barber(String name, List<UUID> services) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", services), owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", "10:00", "end", "21:00"));
        }
        ok(put("/salon/staff/" + id + "/hours", Map.of("version", field(ok(s), "version"), "hours", hours), owner));
        return id;
    }

    private static List<Map<String, Object>> week() {
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(Map.of("weekday", d, "open", "10:00", "close", "21:00"));
        }
        return days;
    }

    private static Instant at(String india) {
        return LocalDateTime.parse(india).atZone(INDIA).toInstant();
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
        return id;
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
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> h.setBearerAuth(token(who)));
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        return new Reply(res.getStatusCode().value(), text.isBlank() ? Map.of() : JSON.readValue(text, Object.class), text,
                String.valueOf(res.getHeaders().getFirst("Cache-Control")), res.getHeaders().getFirst("Retry-After"));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Object ok(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private static Object code(Reply r) {
        return field(r.body(), "code");
    }

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private static List<String> keys(Object json) {
        return ((Map<?, ?>) json).keySet().stream().map(String::valueOf).toList();
    }

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) field(r.body(), "id"));
    }

    private record Reply(int status, Object body, String text, String cacheControl, String retryAfter) {
    }
}
