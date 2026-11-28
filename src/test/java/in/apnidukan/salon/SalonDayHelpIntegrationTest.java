package in.apnidukan.salon;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.apnidukan.common.notify.TextMessages;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.SalonDaySummaryJob;
import in.apnidukan.shops.service.SalonGoogleListingJob;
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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What tells the salon about its day without opening the app, end to end against real Postgres and Redis: the
 * morning and evening day summaries (SalonDaySummaryJob) and their settings; a walk-in kept for later today (and its
 * SMS); and "Get found on Google Maps too" (SalonGoogleListingJob, against a fake Google Places).
 *
 * "Now" starts at Tuesday 10 Nov 2026, 8:30 in India. The live salon "Raju's Salon": Raju (with his own sign-in) and
 * Suresh (none) do Haircut (30 min) and are in 9:00-21:00 every day. An online booking goes to the barber with the
 * fewest booked minutes that day, Raju first on a tie (added first): the tests book in that order.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonDayHelpIntegrationTest.Fakes.class})
class SalonDayHelpIntegrationTest {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    static final Instant TUESDAY_8_30 = at("08:30");
    static final TestClock CLOCK = new TestClock(TUESDAY_8_30);
    /** What the walk-in SMS sender was given: phone, template, variables. */
    static final List<List<Object>> TEXTS = new CopyOnWriteArrayList<>();

    // ---- A fake Google Places --------------------------------------------------------------------------------

    /** The places Google "has": name and location; the body Google answers is built from them. */
    static final AtomicReference<String> PLACES = new AtomicReference<>("{}");
    static final AtomicReference<Integer> PLACES_STATUS = new AtomicReference<>(200);
    static final AtomicReference<String> KEY_SEEN = new AtomicReference<>("");
    static final HttpServer GOOGLE = fakeGoogle();

    private static HttpServer fakeGoogle() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/places:searchText", SalonDayHelpIntegrationTest::answer);
            server.setExecutor(Executors.newFixedThreadPool(2));
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void answer(HttpExchange ex) throws IOException {
        KEY_SEEN.set(ex.getRequestHeaders().getFirst("X-Goog-Api-Key"));
        byte[] body = PLACES.get().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(PLACES_STATUS.get(), body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        TextMessages capturingTexts() {
            return (phone, templateId, variables) -> {
                TEXTS.add(List.of(phone, templateId, Map.copyOf(variables)));
                return true;
            };
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry, false);
        registry.add("app.sms.template.salon-walk-in-time", () -> "walk-in-time-template");
        registry.add("app.geocoding.google-key", () -> "test-google-key");
        registry.add("app.places.google-url",
                () -> "http://127.0.0.1:" + GOOGLE.getAddress().getPort() + "/v1/places:searchText");
        // Batches of one: the job's batch loop is gone through
        registry.add("app.jobs.summary-batch", () -> "1");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired SalonDaySummaryJob summaries;
    @Autowired SalonGoogleListingJob listing;
    @Autowired in.apnidukan.shops.repo.GoogleListingStore listingStore;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID raju;
    UUID rajuLogin;
    UUID suresh;
    UUID haircut;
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
        CLOCK.set(TUESDAY_8_30);
        TEXTS.clear();
        PLACES.set("{}");
        PLACES_STATUS.set(200);
        phones = 0;
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Raju''s Salon' WHERE id = ?", salon);
        haircut = id(post("/salon/services", service("Haircut", 30, 15000), owner));
        Reply hours = put("/salon/hours", Map.of("days", week("09:00", "21:00")), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        raju = barber("Raju");
        suresh = barber("Suresh");
        rajuLogin = person();
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", rajuLogin, raju);
        TestData.member(jdbc, salon, rajuLogin, "BARBER");
    }

    // ---------- the day summaries ----------

    @Test
    void theMorningSummarySaysTodaysBookingsToTheSalonOnceAndEachBarberHisOwn() {
        book(at("10:30"), raju);
        book(at("11:00"), suresh);
        book(at("12:00"), raju);
        // Before 8:00 nothing is sent
        CLOCK.set(at("07:59"));
        assertThat(summaries.runOnce()).isZero();

        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        CLOCK.set(at("08:30"));
        assertThat(summaries.runOnce()).isEqualTo(3);
        assertThat(message("SALON_DAY_SUMMARY", helper).get("title")).isEqualTo("Today: 3 bookings");
        Map<String, Object> salonWide = message("SALON_DAY_SUMMARY", owner);
        assertThat(salonWide.get("title")).isEqualTo("Today: 3 bookings");
        assertThat(salonWide.get("body")).isEqualTo("First at 10:30 AM with Raju. Open Today to see them all.");
        assertThat(salonWide.get("url")).isEqualTo("/salon/day");
        Map<String, Object> his = message("SALON_DAY_SUMMARY", rajuLogin);
        assertThat(his.get("title")).isEqualTo("Today: 2 bookings for you");
        assertThat(his.get("body")).isEqualTo("First at 10:30 AM. Open Today to see them all.");
        // In the app only, never an SMS
        assertThat(count("notification_jobs WHERE type = 'SALON_DAY_SUMMARY' AND channel = 'SMS'")).isZero();

        // Once a day, whatever the number of rounds (or servers)
        CLOCK.set(at("09:00"));
        assertThat(summaries.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'SALON_DAY_SUMMARY'")).isEqualTo(3);
    }

    @Test
    void theEveningSummarySaysTomorrowsAndNothingIsSentOnADayWithoutBookingsOrAfterItsWindow() {
        Instant tomorrow930 = at("09:30").plus(Duration.ofDays(1));
        CLOCK.set(at("08:30"));
        book(tomorrow930, raju);
        CLOCK.set(at("20:10"));
        assertThat(summaries.runOnce()).isEqualTo(2);
        Map<String, Object> m = message("SALON_TOMORROW_SUMMARY", owner);
        assertThat(m.get("title")).isEqualTo("Tomorrow: 1 booking");
        assertThat(m.get("body")).isEqualTo("At 9:30 AM with Raju. Plan your day.");
        assertThat(message("SALON_TOMORROW_SUMMARY", rajuLogin).get("title")).isEqualTo("Tomorrow: 1 booking for you");
        assertThat(m.get("url")).isEqualTo("/salon/day?date=2026-11-11");

        // Once everyone had it, the next rounds don't search the day's bookings again (and a booking made after
        // that gets no summary that day)
        assertThat(count("salon_summary_done WHERE kind = 'EVENING'")).isZero();
        CLOCK.set(at("20:11"));
        assertThat(summaries.runOnce()).isZero();
        assertThat(count("salon_summary_done WHERE kind = 'EVENING'")).isEqualTo(1);

        // The next morning's window has passed by 11:00: not sent late
        CLOCK.set(tomorrow930.minus(Duration.ofMinutes(10)).plus(Duration.ofHours(2)));   // 11:20
        assertThat(summaries.runOnce()).isZero();
        // Nothing booked for the day after: nothing in that evening
        CLOCK.set(at("20:10").plus(Duration.ofDays(1)));
        assertThat(summaries.runOnce()).isZero();
    }

    @Test
    void someoneWhoSwitchedASummaryOffDoesntGetItAndOnlyPeopleOfASalonCanChangeTheirs() {
        book(at("10:30"), raju);
        Reply mine = get("/salon/summaries", rajuLogin);
        assertThat(mine.body()).isEqualTo(Map.of("morning", true, "evening", true));
        Reply off = put("/salon/summaries", Map.of("morning", false), rajuLogin);
        assertThat(off.body()).isEqualTo(Map.of("morning", false, "evening", true));
        // Someone with no salon: 404 NO_SHOP
        assertThat(field(put("/salon/summaries", Map.of("morning", false), person()).body(), "code"))
                .isEqualTo("NO_SHOP");

        assertThat(summaries.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SALON_DAY_SUMMARY' AND user_id = '" + rajuLogin + "'"))
                .isZero();
        assertThat(count("notification_jobs WHERE type = 'SALON_DAY_SUMMARY' AND user_id = '" + owner + "'"))
                .isEqualTo(1);
    }

    @Test
    void aSalonOffTheAppGetsNoSummaryAndACancelledBookingIsntCounted() {
        UUID kept = book(at("10:30"), raju);
        UUID gone = book(at("11:30"), suresh);
        jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_SALON' WHERE id = ?", gone);
        assertThat(summaries.runOnce()).isEqualTo(2);
        assertThat(message("SALON_DAY_SUMMARY", owner).get("title")).isEqualTo("Today: 1 booking");
        assertThat(kept).isNotNull();

        TestData.clean(jdbc);
        setUp();
        book(at("10:30"), raju);
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(summaries.runOnce()).isZero();
    }

    // ---------- a walk-in kept for later ----------

    @Test
    void aWalkInIsKeptForLaterTodayItsTimeIsTakenAndTheCustomerGetsAnSmsWithIt() {
        CLOCK.set(at("14:00"));
        book(at("15:00"), raju);   // busy from 3:00 to 3:30
        CLOCK.set(at("15:00"));
        List<?> options = (List<?>) get("/salon/walk-ins/options?services=" + haircut, owner).body();
        Map<?, ?> rajuOption = byStaff(options, raju);
        assertThat(rajuOption.get("freeNow")).isEqualTo(false);
        String rajuFree = (String) rajuOption.get("startAt");
        assertThat(Instant.parse(rajuFree)).isEqualTo(at("15:30"));
        assertThat(get("/salon/walk-ins/texts", owner).body()).isEqualTo(Map.of("sms", true));
        // The prices at that time (an offer may start or end in between), as the walk-in will be priced
        Reply prices = get("/salon/walk-ins/prices?at=" + rajuFree, owner);
        assertThat(prices.status()).as(prices.text()).isEqualTo(200);
        assertThat(field(((List<?>) prices.body()).get(0), "pricePaise")).isEqualTo(15000);

        UUID key = UUID.randomUUID();
        Reply kept = walkIn(raju, rajuFree, "Amit", "+91 98480 12345", key);
        assertThat(kept.status()).as(kept.text()).isEqualTo(201);
        assertThat(field(kept.body(), "status")).isEqualTo("CONFIRMED");
        assertThat(field(kept.body(), "startedAt")).isNull();   // not started: the customer comes back later
        assertThat(Instant.parse((String) field(kept.body(), "startsAt"))).isEqualTo(at("15:30"));
        // The SMS goes out after the walk-in is saved; the number is kept nowhere
        waitFor(() -> !TEXTS.isEmpty());
        assertThat(TEXTS.get(0)).containsExactly("9848012345", "walk-in-time-template",
                Map.of("SALON", "Raju's Salon", "TIME", "3:30 PM"));
        assertThat(count("appointments WHERE guest_name = 'Amit'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM appointments WHERE row(appointments.*)::text "
                + "LIKE '%9848012345%'", Integer.class)).isZero();

        // Its time is gone for online bookings (one at 3:30 goes to Suresh), and it is started with no code when the
        // customer comes back
        CLOCK.set(at("14:55"));
        Reply online = bookReply(at("15:30"));
        assertThat(online.status()).as(online.text()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT staff_id FROM appointments WHERE id = ?", UUID.class,
                UUID.fromString((String) field(online.body(), "id")))).isEqualTo(suresh);
        CLOCK.set(at("15:30"));
        Reply started = post("/salon/appointments/" + field(kept.body(), "id") + "/start", Map.of(), owner);
        assertThat(started.status()).as(started.text()).isEqualTo(200);
        assertThat(field(started.body(), "status")).isEqualTo("IN_SERVICE");
        // Its first answer was lost and the screen tries again with the same key: the same walk-in, now started (even
        // though "now" and "later" changed in between), never a second one
        Reply again = walkIn(raju, null, "Amit", null, key);
        assertThat(field(again.body(), "id")).isEqualTo(field(kept.body(), "id"));
        assertThat(count("appointments WHERE guest_name = 'Amit'")).isEqualTo(1);
    }

    @Test
    void aLaterWalkInTimeMustBeLaterTodayInHisHoursAndFreeAndTheNumberMustBeAMobile() {
        CLOCK.set(at("15:00"));
        // A time that has just passed (the screen offered it a minute ago): 409, pick another; tomorrow, after his
        // hours: 400
        assertThat(field(walkIn(raju, at("14:59").toString(), null, null).body(), "code"))
                .isEqualTo("WALK_IN_TIME_PASSED");
        assertThat(walkIn(raju, at("16:00").plus(Duration.ofDays(1)).toString(), null, null).status())
                .isEqualTo(400);
        Reply late = walkIn(raju, at("20:45").toString(), null, null);
        assertThat(late.status()).isEqualTo(400);
        assertThat(late.text()).contains("outside Raju's hours");
        // A number without a later time, and one that isn't a mobile
        assertThat(walkIn(raju, null, null, "9848012345").status()).isEqualTo(400);
        assertThat(walkIn(raju, at("16:00").toString(), null, "12345").status()).isEqualTo(400);
        // A time someone just took
        book(at("16:00"), raju);
        Reply taken = walkIn(raju, at("16:00").toString(), null, null);
        assertThat(field(taken.body(), "code")).isEqualTo("BARBER_BUSY");
        assertThat(field(taken.body(), "message").toString()).contains("isn't free at 4:00 PM any more");
        assertThat(TEXTS).isEmpty();
    }

    @Test
    void theWalkInSmsHasADailyLimitPerNumberButTheWalkInIsStillKept() {
        CLOCK.set(at("10:00"));
        for (int i = 0; i < 4; i++) {
            Reply r = walkIn(i % 2 == 0 ? raju : suresh, at("1" + (3 + i) + ":00").toString(), null, "9848012345");
            assertThat(r.status()).as(r.text()).isEqualTo(201);
        }
        waitFor(() -> TEXTS.size() >= 3);
        sleep(300);   // a fourth would have gone out by now
        assertThat(TEXTS).hasSize(3);
        assertThat(count("appointments WHERE kind = 'WALK_IN' AND status = 'CONFIRMED'")).isEqualTo(4);
    }

    // ---------- Get found on Google Maps too ----------

    @Test
    void anOwnerIsToldOnceWhenGoogleHasNoSuchSalonNearHisPinRemindedAWeekLaterThenLeftAlone() {
        PLACES.set(places(place("Sharma Salon", 17.4652, 78.3641), place("Raju Tea Stall", 17.5000, 78.4000)));
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(KEY_SEEN.get()).isEqualTo("test-google-key");
        Map<String, Object> told = message("SALON_GOOGLE_LISTING", owner);
        assertThat(told.get("title")).isEqualTo("Get found on Google Maps too");
        assertThat(told.get("body").toString()).contains("can't see Raju's Salon yet");
        // Only the owner, and his card on Today
        assertThat(count("notification_jobs WHERE type LIKE 'SALON_GOOGLE%' AND user_id <> '" + owner + "'")).isZero();
        assertThat(get("/shops/me/google-listing", owner).body())
                .isEqualTo(Map.of("show", true, "addUrl", "https://business.google.com/create"));
        assertThat(field(get("/shops/me/google-listing", rajuLogin).body(), "show")).isEqualTo(false);
        // Asked again only when due
        assertThat(listing.runOnce()).isZero();

        CLOCK.advance(Duration.ofDays(7).plusMinutes(1));
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(message("SALON_GOOGLE_LISTING_AGAIN", owner).get("title")).isEqualTo("Still not on Google Maps");
        CLOCK.advance(Duration.ofDays(30));
        assertThat(listing.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type LIKE 'SALON_GOOGLE%'")).isEqualTo(2);

        // "I've added it": the card goes for good (a helper can't answer for him)
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(field(post("/shops/me/google-listing/answer", Map.of("answer", "ADDED"), helper).body(), "code"))
                .isEqualTo("OWNER_ONLY");
        assertThat(post("/shops/me/google-listing/answer", Map.of("answer", "MAYBE"), owner).status()).isEqualTo(400);
        assertThat(field(post("/shops/me/google-listing/answer", Map.of("answer", "ADDED"), owner).body(), "show"))
                .isEqualTo(false);
        assertThat(field(get("/shops/me/google-listing", owner).body(), "show")).isEqualTo(false);
    }

    @Test
    void aSalonGoogleHasNearItsPinIsLeftAloneAndSoIsOneThatCantBeToldApartOrWhenGoogleCantAnswer() {
        // On Google as "Raju Salon & Spa", 40 m away
        PLACES.set(places(place("Raju Salon & Spa", 17.4653, 78.3643)));
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM salon_google_listing WHERE shop_id = ?", String.class,
                salon)).isEqualTo("FOUND");
        assertThat(count("notification_jobs WHERE type LIKE 'SALON_GOOGLE%'")).isZero();

        // Google refuses (the Places API off for the key): asked again the next day, nothing said
        TestData.clean(jdbc);
        setUp();
        PLACES_STATUS.set(403);
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM salon_google_listing WHERE shop_id = ?", String.class,
                salon)).isEqualTo("ERROR");
        assertThat(count("notification_jobs WHERE type LIKE 'SALON_GOOGLE%'")).isZero();
        assertThat(listing.runOnce()).isZero();
        CLOCK.advance(Duration.ofDays(1).plusMinutes(1));
        PLACES_STATUS.set(200);
        PLACES.set("{}");   // Google has nothing at all near it
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SALON_GOOGLE_LISTING'")).isEqualTo(1);

        // A name made only of words every salon has: can't tell, nothing said, never asked
        TestData.clean(jdbc);
        setUp();
        jdbc.update("UPDATE shops SET name = 'Unisex Hair Salon' WHERE id = ?", salon);
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM salon_google_listing WHERE shop_id = ?", String.class,
                salon)).isEqualTo("UNSURE");
        assertThat(count("notification_jobs WHERE type LIKE 'SALON_GOOGLE%'")).isZero();
    }

    @Test
    void googleRefusingEveryTimeIsAskedAgainWeeklySoAKeyFixedLaterStillReachesTheSalon() {
        PLACES_STATUS.set(403);
        for (int i = 0; i < 5; i++) {
            assertThat(listing.runOnce()).as("try " + (i + 1)).isEqualTo(1);
            CLOCK.advance(Duration.ofDays(1).plusMinutes(1));
        }
        assertThat(listing.runOnce()).isZero();   // after five tries a day apart: weekly
        CLOCK.advance(Duration.ofDays(6));
        PLACES_STATUS.set(200);
        PLACES.set("{}");
        assertThat(listing.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SALON_GOOGLE_LISTING'")).isEqualTo(1);
    }

    @Test
    void theOwnersAnswerWhileGoogleIsAskedStandsAndASuspendedSalonShowsNoCard() {
        PLACES.set("{}");
        assertThat(listing.runOnce()).isEqualTo(1);   // told
        // The job read the salon (not answered), then the owner says "I've added it" while Google answers
        post("/shops/me/google-listing/answer", Map.of("answer", "ADDED"), owner);
        Instant recheck = jdbc.queryForObject("SELECT next_check_at FROM salon_google_listing WHERE shop_id = ?",
                java.time.OffsetDateTime.class, salon).toInstant();
        assertThat(listingStore.save(salon, "MISSING", 2, CLOCK.instant(), null, false, true, false)).isFalse();
        assertThat(jdbc.queryForObject("SELECT next_check_at FROM salon_google_listing WHERE shop_id = ?",
                java.time.OffsetDateTime.class, salon).toInstant()).isEqualTo(recheck);
        assertThat(count("salon_google_listing WHERE reminded_at IS NOT NULL")).isZero();

        // Another salon told, then suspended: no card, and its recheck stops
        TestData.clean(jdbc);
        setUp();
        assertThat(listing.runOnce()).isEqualTo(1);
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(field(get("/shops/me/google-listing", owner).body(), "show")).isEqualTo(false);
        assertThat(listingStore.save(salon, "MISSING", 2, CLOCK.instant(), null, false, true, false)).isFalse();
        assertThat(count("salon_google_listing WHERE next_check_at IS NOT NULL")).isZero();
    }

    // ---------- helpers ----------

    private static String places(String... places) {
        return "{\"places\":[" + String.join(",", places) + "]}";
    }

    private static String place(String name, double lat, double lng) {
        return "{\"displayName\":{\"text\":\"" + name + "\",\"languageCode\":\"en\"},\"location\":{\"latitude\":" + lat
                + ",\"longitude\":" + lng + "}}";
    }

    private static void waitFor(java.util.function.BooleanSupplier done) {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waited 5 s").isLessThan(until);
            sleep(20);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Map<String, Object> message(String type, UUID to) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT title, body, url FROM notification_jobs "
                + "WHERE type = ? AND user_id = ?", type, to);
        assertThat(rows).as(type + " to " + to).hasSize(1);
        return rows.get(0);
    }

    private Reply walkIn(UUID staff, String startAt, String name, String phone) {
        return walkIn(staff, startAt, name, phone, UUID.randomUUID());
    }

    private Reply walkIn(UUID staff, String startAt, String name, String phone, UUID key) {
        Map<String, Object> body = new HashMap<>();
        body.put("staffId", staff.toString());
        body.put("serviceIds", List.of(haircut.toString()));
        if (startAt != null) {
            body.put("startAt", startAt);
        }
        if (name != null) {
            body.put("name", name);
        }
        if (phone != null) {
            body.put("phone", phone);
        }
        return call(HttpMethod.POST, "/salon/walk-ins", body, owner, key);
    }

    /** An online booking at this time by a new customer (the salon's barber choice: see the class comment). */
    /** A customer's booking, with the given barber (the app picks one; the test says which). */
    private UUID book(Instant start, UUID staff) {
        Reply r = bookReply(start);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        UUID id = UUID.fromString((String) field(r.body(), "id"));
        jdbc.update("UPDATE appointments SET staff_id = ? WHERE id = ?", staff, id);
        return id;
    }

    private Reply bookReply(Instant start) {
        Map<String, Object> body = new HashMap<>();
        body.put("salonId", salon.toString());
        body.put("serviceIds", List.of(haircut.toString()));
        body.put("startAt", start.toString());
        return call(HttpMethod.POST, "/bookings", body, person(), UUID.randomUUID());
    }

    private static Map<?, ?> byStaff(List<?> options, UUID staff) {
        return options.stream().map(o -> (Map<?, ?>) o).filter(o -> staff.toString().equals(o.get("staffId")))
                .findFirst().orElseThrow();
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "93" + String.format("%08d", ++phones));
        return id;
    }

    private UUID barber(String name) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", List.of(haircut)), owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", "09:00", "end", "21:00"));
        }
        Reply h = put("/salon/staff/" + id + "/hours", Map.of("version", field(s.body(), "version"), "hours", hours),
                owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        return id;
    }

    private static List<Map<String, Object>> week(String open, String close) {
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(Map.of("weekday", d, "open", open, "close", close));
        }
        return days;
    }

    private static Map<String, Object> service(String name, int minutes, long paise) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("durationMinutes", minutes);
        body.put("pricePaise", paise);
        return body;
    }

    /** A moment on Tuesday 10 Nov 2026, India time. */
    private static Instant at(String hhmm) {
        return LocalDate.of(2026, 11, 10).atTime(LocalTime.parse(hhmm)).atZone(INDIA).toInstant();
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

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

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
