package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.notifications.domain.NotificationJob;
import in.apnidukan.notifications.domain.PushSubscription;
import in.apnidukan.notifications.service.NotificationSendJob;
import in.apnidukan.notifications.domain.NotificationJob;
import in.apnidukan.notifications.service.AppPushSender;
import in.apnidukan.notifications.service.PushSender;
import in.apnidukan.salon.service.AutoEndJob;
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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Online booking, walk-ins and the salon's daily work end to end, against real Postgres and Redis in Docker, with a
 * clock the test moves by hand. Races are fired at the same moment from two threads: the database's own rules
 * must let exactly the right one through.
 *
 * The salon: Raju does Haircut (30) and Beard (15); Sunil does Haircut and Facial (45). Both work every day
 * 10:00-21:00. "Now" starts at Tuesday 10 Nov 2026, 10:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonBookingIntegrationTest.Fakes.class})
class SalonBookingIntegrationTest {

    static final Instant TUESDAY_10_00 = Instant.parse("2026-11-10T04:30:00Z");
    static final TestClock CLOCK = new TestClock(TUESDAY_10_00);
    static final List<String> PUSHED = new CopyOnWriteArrayList<>();
    static volatile PushSender.Result pushResult = PushSender.Result.SENT;
    /** What the Android apps got (FCM): "token type url title". */
    static final List<String> APP_PUSHED = new CopyOnWriteArrayList<>();
    static volatile PushSender.Result appPushResult = PushSender.Result.SENT;
    /** Whether Firebase is set up on the server, as the fake app sender says. */
    static volatile boolean appPushOn = true;
    static final List<String> TEXTED = new CopyOnWriteArrayList<>();
    /** Booking numbers to hand out before random ones (to make two bookings clash on one). */
    static final java.util.Deque<String> NEXT_NUMBERS = new java.util.concurrent.ConcurrentLinkedDeque<>();

    private static final String FCM = "https://fcm.googleapis.com/fcm/send/device-1";
    /** An Android app's FCM registration token (the shape Firebase gives: letters, digits, ':', '_', '-'). */
    private static final String APP_TOKEN = "fQw3Ab-Z9_x:APA91bH" + "k".repeat(140);
    private static final String P256DH =
            "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q";
    /** The device's 16-byte auth value: bytes 100..115, base64url. */
    private static final String DEVICE_A = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new byte[] {100, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111, 112, 113, 114, 115});

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        in.apnidukan.common.notify.TextMessages recordingTextMessages() {
            return (phone, templateId, variables) -> {
                TEXTED.add(phone + " " + templateId + " " + new java.util.TreeMap<>(variables));
                return true;
            };
        }

        @Bean
        @Primary
        in.apnidukan.salon.service.BookingNumbers forcedBookingNumbers() {
            return new in.apnidukan.salon.service.BookingNumbers() {
                @Override
                public String next() {
                    String forced = NEXT_NUMBERS.poll();
                    return forced != null ? forced : super.next();
                }
            };
        }

        @Bean
        @Primary
        AppPushSender recordingAppPushSender() {
            return new AppPushSender() {
                @Override
                public boolean configured() {
                    return appPushOn;
                }

                @Override
                public PushSender.Result send(PushSubscription device, NotificationJob message) {
                    APP_PUSHED.add(device.endpoint() + " " + message.type() + " " + message.url() + " "
                            + message.title());
                    return appPushResult;
                }
            };
        }

        @Bean
        @Primary
        PushSender recordingPushSender() {
            return (PushSubscription device, String payload) -> {
                PUSHED.add(payload);
                return pushResult;
            };
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry, true); // has kirana cases: kirana on
        // Only this type has an SMS template in the tests: it goes out as SMS too, the others don't
        registry.add("app.sms.template.booking-cancelled-by-salon", () -> "tpl-salon-cancel");
        // Batches of one: every automatic-end round in these tests goes through the batch loop
        registry.add("app.jobs.auto-end-batch", () -> "1");
        // Slices of two rows, four rows a run: a deleted account's messages take several slices and runs
        registry.add("app.jobs.account-wipe-slice", () -> "2");
        registry.add("app.jobs.account-wipe-per-run", () -> "4");
        // G1: the Play review number is on, so its booking rule is checked (every other customer books as before)
        registry.add("app.auth.play-review.phone", () -> "9000000577");
        registry.add("app.auth.play-review.code", () -> "482915");
    }

    @Autowired in.apnidukan.notifications.service.SalonMessagePurgeJob purges;
    @Autowired in.apnidukan.salon.service.SalonClosingJob closings;
    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired AutoEndJob autoEnd;
    @Autowired in.apnidukan.salon.service.SalonProfileFacts supportFacts;
    @Autowired in.apnidukan.common.context.SupportVisits supportVisits;
    @Autowired in.apnidukan.notifications.service.AccountWipeJob wipes;
    @Autowired in.apnidukan.salon.repo.AppointmentStore store_;
    @Autowired NotificationSendJob sender;
    @Autowired in.apnidukan.notifications.service.MessageCleanupJob messageCleanup;
    @Autowired in.apnidukan.notifications.repo.NotificationStore store;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID raju;
    UUID sunil;
    UUID haircut;
    UUID beard;
    UUID facial;
    UUID customer;
    UUID customer2;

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
        CLOCK.set(TUESDAY_10_00);
        PUSHED.clear();
        APP_PUSHED.clear();
        appPushResult = PushSender.Result.SENT;
        appPushOn = true;
        TEXTED.clear();
        NEXT_NUMBERS.clear();
        pushResult = PushSender.Result.SENT;

        owner = person("9000000001");
        customer = person("9000000101");
        customer2 = person("9000000102");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        haircut = id(post("/salon/services", service("Haircut", 30, 15000), owner));
        beard = id(post("/salon/services", service("Beard trim", 15, 8000), owner));
        facial = id(post("/salon/services", service("Facial", 45, 40000), owner));
        raju = barber("Raju", List.of(haircut, beard));
        CLOCK.advance(Duration.ofSeconds(1));   // Sunil is added after Raju: with equal load, Raju is tried first
        sunil = barber("Sunil", List.of(haircut, facial));
        CLOCK.set(TUESDAY_10_00);
    }

    // ---------- booking ----------

    @Test
    void thePlayReviewAccountBooksOnlyAtATestSalon() {
        UUID review = person("9000000577");
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", review);
        // Our salon's owner is a real account: Google's reviewer must never book there
        Reply refused = book(review, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(refused.status()).as(refused.text()).isEqualTo(409);
        assertThat(field(refused.body(), "code")).isEqualTo("REVIEW_TEST_SALONS_ONLY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM appointments WHERE customer_id = ?", Integer.class,
                review)).isZero();
        // Everyone else books there as before
        assertThat(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);

        // A test salon (its owner a test account, as the review salon is): the reviewer can try booking
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", owner);
        Reply booked = book(review, at("14:00"), List.of(haircut), UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
    }

    @Test
    void aTestSalonIsThereForTestAccountsOnlyNeverForRealCustomers() {
        // Deepak 7: the Play review salon (its owner a test account) is hidden from real customers everywhere
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", owner);
        long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        jdbc.update("UPDATE shops SET link_code = '87v5vig' WHERE id = ?", salon);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).as("the list").isEmpty();
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365&q=haircut", customer).body()).as("search").isEmpty();
        for (String path : List.of("/salons/" + salon, "/salons/by-code/" + code, "/salons/by-code/87v5vig", "/salons/" + salon + "/services",
                "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-11-10")) {
            Reply r = get(path, customer);
            assertThat(r.status()).as(path + ": " + r.text()).isEqualTo(404);
            assertThat(field(r.body(), "code")).isEqualTo("SALON_NOT_FOUND");
        }
        Reply refused = book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(refused.status()).as(refused.text()).isEqualTo(404);
        assertThat(field(refused.body(), "code")).isEqualTo("SALON_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM appointments WHERE customer_id = ?", Integer.class,
                customer)).isZero();

        // The review account and any other test account find it, open it and book
        UUID review = person("9000000577");
        UUID tester = person("9000000578");
        jdbc.update("UPDATE users SET test_account = true WHERE id IN (?, ?)", review, tester);
        for (UUID who : List.of(review, tester)) {
            List<?> near = (List<?>) get("/salons?lat=17.466&lng=78.365", who).body();
            assertThat(near).as("the list").singleElement().satisfies(s -> assertThat(field(s, "id"))
                    .isEqualTo(salon.toString()));
            assertThat(get("/salons/" + salon, who).status()).isEqualTo(200);
            assertThat(field(get("/salons/by-code/" + code, who).body(), "id")).isEqualTo(salon.toString());
            assertThat(field(get("/salons/by-code/87v5vig", who).body(), "id")).isEqualTo(salon.toString());
        }
        assertThat(book(review, at("12:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);
        assertThat(book(tester, at("14:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);

        // A real salon again: everyone sees it
        jdbc.update("UPDATE users SET test_account = false WHERE id = ?", owner);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).hasSize(1);
    }

    @Test
    void salonsWithin2KmComeNearestFirst30APageAndPausedOrFarOnesNeverCutAPageShort() {
        // 34 more salons around the customer, 30 m apart going north from the existing one (~150 m away)
        java.util.Set<String> expected = new java.util.HashSet<>(List.of(salon.toString()));
        for (int i = 0; i < 34; i++) {
            UUID id = UUID.randomUUID();
            TestData.salon(jdbc, id, person("97000000" + String.format("%02d", i)));
            jdbc.update("UPDATE shops SET status = 'APPROVED', name = ?, latitude = ? WHERE id = ?", "Salon " + i,
                    new java.math.BigDecimal("17.467000").add(new java.math.BigDecimal("0.000300")
                            .multiply(java.math.BigDecimal.valueOf(i))), id);
            expected.add(id.toString());
        }
        UUID paused = UUID.randomUUID();
        TestData.salon(jdbc, paused, person("9700000099"));
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", paused);
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, ?)",
                paused, java.sql.Timestamp.from(TUESDAY_10_00.plusSeconds(3600)), owner,
                java.sql.Timestamp.from(TUESDAY_10_00));
        UUID far = UUID.randomUUID();   // about 3.3 km north: outside 2 km
        TestData.salon(jdbc, far, person("9700000098"));
        jdbc.update("UPDATE shops SET status = 'APPROVED', latitude = 17.496000 WHERE id = ?", far);
        UUID kirana = UUID.randomUUID();   // near, but not a salon
        TestData.shop(jdbc, kirana, person("9700000097"));
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", kirana);

        List<?> first = (List<?>) get("/salons?lat=17.466&lng=78.365", customer).body();
        assertThat(first).hasSize(30);
        Object last = first.get(29);
        List<?> second = (List<?>) get("/salons?lat=17.466&lng=78.365&afterDistance="
                + field(last, "distanceMetres") + "&afterId=" + field(last, "id"), customer).body();
        assertThat(second).hasSize(5);   // 35 in all: the last page is shorter than 30
        List<Object> all = new java.util.ArrayList<>(first);
        all.addAll(second);
        assertThat(all).extracting(x -> (String) field(x, "id")).containsExactlyInAnyOrderElementsOf(expected);
        List<Double> metres = all.stream().map(x -> ((Number) field(x, "distanceMetres")).doubleValue()).toList();
        assertThat(metres).isSorted();
        assertThat(metres.get(metres.size() - 1)).isLessThanOrEqualTo(2000.0);
        assertThat(((Number) field(first.get(0), "distanceKm")).doubleValue()).isBetween(0.1, 0.2);   // ~150 m
        assertThat(get("/salons?lat=17.466&lng=78.365&afterDistance=10", customer).status()).isEqualTo(400);
    }

    /** An approved salon at this latitude, on the customer's longitude (78.365). */
    private UUID salonAt(String latitude, String phone) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, person(phone));
        jdbc.update("UPDATE shops SET status = 'APPROVED', latitude = ?, longitude = 78.365 WHERE id = ?",
                new java.math.BigDecimal(latitude), id);
        return id;
    }

    private List<?> salonsPage(Object after) {
        String cursor = after == null ? "" : "&afterDistance=" + field(after, "distanceMetres") + "&afterId="
                + field(after, "id");
        Reply r = get("/salons?lat=17.466&lng=78.365" + cursor, customer);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (List<?>) r.body();
    }

    @Test
    void salonsAtTheSameSpotAcrossAPageEdgeAreEachShownOnceAndExactly30GiveAnEmptySecondPage() {
        jdbc.update("UPDATE shops SET latitude = 17.467, longitude = 78.365 WHERE id = ?", salon);
        java.util.Set<String> expected = new java.util.HashSet<>(List.of(salon.toString()));
        for (int i = 0; i < 29; i++) {   // 30 salons, all the same distance away: only the id orders them
            expected.add(salonAt("17.467000", "97100000" + String.format("%02d", i)).toString());
        }
        List<?> first = salonsPage(null);
        assertThat(first).hasSize(30);
        assertThat(first).extracting(x -> (String) field(x, "id")).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(salonsPage(first.get(29))).isEmpty();

        String extra = salonAt("17.467000", "9710000099").toString();   // a 31st at the same spot
        List<?> again = salonsPage(null);
        List<?> rest = salonsPage(again.get(29));
        assertThat(rest).hasSize(1);
        expected.add(extra);
        List<Object> all = new java.util.ArrayList<>(again);
        all.addAll(rest);
        assertThat(all).extracting(x -> (String) field(x, "id")).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void theSalonsEdgeIs2KmAndBadPagingOrAPointOutsideIndiaIsRefused() {
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        // On a sphere 0.017897 degrees of latitude is ~1990 m and 0.018076 is ~2010 m
        UUID inside = salonAt("17.483897", "9720000001");
        salonAt("17.484076", "9720000002");
        List<?> near = salonsPage(null);
        assertThat(near).extracting(x -> (String) field(x, "id")).containsExactly(inside.toString());
        assertThat(((Number) field(near.get(0), "distanceMetres")).doubleValue()).isBetween(1985.0, 1995.0);

        assertThat(field(get("/salons?lat=51.5&lng=-0.12", customer).body(), "code")).isEqualTo("VALIDATION_FAILED");
        assertThat(get("/salons?lat=17.466&lng=78.365&afterId=" + UUID.randomUUID(), customer).status())
                .isEqualTo(400);
        for (String bad : List.of("abc", "NaN", "Infinity", "-1")) {
            assertThat(get("/salons?lat=17.466&lng=78.365&afterDistance=" + bad + "&afterId=" + UUID.randomUUID(),
                    customer).status()).as(bad).isEqualTo(400);
        }
    }

    @Test
    void aBookingLeftUnstartedForMoreThanADayIsClosedQuietly() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:00").plus(Duration.ofDays(1)).plus(Duration.ofMinutes(16)));
        assertThat(autoEnd.runOnce()).isEqualTo(1);
        assertThat(status(b)).isEqualTo("NO_SHOW");
        assertThat(count("customer_strikes")).isZero();
        assertThat(jobs(b)).noneMatch(j -> j.startsWith("BOOKING_NO_SHOW"));
    }

    @Test
    void theNoShowRoundWorksInBatchesAndTheDayQueryReadsOnlyThatDay() {
        UUID first = id(book(customer, at("10:30"), List.of(beard), UUID.randomUUID()));
        UUID second = id(book(customer2, at("10:30"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("10:46"));
        // Two waiting bookings, a batch of one: one at a time, oldest first, each only once
        assertThat(store_.markNoShows(at("10:31"), at("10:46"), 1)).hasSize(1);
        assertThat(store_.markNoShows(at("10:31"), at("10:46"), 1)).hasSize(1);
        assertThat(store_.markNoShows(at("10:31"), at("10:46"), 1)).isEmpty();
        assertThat(List.of(status(first), status(second))).containsOnly("NO_SHOW");
        // The day view finds what overlaps the day through time_range, including one that started the day before
        assertThat(store_.forDay(salon, at("10:00"), at("11:00"))).extracting(a -> a.id())
                .contains(first, second);
        assertThat(store_.forDay(salon, at("11:00"), at("12:00"))).extracting(a -> a.id())
                .doesNotContain(first, second);

        // A leave from 11 to 13 Nov shows on the 12th though it started the day before and ends the day after;
        // a removed block never shows
        Instant day12 = at("00:00").plus(Duration.ofDays(2));
        UUID leave = id(post("/salon/staff/" + sunil + "/blocks", Map.of("type", "LEAVE",
                "startAt", day12.minus(Duration.ofDays(1)).toString(),
                "endAt", day12.plus(Duration.ofDays(2)).toString()), owner));
        UUID gone = id(post("/salon/staff/" + raju + "/blocks", Map.of("type", "LEAVE",
                "startAt", day12.toString(), "endAt", day12.plus(Duration.ofHours(10)).toString()), owner));
        assertThat(delete("/salon/staff/" + raju + "/blocks/" + gone, owner).status()).isEqualTo(204);
        assertThat(store_.forDay(salon, day12, day12.plus(Duration.ofDays(1)))).extracting(a -> a.id())
                .containsExactly(leave);
        // A day ending exactly when something starts doesn't include it ([) ranges)
        assertThat(store_.forDay(salon, day12.minus(Duration.ofDays(2)), day12.minus(Duration.ofDays(1))))
                .extracting(a -> a.id()).doesNotContain(leave);
    }

    @Test
    void aCustomerFindsTheSalonSeesFreeTimesAndBooks() {
        List<?> near = (List<?>) get("/salons?lat=17.466&lng=78.365", customer).body();
        assertThat(near).hasSize(1);
        assertThat(field(near.get(0), "id")).isEqualTo(salon.toString());
        assertThat((List<?>) get("/salons/" + salon + "/services", customer).body()).hasSize(3);

        Reply slots = get("/salons/" + salon + "/availability?services=" + haircut + "," + beard
                + "&date=2026-11-10", customer);
        List<?> starts = (List<?>) field(slots.body(), "starts");
        assertThat(field(starts.get(0), "time")).isEqualTo("10:30");   // 30 minutes' notice, on a quarter hour
        assertThat(field(slots.body(), "durationMinutes")).isEqualTo(45);

        Reply booked = book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        assertThat((String) field(booked.body(), "bookingNo")).matches("S[A-HJ-NP-Z2-9]{7}");
        assertThat((String) field(booked.body(), "startCode")).matches("[0-9]{4}");
        assertThat(field(booked.body(), "totalPricePaise")).isEqualTo(23000);
        assertThat(field(booked.body(), "heldUntil")).isEqualTo(at("12:10").toString());
        UUID bookingId = id(booked);
        // Only Raju does both services
        assertThat(jdbc.queryForObject("SELECT staff_id FROM appointments WHERE id = ?", UUID.class, bookingId))
                .isEqualTo(raju);
        // Confirmation now, reminder an hour before
        assertThat(jobs(bookingId)).containsExactly("BOOKING_CONFIRMED:PENDING", "BOOKING_REMINDER:PENDING");
        assertThat(jdbc.queryForObject("SELECT send_at FROM notification_jobs WHERE type = 'BOOKING_REMINDER'",
                java.time.OffsetDateTime.class).toInstant()).isEqualTo(at("11:00"));

        // The salon sees it with the customer's name, never the start code
        Reply day = get("/salon/day?date=2026-11-10", owner);
        assertThat(day.text()).contains(bookingId.toString()).doesNotContain("startCode");
        // The customer sees it with the code
        Reply mine = get("/me/bookings", customer);
        assertThat(field(((List<?>) mine.body()).get(0), "startCode")).isEqualTo(field(booked.body(), "startCode"));
        // 12:00 is now gone for haircut + beard (Raju was the only one)
        assertThat(times(haircut + "," + beard)).doesNotContain("12:00", "12:15", "12:30").contains("12:45");
    }

    @Test
    void theSameIdempotencyKeyGivesBackTheSameBooking() {
        UUID key = UUID.randomUUID();
        Reply first = book(customer, at("12:00"), List.of(haircut), key);
        Reply again = book(customer, at("12:00"), List.of(haircut), key);
        assertThat(again.status()).isEqualTo(201);
        assertThat(field(again.body(), "id")).isEqualTo(field(first.body(), "id"));
        assertThat(count("appointments")).isEqualTo(1);
        assertThat(book(customer, at("12:00"), List.of(haircut), null).status()).isEqualTo(400);
    }

    @Test
    void twoCustomersRacingForTheLastFreeBarberCantBothGetHim() throws Exception {
        List<Reply> replies = race(() -> book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()),
                () -> book(customer2, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));
        assertThat(replies.stream().map(Reply::status).sorted().toList()).containsExactly(201, 409);
        Reply lost = replies.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
        assertThat(field(lost.body(), "code")).isEqualTo("SLOT_TAKEN");
        assertThat((List<?>) field(field(lost.body(), "details"), "nearest")).hasSize(3);
        assertThat(count("appointments")).isEqualTo(1);
    }

    @Test
    void withTwoBarbersFreeBothBookingsLandOnDifferentBarbers() throws Exception {
        List<Reply> replies = race(() -> book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()),
                () -> book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(replies).allMatch(r -> r.status() == 201);
        assertThat(jdbc.queryForList("SELECT DISTINCT staff_id FROM appointments", UUID.class))
                .containsExactlyInAnyOrder(raju, sunil);
    }

    @Test
    void aCustomerCanHoldTwoBookingsAtOnce() throws Exception {
        assertThat(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);
        // The second and third at the same moment: the customer lock lets only one through
        List<Reply> replies = race(() -> book(customer, at("13:00"), List.of(haircut), UUID.randomUUID()),
                () -> book(customer, at("14:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(replies.stream().map(Reply::status).sorted().toList()).containsExactly(201, 409);
        assertThat(replies.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().text())
                .contains("TOO_MANY_BOOKINGS");
    }

    @Test
    void timesOffTheGridOrOutsideTheWindowAreRefused() {
        assertThat(book(customer, at("12:07"), List.of(haircut), UUID.randomUUID()).text())
                .contains("OUTSIDE_WINDOW");
        assertThat(book(customer, at("10:15"), List.of(haircut), UUID.randomUUID()).text())
                .contains("OUTSIDE_WINDOW");   // less than 30 minutes' notice
        assertThat(book(customer, TUESDAY_10_00.plus(Duration.ofDays(8)), List.of(haircut), UUID.randomUUID())
                .text()).contains("OUTSIDE_WINDOW");   // more than 7 days ahead
        assertThat(book(customer, at("12:00"), List.of(beard, facial), UUID.randomUUID()).text())
                .contains("NO_BARBER_FOR_SERVICES");
    }

    // ---------- cancel, strikes, reschedule ----------

    @Test
    void lateCancelsAreStrikesAndThreeBlockOnlineBooking() {
        UUID early = id(book(customer, at("18:00"), List.of(haircut), UUID.randomUUID()));
        Reply onTime = post("/bookings/" + early + "/cancel", Map.of(), customer);
        assertThat(field(onTime.body(), "countedAsLate")).isEqualTo(false);

        for (String time : List.of("11:00", "11:30", "12:00")) {
            UUID b = id(book(customer, at(time), List.of(haircut), UUID.randomUUID()));
            CLOCK.set(at(time).minus(Duration.ofMinutes(20)));
            Reply late = post("/bookings/" + b + "/cancel", Map.of(), customer);
            assertThat(field(late.body(), "countedAsLate")).as(late.text()).isEqualTo(true);
            assertThat(jobs(b)).contains("BOOKING_CANCELLED:PENDING");
        }
        assertThat(count("customer_strikes")).isEqualTo(3);
        Reply blocked = book(customer, at("16:00"), List.of(haircut), UUID.randomUUID());
        assertThat(blocked.status()).isEqualTo(403);
        assertThat(field(blocked.body(), "code")).isEqualTo("BOOKING_BLOCKED");
        // Somebody else can still book
        assertThat(book(customer2, at("16:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);
        // Deleting the account (and signing up again) is no way round the block
        Reply delete = post("/auth/me/delete-code", Map.of(), customer);
        assertThat(delete.status()).as(delete.text()).isEqualTo(409);
        assertThat(field(delete.body(), "code")).isEqualTo("BOOKING_BLOCKED");
    }

    @Test
    void anAccountCantBeDeletedWithABookingStartingWithinTheHour() {
        UUID b = id(book(customer, at("11:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("10:30"));
        Reply soon = post("/auth/me/delete-code", Map.of(), customer);
        assertThat(soon.status()).as(soon.text()).isEqualTo(409);
        assertThat(field(soon.body(), "code")).isEqualTo("BOOKING_SOON");
        assertThat(status(b)).isEqualTo("CONFIRMED");
        // Cancelling it first is the way (a late cancel, a strike), then the account can go
        assertThat(post("/bookings/" + b + "/cancel", Map.of(), customer).status()).isEqualTo(200);
        assertThat(post("/auth/me/delete-code", Map.of(), customer).status()).isEqualTo(202);
    }

    @Test
    void refusedBookingAttemptsDontUseUpTheDailyChanges() {
        for (int i = 0; i < 12; i++) {   // outside the booking window: refused, not counted
            assertThat(field(book(customer, at("10:00").plus(Duration.ofDays(30)), List.of(haircut),
                    UUID.randomUUID()).body(), "code")).isEqualTo("OUTSIDE_WINDOW");
        }
        assertThat(book(customer, at("18:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);
    }

    @Test
    void oneCustomerCantHoldTwoBookingsAtTheSameTime() {
        UUID first = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        Reply overlap = book(customer, at("12:15"), List.of(haircut), UUID.randomUUID());   // another barber is free
        assertThat(overlap.status()).as(overlap.text()).isEqualTo(409);
        assertThat(field(overlap.body(), "code")).isEqualTo("OVERLAPS_YOUR_BOOKING");
        UUID second = id(book(customer, at("15:00"), List.of(haircut), UUID.randomUUID()));
        Reply move = post("/bookings/" + second + "/reschedule", Map.of("startAt", at("12:15").toString()), customer);
        assertThat(field(move.body(), "code")).isEqualTo("OVERLAPS_YOUR_BOOKING");
        // Moving a booking a little onto its own time is fine
        assertThat(post("/bookings/" + first + "/reschedule", Map.of("startAt", at("12:15").toString()), customer)
                .status()).isEqualTo(200);
    }

    @Test
    void aBookingThatCantMoveAnyMoreHasNoFreeTimesToMoveTo() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        String path = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-11-10&moving=" + b;
        assertThat(startAts(get(path, customer))).contains(at("12:15").toString());
        // Cancelled: it can't move, so no free times for it, as reschedule would answer
        assertThat(post("/bookings/" + b + "/cancel", Map.of(), customer).status()).isEqualTo(200);
        Reply dead = get(path, customer);
        assertThat(dead.status()).as(dead.text()).isEqualTo(409);
        assertThat(field(dead.body(), "code")).isEqualTo("WRONG_STATUS");
    }

    @Test
    void freeTimesForAMoveCountTheBookingsOwnTimeAsFree() {
        // Haircut + beard: only Raju does both. Booked 12:00-12:45
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));
        String path = "/salons/" + salon + "/availability?services=" + haircut + "&services=" + beard
                + "&date=2026-11-10";
        assertThat(startAts(get(path, customer))).doesNotContain(at("12:15").toString());
        assertThat(startAts(get(path + "&moving=" + b, customer))).contains(at("12:15").toString());
        // Someone else's booking can't be used to see through it
        assertThat(get(path + "&moving=" + b, customer2).status()).isEqualTo(404);
        // Nor their own booking with another live salon's free times (its services aren't that salon's): 404, as
        // for someone else's, where it would otherwise go on to that salon's setup with this booking's services
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, person("9000000008"));
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", other);
        String elsewhere = "/salons/" + other + "/availability?services=" + haircut + "&date=2026-11-10";
        Reply crossSalon = get(elsewhere + "&moving=" + b, customer);
        assertThat(crossSalon.status()).as(crossSalon.text()).isEqualTo(404);
        assertThat(field(crossSalon.body(), "code")).isEqualTo("NOT_FOUND");
    }

    @Test
    void freeTimesForAMoveAreForTheLengthItWasBookedWithEvenAfterTheSalonChangesTheService() {
        // Booked as a 30-minute haircut; then the salon makes haircuts 45 minutes, and later switches them off
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(patch("/salon/services/" + haircut, Map.of("version", 0, "durationMinutes", 45), owner).status())
                .isEqualTo(200);
        String path = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-11-10";
        assertThat(field(get(path, customer).body(), "durationMinutes")).isEqualTo(45);
        // Moving keeps the booked 30 minutes (as the move itself does): the times and their end are for that
        Reply moving = get(path + "&moving=" + b, customer);
        assertThat(moving.status()).as(moving.text()).isEqualTo(200);
        assertThat(field(moving.body(), "durationMinutes")).isEqualTo(30);
        Reply moved = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("13:00").toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(field(moved.body(), "endsAt")).isEqualTo(at("13:30").toString());
        // Switched off: a new booking can't have it, but the booked one can still see its free times to move
        assertThat(patch("/salon/services/" + haircut, Map.of("version", 1, "active", false), owner).status())
                .isEqualTo(200);
        Reply stillMoving = get(path + "&moving=" + b, customer);
        assertThat(stillMoving.status()).as(stillMoving.text()).isEqualTo(200);
        assertThat(field(stillMoving.body(), "durationMinutes")).isEqualTo(30);
    }

    @Test
    void aCustomerCanBookOrMoveAtMostTenTimesADay() {
        for (int i = 0; i < 10; i++) {
            UUID b = id(book(customer, at("18:00"), List.of(haircut), UUID.randomUUID()));
            assertThat(post("/bookings/" + b + "/cancel", Map.of(), customer).status()).isEqualTo(200);
        }
        Reply more = book(customer, at("18:00"), List.of(haircut), UUID.randomUUID());
        assertThat(more.status()).as(more.text()).isEqualTo(429);
        assertThat(field(more.body(), "code")).isEqualTo("TOO_MANY_CHANGES");
        assertThat(book(customer2, at("18:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);
    }

    @Test
    void signingOutEverywhereStopsMessagesToEveryDevice() {
        assertThat(post("/me/push-subscriptions", subscription(FCM), customer).status()).isEqualTo(204);
        assertThat(count("push_subscriptions")).isEqualTo(1);
        assertThat(post("/auth/logout-all", Map.of(), customer).status()).isEqualTo(204);
        assertThat(count("push_subscriptions")).isZero();
    }

    // ---------- choosing a barber (V251) ----------

    @Test
    void theBarbersToChooseFromDoAllTheServicesWithTheirPhotoAndWhatTheyAreBestAt() {
        UUID photo = id(upload(owner, salon, "STAFF_PHOTO", 4));
        assertThat(put("/salon/staff/" + raju + "/photo", Map.of("fileId", photo.toString()), owner).status())
                .isEqualTo(200);
        assertThat(bestAt(raju, List.of(beard), owner).status()).isEqualTo(200);

        Object both = get("/salons/" + salon + "/barbers?services=" + haircut, customer).body();
        assertThat(field(both, "choose")).isEqualTo(true);
        List<?> cards = (List<?>) field(both, "barbers");
        assertThat(cards).extracting(c -> field(c, "name")).containsExactly("Raju", "Sunil");
        assertThat((String) field(cards.get(0), "photoUrl")).startsWith("http");
        assertThat(field(cards.get(1), "photoUrl")).isNull();
        assertThat((List<?>) field(cards.get(0), "bestAt")).singleElement()
                .satisfies(b -> assertThat(field(b, "name")).isEqualTo("Beard trim"));

        // Only those who do all of them
        Object one = get("/salons/" + salon + "/barbers?services=" + haircut + "," + beard, customer).body();
        assertThat((List<?>) field(one, "barbers")).extracting(c -> field(c, "name")).containsExactly("Raju");
        Reply nobody = get("/salons/" + salon + "/barbers?services=" + beard + "," + facial, customer);
        assertThat(field(nobody.body(), "code")).as(nobody.text()).isEqualTo("NO_BARBER_FOR_SERVICES");

        // One working barber: the app shows no choice
        jdbc.update("UPDATE salon_staff SET active = false WHERE id = ?", sunil);
        assertThat(field(get("/salons/" + salon + "/barbers?services=" + haircut, customer).body(), "choose"))
                .isEqualTo(false);
    }

    @Test
    void aChosenBarbersFreeTimesAreHisOwnAndAnyBarbersAreUnchanged() {
        assertThat(book(customer2, at("12:00"), List.of(haircut, beard), UUID.randomUUID()).status()).isEqualTo(201);
        assertThat(times(haircut.toString())).contains("12:00", "12:15");   // Sunil is free
        String path = "/salons/" + salon + "/availability?date=2026-11-10&services=" + haircut + "&staffId=";
        Reply his = get(path + raju, customer);
        assertThat(((List<?>) field(his.body(), "starts"))).as(his.text()).extracting(s -> field(s, "time"))
                .contains("11:30", "12:45").doesNotContain("11:45", "12:00", "12:30");
        assertThat(((List<?>) field(get(path + sunil, customer).body(), "starts")))
                .extracting(s -> field(s, "time")).contains("12:00");
        // Not one of this salon's barbers for this, and an unknown one
        Reply cant = get("/salons/" + salon + "/availability?date=2026-11-10&services=" + facial + "&staffId=" + raju,
                customer);
        assertThat(cant.status()).as(cant.text()).isEqualTo(409);
        assertThat(field(cant.body(), "code")).isEqualTo("BARBER_NOT_AVAILABLE");
        assertThat(field(get(path + UUID.randomUUID(), customer).body(), "code")).isEqualTo("BARBER_NOT_AVAILABLE");
    }

    @Test
    void twoCustomersRacingForTheSameChosenBarberGetHimOnceAndNeverSomeoneElse() throws Exception {
        List<Reply> replies = race(
                () -> bookWith(customer, sunil, at("12:00"), List.of(haircut), UUID.randomUUID()),
                () -> bookWith(customer2, sunil, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(replies.stream().map(Reply::status).sorted().toList()).containsExactly(201, 409);
        Reply won = replies.stream().filter(r -> r.status() == 201).findFirst().orElseThrow();
        assertThat(staffOf(id(won))).isEqualTo(sunil);
        assertThat(requestedOf(id(won))).isEqualTo(sunil);
        assertThat(field(field(won.body(), "requestedBarber"), "name")).isEqualTo("Sunil");
        Reply lost = replies.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
        assertThat(field(lost.body(), "code")).isEqualTo("SLOT_TAKEN");
        assertThat(field(field(lost.body(), "details"), "anyBarberFree")).isEqualTo(true);   // Raju is
        // His own nearest times, never the one just taken
        assertThat((List<?>) field(field(lost.body(), "details"), "nearest")).hasSize(3)
                .asString().doesNotContain(at("12:00").toString());
        assertThat(count("appointments")).isEqualTo(1);
    }

    @Test
    void aChosenBarberBeingSwitchedOffIsRefusedNotSwapped() throws Exception {
        try (Held switchOff = new Held(() -> {
            jdbc.queryForList("SELECT id FROM salon_staff WHERE id = ? FOR UPDATE", raju);
            jdbc.update("UPDATE salon_staff SET active = false WHERE id = ?", raju);
        })) {
            Future<Reply> booking = background(
                    () -> bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
            waitUntilBlocked("select active from salon_staff");
            switchOff.commit();
            Reply r = booking.get(10, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.text()).isEqualTo(409);
            assertThat(field(r.body(), "code")).isEqualTo("BARBER_NOT_AVAILABLE");
        }
        assertThat(count("appointments")).isZero();
    }

    @Test
    void theSameKeyWithAnotherBarberIsAnotherBooking() {
        UUID key = UUID.randomUUID();
        UUID b = id(bookWith(customer, sunil, at("12:00"), List.of(haircut), key));
        assertThat(id(bookWith(customer, sunil, at("12:00"), List.of(haircut), key))).isEqualTo(b);   // a retry
        for (Reply other : List.of(bookWith(customer, raju, at("12:00"), List.of(haircut), key),
                book(customer, at("12:00"), List.of(haircut), key))) {
            assertThat(other.status()).as(other.text()).isEqualTo(409);
            assertThat(field(other.body(), "code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        }
        assertThat(count("appointments")).isEqualTo(1);
    }

    @Test
    void givingAwayARequestedBookingKeepsTheRequestTellsTheCustomerAndACancelIsNeverLate() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("11:30"));   // inside the last hour: a cancel would be late
        Reply given = post("/salon/appointments/" + b + "/reassign", Map.of("staffId", sunil.toString()), owner);
        assertThat(given.status()).as(given.text()).isEqualTo(200);
        assertThat(field(given.body(), "requestedStaffId")).isEqualTo(raju.toString());
        assertThat(field(given.body(), "requestedStaffName")).isEqualTo("Raju");
        assertThat(get("/salon/day?date=2026-11-10", owner).text()).contains("\"requestedStaffName\":\"Raju\"");
        assertThat(jobs(b)).contains("BOOKING_YOUR_BARBER_CHANGED:PENDING").doesNotContain("BOOKING_BARBER_CHANGED:PENDING");

        Object mine = get("/bookings/" + b, customer).body();
        assertThat(field(field(mine, "barber"), "name")).isEqualTo("Sunil");
        assertThat(field(field(mine, "requestedBarber"), "name")).isEqualTo("Raju");
        assertThat(field(mine, "barberChanged")).isEqualTo(true);
        assertThat(field(mine, "lateCancelFrom")).isEqualTo(at("12:00").toString());
        Reply cancelled = post("/bookings/" + b + "/cancel", Map.of(), customer);
        assertThat(field(cancelled.body(), "countedAsLate")).as(cancelled.text()).isEqualTo(false);
        assertThat(count("customer_strikes")).isZero();
    }

    @Test
    void keepingTheBarberItWasGivenToEndsTheQuestionUntilItIsGivenOnAgain() {
        UUID imran = barber("Imran", List.of(haircut));
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        String keep = "/bookings/" + b + "/keep-barber";
        // Nothing to answer yet, and only its own barber can be kept
        assertThat(field(post(keep, Map.of("barberId", raju.toString()), customer).body(), "barberChanged"))
                .isEqualTo(false);
        assertThat(field(post(keep, Map.of("barberId", sunil.toString()), customer).body(), "code"))
                .isEqualTo("BARBER_CHANGED");
        assertThat(jdbc.queryForObject("SELECT barber_kept_id FROM appointments WHERE id = ?", UUID.class, b)).isNull();

        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", sunil.toString()), owner).status())
                .isEqualTo(200);
        assertThat(post(keep, Map.of("barberId", sunil.toString()), customer2).status()).isEqualTo(404);
        assertThat(post(keep, Map.of(), customer).status()).isEqualTo(400);
        for (int twice = 0; twice < 2; twice++) {
            Reply kept = post(keep, Map.of("barberId", sunil.toString()), customer);
            assertThat(kept.status()).as(kept.text()).isEqualTo(200);
            assertThat(field(kept.body(), "barberChanged")).isEqualTo(false);
            assertThat(field(field(kept.body(), "barber"), "name")).isEqualTo("Sunil");
            assertThat(field(field(kept.body(), "requestedBarber"), "name")).isEqualTo("Raju");
            assertThat(field(kept.body(), "lateCancelFrom")).isEqualTo(at("11:00").toString());
        }
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(false);

        // Given on again: asked again, and a "keep Sunil" from the old screen is refused
        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", imran.toString()), owner).status())
                .isEqualTo(200);
        Reply stale = post(keep, Map.of("barberId", sunil.toString()), customer);
        assertThat(stale.status()).as(stale.text()).isEqualTo(409);
        assertThat(field(stale.body(), "code")).isEqualTo("BARBER_CHANGED");
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(true);
        assertThat(post(keep, Map.of("barberId", imran.toString()), customer).status()).isEqualTo(200);

        // Kept, so the ordinary rule counts: a cancel in the last hour is late; then nothing is left to keep
        CLOCK.set(at("11:30"));
        Reply cancelled = post("/bookings/" + b + "/cancel", Map.of(), customer);
        assertThat(field(cancelled.body(), "countedAsLate")).as(cancelled.text()).isEqualTo(true);
        assertThat(field(post(keep, Map.of("barberId", imran.toString()), customer).body(), "code"))
                .isEqualTo("WRONG_STATUS");
    }

    @Test
    void aBookingGivenBackAndAwayAgainIsAskedAboutAgainThoughTheSameBarberWasKeptBefore() {
        UUID b = keptWithSunil();
        give(b, raju);
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(false);
        give(b, sunil);
        askedAgainAndACancelIsNotLate(b);
    }

    @Test
    void aBookingMovedBackToTheBarberAskedForAndGivenAwayAgainIsAskedAboutAgain() {
        UUID b = keptWithSunil();
        Reply moved = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("12:15").toString(), "staffId",
                raju.toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(raju);
        give(b, sunil);
        askedAgainAndACancelIsNotLate(b);
    }

    @Test
    void movingToAnotherTimeWithTheBarberKeptDoesntAskAgain() {
        UUID b = keptWithSunil();
        Reply moved = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("13:00").toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(sunil);
        assertThat(field(moved.body(), "barberChanged")).isEqualTo(false);
    }

    /** Kabir: "she said yes to a time, not to a person". For everybody who asked for somebody. */
    @Test
    void aNewTimeIsNoYesToThePersonTheSalonChanged() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        String move = "/bookings/" + b + "/reschedule";
        give(b, sunil);
        // Today's app sends whom it is with; Raju is free then
        Reply back = post(move, Map.of("startAt", at("13:00").toString(), "staffId", sunil.toString()), customer);
        assertThat(back.status()).as(back.text()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(raju);
        assertThat(field(back.body(), "barberChanged")).isEqualTo(false);
        // The answer was lost, and the app sends it again
        assertThat(post(move, Map.of("startAt", at("13:00").toString(), "staffId", sunil.toString()), customer).status()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(raju);

        give(b, sunil);
        insertWalkIn(raju, "14:00", 240);
        String time = "14:00";
        for (Map<String, Object> who : List.<Map<String, Object>>of(Map.of("staffId", sunil.toString()), Map.of())) {
            Map<String, Object> body = new java.util.HashMap<>(who);
            body.put("startAt", at(time).toString());
            Reply moved = post(move, body, customer);
            assertThat(moved.status()).as(moved.text()).isEqualTo(200);
            assertThat(staffOf(b)).isEqualTo(sunil);
            assertThat(field(moved.body(), "barberChanged")).as("still a question").isEqualTo(true);
            assertThat(field(field(moved.body(), "requestedBarber"), "name")).isEqualTo("Raju");
            assertThat(field(moved.body(), "lateCancelFrom")).isEqualTo(at(time).toString());
            time = "15:00";
        }
        Reply chosen = post(move, Map.of("startAt", at("16:00").toString(), "staffId", sunil.toString(), "byName", true), customer);
        assertThat(field(chosen.body(), "barberChanged")).as(chosen.text()).isEqualTo(false);
        assertThat(field(field(chosen.body(), "requestedBarber"), "name")).isEqualTo("Sunil");
        assertThat(field(chosen.body(), "lateCancelFrom")).isEqualTo(at("15:00").toString());
    }

    /** Not only for who chose a woman: Raju's profile is Imran's now. */
    @Test
    void whoAskedForSomebodyWhoseProfileIsSomebodyElsesIsToldAndCancelsFree() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        UUID any = id(book(customer2, at("13:00"), List.of(haircut), UUID.randomUUID()));
        Object version = ((List<?>) get("/salon/staff", owner).body()).stream().filter(x -> raju.toString().equals(field(x, "id")))
                .map(x -> field(x, "version")).findFirst().orElseThrow();
        Reply renamed = patch("/salon/staff/" + raju, Map.of("version", version, "name", "Imran", "samePerson", false), owner);
        assertThat(renamed.status()).as(renamed.text()).isEqualTo(200);
        Object mine = get("/bookings/" + b, customer).body();
        assertThat(field(mine, "barberChanged")).isEqualTo(true);
        assertThat(field(field(mine, "requestedBarber"), "name")).isEqualTo("Raju");
        assertThat(field(field(mine, "requestedBarber"), "person")).isEqualTo(1);
        assertThat(field(field(mine, "barber"), "name")).isEqualTo("Imran");
        assertThat(field(field(mine, "barber"), "person")).isEqualTo(2);
        assertThat(field(mine, "womanNotTold")).isEqualTo(false);
        assertThat(jdbc.queryForList("SELECT body FROM notification_jobs WHERE ref_id = ? AND channel = 'PUSH' "
                + "AND type = 'BOOKING_YOUR_BARBER_CHANGED'", String.class, b)).singleElement().asString()
                .startsWith("You asked for Raju at ").contains("now with Imran. You can keep it");
        assertThat(jobs(any)).as("asked for nobody").doesNotContain("BOOKING_YOUR_BARBER_CHANGED:PENDING");
        // An app from before sends the id it knows as Raju
        Reply moved = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("14:00").toString(), "staffId", raju.toString()), customer);
        assertThat(field(moved.body(), "barberChanged")).as(moved.text()).isEqualTo(true);
        CLOCK.set(at("13:30"));
        assertThat(field(post("/bookings/" + b + "/cancel", Map.of(), customer).body(), "countedAsLate")).isEqualTo(false);
    }

    /** Siddharth's W2: Arjun left, the owner writes the next one's name on his profile, and an older partner app doesn't ask. */
    @Test
    void anOlderPartnerAppAndACustomerWhoAskedForAManByName() {
        assertThat(field(staffRow(raju), "askSamePerson")).isEqualTo(false);
        assertThat(patch("/salon/staff/" + raju, Map.of("version", field(staffRow(raju), "version"), "name", "Rajesh"), owner).status()).isEqualTo(200);
        assertThat(count("salon_staff_former")).as("nobody asked for him: a corrected name").isZero();
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(field(staffRow(raju), "askSamePerson")).isEqualTo(true);
        assertThat(field(staffRow(sunil), "askSamePerson")).isEqualTo(false);
        assertThat(patch("/salon/staff/" + raju, Map.of("version", field(staffRow(raju), "version"), "name", "RAJ ESH"), owner).status()).isEqualTo(200);
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(false);
        // Never guessed: he may only have corrected the name
        nothingSavedUntilHeSays(rename(raju, "Imran", null), raju, "RAJ ESH");
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(false);
        assertThat(jobs(b)).doesNotContain("BOOKING_YOUR_BARBER_CHANGED:PENDING");
        assertThat(rename(raju, "Imran", false).status()).isEqualTo(200);
        Object mine = get("/bookings/" + b, customer).body();
        assertThat(field(mine, "barberChanged")).isEqualTo(true);
        assertThat(field(field(mine, "barber"), "person")).isEqualTo(2);
        assertThat(field(field(mine, "requestedBarber"), "person")).isEqualTo(1);
        assertThat(jobs(b)).contains("BOOKING_YOUR_BARBER_CHANGED:PENDING");
        assertThat(jdbc.queryForList("SELECT detail FROM appointment_events WHERE event IN ('SAME_PERSON', 'ANOTHER_PERSON')", String.class))
                .as("no names where nothing wipes them").containsExactly(raju + ": 1 -> 2");
    }

    /** 409 SAME_PERSON_NEEDED, in words an older app can show, and the profile is as it was. */
    private void nothingSavedUntilHeSays(Reply r, UUID who, String name) {
        assertThat(r.status()).as(r.text()).isEqualTo(409);
        assertThat(field(r.body(), "code")).isEqualTo("SAME_PERSON_NEEDED");
        assertThat((String) field(r.body(), "message")).contains("Is this still the same person").contains("Update the app");
        assertThat(field(staffRow(who), "name")).isEqualTo(name);
        assertThat(count("salon_staff_former")).isZero();
    }

    /** Nikhil's A2: the screen was loaded before the booking, so it says there is nothing to ask. */
    @Test
    void aBookingByNameAfterTheScreenLoadedIsNeverGuessedAbout() {
        Object screen = staffRow(raju);
        assertThat(field(screen, "askSamePerson")).isEqualTo(false);
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        nothingSavedUntilHeSays(patch("/salon/staff/" + raju, Map.of("version", field(screen, "version"), "name", "Rajuu"), owner), raju, "Raju");
        assertThat(field(staffRow(raju), "askSamePerson")).isEqualTo(true);
        assertThat(rename(raju, "Rajuu", true).status()).isEqualTo(200);
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(false);
        assertThat(count("salon_staff_former")).isZero();
    }

    private Object staffRow(UUID who) {
        return ((List<?>) get("/salon/staff", owner).body()).stream().filter(x -> who.toString().equals(field(x, "id"))).findFirst().orElseThrow();
    }

    /** Siddharth's W1: given to Sunil and back, no question open; she taps Sunil and keeps her time. */
    @Test
    void aTapOnAPersonAtTheSameTimeChangesThePersonAndWhatChangesNothingSaysSo() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        String move = "/bookings/" + b + "/reschedule";
        give(b, sunil);
        give(b, raju);
        Reply old = post(move, Map.of("startAt", at("12:00").toString(), "staffId", sunil.toString()), customer);
        assertThat(field(old.body(), "unchanged")).as("without byName it may be an old request again").isEqualTo(true);
        assertThat(staffOf(b)).isEqualTo(raju);
        Map<String, Object> tap = Map.of("startAt", at("12:00").toString(), "staffId", sunil.toString(), "person", 1, "byName", true);
        Reply tapped = post(move, tap, customer);
        assertThat(staffOf(b)).as(tapped.text()).isEqualTo(sunil);
        assertThat(field(tapped.body(), "unchanged")).isEqualTo(false);
        assertThat(field(field(tapped.body(), "requestedBarber"), "name")).isEqualTo("Sunil");
        assertThat(field(post(move, tap, customer).body(), "unchanged")).as("the same again").isEqualTo(true);
        assertThat(field(get("/bookings/" + b, customer).body(), "unchanged")).isEqualTo(false);

        // "Anyone" at the same time ends the question, and it stays with whom it is
        give(b, raju);
        Map<String, Object> anyone = Map.of("startAt", at("12:00").toString(), "anyone", true);
        Reply said = post(move, anyone, customer);
        assertThat(field(said.body(), "barberChanged")).as(said.text()).isEqualTo(false);
        assertThat(field(said.body(), "requestedBarber")).isNull();
        assertThat(field(said.body(), "unchanged")).isEqualTo(false);
        assertThat(field(said.body(), "lateCancelFrom")).isEqualTo(at("11:00").toString());
        assertThat(staffOf(b)).isEqualTo(raju);
        assertThat(field(post(move, anyone, customer).body(), "unchanged")).isEqualTo(true);
    }

    @Test
    void anyoneOrTheirNameAtTheSameTimeEndsTheQuestionToo() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        String move = "/bookings/" + b + "/reschedule";
        give(b, sunil);
        assertThat(field(post(move, Map.of("startAt", at("12:00").toString(), "staffId", sunil.toString()), customer).body(), "barberChanged"))
                .isEqualTo(true);
        assertThat(field(post(move, Map.of("startAt", at("12:00").toString(), "staffId", sunil.toString(), "byName", true), customer).body(),
                "barberChanged")).isEqualTo(false);
        give(b, raju);
        give(b, sunil);
        Reply anyone = post(move, Map.of("startAt", at("13:00").toString(), "anyone", true), customer);
        assertThat(field(anyone.body(), "barberChanged")).as(anyone.text()).isEqualTo(false);
        assertThat(field(anyone.body(), "requestedBarber")).isNull();
    }

    /** Asked for Raju at 12:00, given to Sunil, and the customer said "Keep it". */
    private UUID keptWithSunil() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        give(b, sunil);
        Reply kept = post("/bookings/" + b + "/keep-barber", Map.of("barberId", sunil.toString()), customer);
        assertThat(kept.status()).as(kept.text()).isEqualTo(200);
        assertThat(field(kept.body(), "barberChanged")).isEqualTo(false);
        return b;
    }

    private void give(UUID booking, UUID staffId) {
        Reply r = post("/salon/appointments/" + booking + "/reassign", Map.of("staffId", staffId.toString()), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private void askedAgainAndACancelIsNotLate(UUID b) {
        assertThat(field(get("/bookings/" + b, customer).body(), "barberChanged")).isEqualTo(true);
        CLOCK.set(at("11:30"));
        Reply cancelled = post("/bookings/" + b + "/cancel", Map.of(), customer);
        assertThat(field(cancelled.body(), "countedAsLate")).as(cancelled.text()).isEqualTo(false);
        assertThat(count("customer_strikes")).isZero();
    }

    @Test
    void theBarberAskedForCanBeRemovedOnceTheBookingIsWithAnotherAndIsStillNamed() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(field(delete("/salon/staff/" + raju, owner).body(), "code")).isEqualTo("STAFF_HAS_BOOKINGS");
        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", sunil.toString()), owner).status())
                .isEqualTo(200);
        assertThat(delete("/salon/staff/" + raju, owner).status()).isEqualTo(204);
        Object mine = get("/bookings/" + b, customer).body();
        assertThat(field(field(mine, "requestedBarber"), "name")).isEqualTo("Raju");
        assertThat(field(mine, "barberChanged")).isEqualTo(true);
        assertThat(get("/salon/day?date=2026-11-10", owner).text()).contains("\"requestedStaffName\":\"Raju\"");
        // Gone: he can't be asked for any more, and a move lands with whoever is there
        assertThat(field(post("/bookings/" + b + "/reschedule", Map.of("startAt", at("13:00").toString(), "staffId",
                raju.toString()), customer).body(), "code")).isEqualTo("BARBER_NOT_AVAILABLE");
        assertThat(post("/bookings/" + b + "/reschedule", Map.of("startAt", at("13:00").toString()), customer).status())
                .isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(sunil);
    }

    @Test
    void twoMovesRacingForTheSameChosenBarberGiveHimToOne() throws Exception {
        UUID one = id(bookWith(customer, sunil, at("12:00"), List.of(haircut), UUID.randomUUID()));
        UUID two = id(bookWith(customer2, sunil, at("13:00"), List.of(haircut), UUID.randomUUID()));
        Map<String, Object> to = Map.of("startAt", at("16:00").toString(), "staffId", sunil.toString());
        List<Reply> replies = race(() -> post("/bookings/" + one + "/reschedule", to, customer),
                () -> post("/bookings/" + two + "/reschedule", to, customer2));
        assertThat(replies.stream().map(Reply::status).sorted().toList()).as(replies.toString())
                .containsExactly(200, 409);
        assertThat(staffOf(one)).isEqualTo(sunil);
        assertThat(staffOf(two)).isEqualTo(sunil);
        assertThat(count("appointments WHERE starts_at = '" + at("16:00") + "'")).isEqualTo(1);
    }

    @Test
    void theBarbersToChooseFromSayWhoIsFreeOnTheDayAskedAndABookingShowsTheSalonsPhoto() {
        String path = "/salons/" + salon + "/barbers?services=" + haircut;
        assertThat((List<?>) field(get(path, customer).body(), "barbers")).extracting(c -> field(c, "freeThatDay"))
                .containsOnlyNulls();
        assertThat(freeOn(path, "2026-11-10")).containsExactly("Raju:true", "Sunil:true");
        insertWalkIn(raju, "10:00", 660);   // the whole day
        assertThat(freeOn(path, "2026-11-10")).containsExactly("Raju:false", "Sunil:true");
        assertThat(freeOn(path, "2026-11-11")).containsExactly("Raju:true", "Sunil:true");
        assertThat(field(get(path + "&date=2027-11-11", customer).body(), "code")).isEqualTo("OUTSIDE_WINDOW");
        assertThat(get(path + "&date=soon", customer).status()).isEqualTo(400);

        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(field(get("/bookings/" + b, customer).body(), "salonPhotoUrl")).isNull();
        UUID photo = id(upload(owner, salon, "STAFF_PHOTO", 5));
        jdbc.update("UPDATE shops SET shop_photo_file_id = ? WHERE id = ?", photo, salon);
        assertThat((String) field(get("/bookings/" + b, customer).body(), "salonPhotoUrl")).startsWith("http");
    }

    private List<String> freeOn(String path, String date) {
        return ((List<?>) field(get(path + "&date=" + date, customer).body(), "barbers")).stream()
                .map(c -> field(c, "name") + ":" + field(c, "freeThatDay")).toList();
    }

    @Test
    void theServersOwnWordsSayStaffOrThePersonNotBarber() {
        linkBarber(raju, "9000000201");
        assertThat(jdbc.queryForList("SELECT DISTINCT body FROM notification_jobs WHERE user_id = ? "
                + "AND type = 'SHOP_INVITE_ACCEPTED'", String.class, owner))
                .anySatisfy(body -> assertThat(body).endsWith(" as staff."));
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        Reply unknown = post("/salon/appointments/" + b + "/reassign",
                Map.of("staffId", UUID.randomUUID().toString()), owner);
        assertThat(field(unknown.body(), "code")).as(unknown.text()).isEqualTo("STAFF_NOT_FOUND");
        assertThat(field(unknown.body(), "message")).isEqualTo("We couldn't find this person.");
        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", sunil.toString()), owner)
                .status()).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT DISTINCT title FROM notification_jobs WHERE ref_id = ? "
                + "AND type = 'BOOKING_YOUR_BARBER_CHANGED'", String.class, b))
                .containsExactly("Someone else will serve you");
    }

    @Test
    void whoeverItIsGivenToNextTheCustomerIsToldEachTimeWhomTheyAskedFor() {
        UUID imran = barber("Imran", List.of(haircut));
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        for (UUID to : List.of(sunil, imran, raju)) {
            CLOCK.advance(Duration.ofMinutes(5));
            Reply given = post("/salon/appointments/" + b + "/reassign", Map.of("staffId", to.toString()), owner);
            assertThat(given.status()).as(given.text()).isEqualTo(200);
        }
        assertThat(jdbc.queryForList("SELECT body FROM notification_jobs WHERE ref_id = ? AND channel = 'PUSH' "
                + "AND type = 'BOOKING_YOUR_BARBER_CHANGED' ORDER BY created_at", String.class, b)).hasSize(2)
                .allMatch(m -> m.startsWith("You asked for Raju at "))
                .satisfiesExactly(m -> assertThat(m).contains("now with Sunil"),
                        m -> assertThat(m).contains("now with Imran"));
        // Back with the one they asked for: the usual message
        assertThat(jobs(b)).contains("BOOKING_BARBER_CHANGED:PENDING");
    }

    @Test
    void theListsOfBarbersAreLimitedADay() {
        redis.opsForValue().set("rl:salon-barbers:" + customer, "200", Duration.ofHours(5));
        Reply over = get("/salons/" + salon + "/barbers?services=" + haircut, customer);
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(get("/salons/" + salon + "/barbers?services=" + haircut, customer2).status()).isEqualTo(200);
    }

    @Test
    void aBookingWithAnyBarberGivenAwayIsToldAsBeforeAndItsCancelStaysLate() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(requestedOf(b)).isNull();
        CLOCK.set(at("11:30"));
        UUID to = staffOf(b).equals(raju) ? sunil : raju;
        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", to.toString()), owner).status())
                .isEqualTo(200);
        assertThat(jobs(b)).contains("BOOKING_BARBER_CHANGED:PENDING").doesNotContain("BOOKING_YOUR_BARBER_CHANGED:PENDING");
        assertThat(field(post("/bookings/" + b + "/cancel", Map.of(), customer).body(), "countedAsLate"))
                .isEqualTo(true);
    }

    @Test
    void movingWithAChosenBarberKeepsToHimAndWithoutOneDropsTheRequestOnlyWhenItLandsElsewhere() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        book(customer2, at("13:00"), List.of(haircut, beard), UUID.randomUUID());   // Raju is busy at 13:00
        Reply taken = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("13:00").toString(), "staffId",
                raju.toString()), customer);
        assertThat(field(taken.body(), "code")).as(taken.text()).isEqualTo("SLOT_TAKEN");
        assertThat(field(field(taken.body(), "details"), "anyBarberFree")).isEqualTo(true);
        assertThat(staffOf(b)).isEqualTo(raju);

        // Any barber, landing with the same one: still his
        assertThat(post("/bookings/" + b + "/reschedule", Map.of("startAt", at("15:00").toString()), customer)
                .status()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(raju);
        assertThat(requestedOf(b)).isEqualTo(raju);
        // Any barber, landing with someone else: the time was chosen over him
        assertThat(post("/bookings/" + b + "/reschedule", Map.of("startAt", at("13:00").toString()), customer)
                .status()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(sunil);
        assertThat(requestedOf(b)).isNull();
        // The same time with another barber is a move too
        assertThat(post("/bookings/" + b + "/reschedule", Map.of("startAt", at("16:00").toString()), customer)
                .status()).isEqualTo(200);
        assertThat(post("/bookings/" + b + "/reschedule", Map.of("startAt", at("16:00").toString(), "staffId",
                raju.toString()), customer).status()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(raju);
        assertThat(requestedOf(b)).isEqualTo(raju);
    }

    @Test
    void bestAtTakesUpToThreeOfHisOwnActiveServicesAndLosesOneThatGoes() {
        UUID shave = id(post("/salon/services", service("Shave", 15, 7000), owner));
        UUID oil = id(post("/salon/services", service("Oil massage", 30, 20000), owner));
        assertThat(put("/salon/staff/" + raju + "/services", Map.of("version", rajuVersion(), "serviceIds",
                List.of(haircut, beard, shave, oil)), owner).status()).isEqualTo(200);
        Reply set = bestAt(raju, List.of(haircut, beard, shave), owner);
        assertThat((List<?>) field(set.body(), "bestAt")).as(set.text()).hasSize(3);

        assertThat(bestAt(raju, List.of(haircut, beard, shave, oil), owner).status()).isEqualTo(400);   // four
        assertThat(bestAt(raju, List.of(facial), owner).status()).isEqualTo(400);   // he doesn't do it
        assertThat(bestAt(raju, List.of(haircut), linkBarber(sunil, "9000000202")).text()).contains("OWNER_ONLY");
        assertThat(put("/salon/staff/" + raju + "/best-at", Map.of("version", 0, "serviceIds", List.of(haircut)),
                owner).text()).contains("STAFF_CHANGED");

        // Switched off: gone from his list, also once it is switched on again
        long version = ((Number) field(((List<?>) get("/salon/services", owner).body()).stream()
                .filter(x -> shave.toString().equals(field(x, "id"))).findFirst().orElseThrow(), "version"))
                .longValue();
        Reply off = patch("/salon/services/" + shave, Map.of("version", version, "active", false), owner);
        assertThat(off.status()).as(off.text()).isEqualTo(200);
        assertThat(bestAtOf(raju)).containsExactlyInAnyOrder(haircut, beard);
        assertThat(bestAt(raju, List.of(shave), owner).status()).isEqualTo(400);   // off
        patch("/salon/services/" + shave, Map.of("version", field(off.body(), "version"), "active", true), owner);
        assertThat(bestAtOf(raju)).containsExactlyInAnyOrder(haircut, beard);
        // Taken from him: gone; what he keeps stays
        assertThat(put("/salon/staff/" + raju + "/services", Map.of("version", rajuVersion(), "serviceIds",
                List.of(haircut, oil)), owner).status()).isEqualTo(200);
        assertThat(bestAtOf(raju)).containsExactly(haircut);
        assertThat(bestAt(raju, List.of(), owner).status()).isEqualTo(200);
        assertThat(bestAtOf(raju)).isEmpty();
    }

    private List<UUID> bestAtOf(UUID staffId) {
        return jdbc.queryForList("SELECT service_id FROM staff_services WHERE staff_id = ? AND best_at", UUID.class,
                staffId);
    }

    @Test
    void reschedulingToAnOverlappingTimeMovesTheSameRowAndTheReminder() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));
        Reply moved = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("12:15").toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(field(moved.body(), "startsAt")).isEqualTo(at("12:15").toString());
        assertThat(jdbc.queryForObject("SELECT staff_id FROM appointments WHERE id = ?", UUID.class, b))
                .isEqualTo(raju);
        assertThat(jobs(b)).containsExactlyInAnyOrder("BOOKING_CONFIRMED:CANCELLED", "BOOKING_REMINDER:CANCELLED",
                "BOOKING_RESCHEDULED:PENDING", "BOOKING_REMINDER:PENDING");
    }

    @Test
    void reschedulingMovesToAnotherBarberWhenTheFirstIsBusy() {
        UUID mine = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));   // Raju (added first)
        assertThat(staffOf(mine)).isEqualTo(raju);
        book(customer2, at("13:00"), List.of(haircut, beard), UUID.randomUUID());   // Raju busy at 13:00
        Reply moved = post("/bookings/" + mine + "/reschedule", Map.of("startAt", at("13:00").toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(staffOf(mine)).isEqualTo(sunil);
        // Now both barbers are busy at 13:00: a third customer can't get it
        UUID third = person("9000000103");
        assertThat(book(third, at("13:00"), List.of(haircut), UUID.randomUUID()).text()).contains("SLOT_TAKEN");
    }

    @Test
    void aBookingRacingAWalkInForTheSameBarberMovesOnToTheNextBarber() throws Exception {
        // A walk-in for Raju at 12:00 is being saved but not committed yet when the booking arrives
        try (Held walkIn = new Held(() -> insertWalkIn(raju, "12:00", 30))) {
            Future<Reply> booking = background(() -> book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
            waitUntilBlocked("insert into appointments");
            walkIn.commit();
            Reply r = booking.get(10, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.text()).isEqualTo(201);
            assertThat(staffOf(id(r))).isEqualTo(sunil);   // Raju was tried first, the database said busy
        }
    }

    @Test
    void reassigningOntoTimeTakenAtTheSameMomentIsRefused() throws Exception {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));   // Raju
        try (Held walkIn = new Held(() -> insertWalkIn(sunil, "12:00", 30))) {
            Future<Reply> reassign = background(() -> post("/salon/appointments/" + b + "/reassign",
                    Map.of("staffId", sunil.toString()), owner));
            waitUntilBlocked("update appointments");
            walkIn.commit();
            Reply r = reassign.get(10, TimeUnit.SECONDS);
            assertThat(field(r.body(), "code")).as(r.text()).isEqualTo("BARBER_BUSY");
            assertThat(staffOf(b)).isEqualTo(raju);
        }
    }

    @Test
    void aBookingMeetingABarberBeingSwitchedOffGoesToTheNextBarber() throws Exception {
        // A switch-off holds Raju's row locked (as PATCH active=false does) and isn't committed yet when the
        // booking arrives
        try (Held switchOff = new Held(() -> {
            jdbc.queryForList("SELECT id FROM salon_staff WHERE id = ? FOR UPDATE", raju);
            jdbc.update("UPDATE salon_staff SET active = false WHERE id = ?", raju);
        })) {
            Future<Reply> booking = background(() -> book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
            waitUntilBlocked("select active from salon_staff");
            switchOff.commit();
            Reply r = booking.get(10, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.text()).isEqualTo(201);
            assertThat(staffOf(id(r))).isEqualTo(sunil);   // never on the barber who was just switched off
        }
    }

    @Test
    void theSameKeyForADifferentBookingIsRefused() {
        UUID key = UUID.randomUUID();
        book(customer, at("12:00"), List.of(haircut), key);
        Reply other = book(customer, at("13:00"), List.of(haircut), key);
        assertThat(other.status()).isEqualTo(409);
        assertThat(field(other.body(), "code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(count("appointments")).isEqualTo(1);
    }

    @Test
    void noReminderForABookingMadeLessThan75MinutesAhead() {
        UUID soon = id(book(customer, at("11:15"), List.of(haircut), UUID.randomUUID()));
        assertThat(jobs(soon)).containsExactly("BOOKING_CONFIRMED:PENDING");
    }

    @Test
    void aCancelWithin10MinutesOfBookingIsNeverLateAndTheAppIsToldFromWhenACancelCounts() {
        Reply free = get("/salons/" + salon + "/availability?services=" + haircut + "&date=2026-11-10", customer);
        assertThat(field(free.body(), "freeCancelMinutes")).isEqualTo(10);
        Object first = ((List<?>) field(free.body(), "starts")).get(0);   // 10:30: 30 minutes' notice
        assertThat(Instant.parse((String) field(first, "lateCancelFrom")))
                .isEqualTo(Instant.parse((String) field(first, "startAt")).minus(Duration.ofHours(1)));

        // Booked at 10:00 for 10:45: under an hour away from the start, so the 10 free minutes decide
        UUID b = id(book(customer, at("10:45"), List.of(haircut), UUID.randomUUID()));
        assertThat(Instant.parse((String) field(get("/bookings/" + b, customer).body(), "lateCancelFrom")))
                .isEqualTo(at("10:10"));
        CLOCK.set(at("10:10"));   // exactly 10 minutes after booking: still free
        assertThat(field(post("/bookings/" + b + "/cancel", Map.of(), customer).body(), "countedAsLate"))
                .isEqualTo(false);
        assertThat(count("customer_strikes")).isZero();

        // Booked at 10:10, cancelled at 10:21 (24 minutes before the start): late
        UUID late = id(book(customer, at("10:45"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("10:21"));
        assertThat(field(post("/bookings/" + late + "/cancel", Map.of(), customer).body(), "countedAsLate"))
                .isEqualTo(true);
        assertThat(count("customer_strikes")).isEqualTo(1);

        // Booked well ahead: the hour before the start, as always
        UUID ahead = id(book(customer, at("18:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(Instant.parse((String) field(get("/bookings/" + ahead, customer).body(), "lateCancelFrom")))
                .isEqualTo(at("17:00"));
    }

    @Test
    void aBookingNumberAlreadyTakenIsReplacedByANewOneNotA500() {
        UUID first = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        String taken = jdbc.queryForObject("SELECT booking_no FROM appointments WHERE id = ?", String.class, first);
        NEXT_NUMBERS.addAll(List.of(taken, taken));   // the next booking draws it twice, then a free one
        Reply second = book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(second.status()).as(second.text()).isEqualTo(201);
        assertThat(field(second.body(), "bookingNo")).isNotEqualTo(taken);
        assertThat(NEXT_NUMBERS).isEmpty();
        UUID secondId = id(second);
        assertThat(count("appointments")).isEqualTo(2);
        assertThat(count("appointment_services WHERE appointment_id = '" + secondId + "'")).isEqualTo(1);
        assertThat(count("appointment_events WHERE appointment_id = '" + secondId + "'")).isEqualTo(1);
        assertThat(jobs(secondId)).contains("BOOKING_CONFIRMED:PENDING");

        // Taken every time (it never happens: 31^7 numbers): refused after five, nothing saved
        for (int i = 0; i < 5; i++) {
            NEXT_NUMBERS.add(taken);
        }
        Reply never = book(person("9000000103"), at("13:00"), List.of(haircut), UUID.randomUUID());
        assertThat(never.status()).isNotEqualTo(201);
        assertThat(NEXT_NUMBERS).isEmpty();
        assertThat(count("appointments")).isEqualTo(2);
    }

    @Test
    void cancellingExactlyOneHourBeforeIsNotLate() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("11:00"));
        assertThat(field(post("/bookings/" + b + "/cancel", Map.of(), customer).body(), "countedAsLate"))
                .isEqualTo(false);
        assertThat(count("customer_strikes")).isZero();
    }

    @Test
    void aBookingNobodyStartedMovesToPastOnceItsTimeIsOver() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:31"));
        assertThat((List<?>) get("/me/bookings", customer).body()).isEmpty();
        assertThat(get("/me/bookings?when=past", customer).text()).contains(b.toString());
        assertThat(start(b, Map.of("withoutCode", true), owner).text()).contains("WRONG_STATUS");   // too late
    }

    @Test
    void someoneElsesBookingIsNotFound() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(get("/bookings/" + b, customer2).status()).isEqualTo(404);
        assertThat(post("/bookings/" + b + "/cancel", Map.of(), customer2).status()).isEqualTo(404);
    }

    // ---------- start code, no-show, automatic end ----------

    @Test
    void startNeedsTheCustomersCodeAndLocksAfterFiveWrongTries() {
        Reply booked = book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID());
        UUID b = id(booked);
        String code = (String) field(booked.body(), "startCode");
        String wrong = code.equals("0000") ? "1111" : "0000";
        UUID other = id(book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID()));   // Sunil

        CLOCK.set(at("11:40"));
        assertThat(start(b, Map.of("code", code), owner).text()).contains("WRONG_STATUS");   // too early
        CLOCK.set(at("11:45"));
        Reply first = start(b, Map.of("code", wrong), owner);
        assertThat(first.status()).isEqualTo(400);
        assertThat(field(field(first.body(), "details"), "triesLeft")).isEqualTo(4);
        for (int i = 0; i < 3; i++) {
            start(b, Map.of("code", wrong), owner);
        }
        assertThat(start(b, Map.of("code", wrong), owner).status()).isEqualTo(429);
        assertThat(start(b, Map.of("code", code), owner).status()).isEqualTo(429);   // even the right one now

        Reply without = start(b, Map.of("withoutCode", true), owner);
        assertThat(without.status()).as(without.text()).isEqualTo(200);
        assertThat(field(without.body(), "status")).isEqualTo("IN_SERVICE");
        assertThat(field(without.body(), "startedWithCode")).isEqualTo(false);
        assertThat(jobs(b)).contains("BOOKING_REMINDER:CANCELLED");

        String otherCode = (String) field(get("/bookings/" + other, customer2).body(), "startCode");
        Reply ok = start(other, Map.of("code", otherCode), owner);
        assertThat(field(ok.body(), "startedWithCode")).isEqualTo(true);
    }

    @Test
    void noShowIsAllowedTenMinutesAfterTheStartAndFreesTheTime() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));
        CLOCK.set(at("12:09"));
        assertThat(post("/salon/appointments/" + b + "/no-show", Map.of(), owner).text()).contains("WRONG_STATUS");
        CLOCK.set(at("12:10"));
        Reply r = post("/salon/appointments/" + b + "/no-show", Map.of(), owner);
        assertThat(field(r.body(), "status")).as(r.text()).isEqualTo("NO_SHOW");
        assertThat(count("customer_strikes")).isEqualTo(1);
        // Raju is free again: a walk-in can start right now
        Reply walkIn = walkIn(owner, List.of(haircut, beard), raju, UUID.randomUUID());
        assertThat(walkIn.status()).as(walkIn.text()).isEqualTo(201);
    }

    @Test
    void appointmentsInServiceEndByThemselvesAndUnstartedOnesBecomeNoShowsAfter10Minutes() {
        UUID walk = id(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()));   // 10:00-10:30
        UUID b = id(book(customer, at("11:00"), List.of(haircut), UUID.randomUUID()));   // Raju
        UUID held = id(book(customer2, at("11:00"), List.of(haircut), UUID.randomUUID()));   // Sunil (Raju is taken)
        CLOCK.set(at("10:29"));
        assertThat(autoEnd.runOnce()).isZero();
        CLOCK.set(at("11:09"));
        assertThat(autoEnd.runOnce()).isEqualTo(1);   // the walk-in in service is done; the others are still held
        assertThat(status(walk)).isEqualTo("COMPLETED");
        assertThat(get("/salon/day", owner).text()).contains("\"notStarted\":true");
        CLOCK.set(at("11:10"));
        assertThat(start(b, Map.of("withoutCode", true), owner).text()).contains("WRONG_STATUS");   // held until 11:10
        assertThat(autoEnd.runOnce()).isEqualTo(2);
        assertThat(autoEnd.runOnce()).isZero();   // running again changes nothing
        assertThat(status(b)).isEqualTo("NO_SHOW");
        assertThat(status(held)).isEqualTo("NO_SHOW");
        assertThat(count("customer_strikes")).isEqualTo(2);
        assertThat(count("appointment_events WHERE event = 'NO_SHOW' AND detail = 'automatic' AND by_user IS NULL"))
                .isEqualTo(2);
        assertThat(jobs(b)).contains("BOOKING_NO_SHOW:PENDING");
        // The barbers are free again at once
        assertThat(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()).status()).isEqualTo(201);
    }

    @Test
    void walkInRetriesReturnTheSameWalkInAndADifferentOneWithTheSameKeyIsRefused() {
        UUID key = UUID.randomUUID();
        Reply first = walkIn(owner, List.of(haircut), raju, key);
        Reply again = walkIn(owner, List.of(haircut), raju, key);
        assertThat(field(again.body(), "id")).isEqualTo(field(first.body(), "id"));
        assertThat(field(walkIn(owner, List.of(haircut), sunil, key).body(), "code"))
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(count("appointments")).isEqualTo(1);
    }

    // ---------- walk-ins and who may add them ----------

    @Test
    void onlyTheOwnerAndPeopleHeGaveAccessToCanAddWalkIns() {
        UUID helper = person("9000000002");
        TestData.member(jdbc, salon, helper, "HELPER");
        Reply refused = walkIn(helper, List.of(haircut), sunil, UUID.randomUUID());
        assertThat(refused.status()).isEqualTo(403);
        assertThat(field(refused.body(), "code")).isEqualTo("WALK_INS_NOT_ALLOWED");

        // The day screen says so, the whole day and what changed since, at once when the owner changes it
        assertThat(field(get("/salon/day", owner).body(), "mayAddWalkIns")).isEqualTo(true);
        Object day = get("/salon/day", helper).body();
        assertThat(field(day, "mayAddWalkIns")).isEqualTo(false);
        String since = "/salon/day?since=" + field(day, "seq");
        assertThat(field(get(since, helper).body(), "mayAddWalkIns")).as("nothing changed").isEqualTo(false);

        Reply granted = put("/salon/members/" + helper + "/walk-in-access", Map.of("allowed", true), owner);
        assertThat(granted.status()).as(granted.text()).isEqualTo(200);
        assertThat(field(get(since, helper).body(), "mayAddWalkIns")).isEqualTo(true);
        assertThat(walkIn(helper, List.of(haircut), sunil, UUID.randomUUID()).status()).isEqualTo(201);
        assertThat(put("/salon/members/" + helper + "/walk-in-access", Map.of("allowed", true), helper).status())
                .isEqualTo(403);   // only the owner gives access

        put("/salon/members/" + helper + "/walk-in-access", Map.of("allowed", false), owner);
        assertThat(walkIn(helper, List.of(haircut), raju, UUID.randomUUID()).status()).isEqualTo(403);
    }

    @Test
    void walkInSuggestionsAndWalkInsOnlyStartNow() {
        walkIn(owner, List.of(haircut, beard), raju, UUID.randomUUID());   // Raju busy 10:00-10:45
        Reply options = get("/salon/walk-ins/options?services=" + haircut, owner);
        List<?> list = (List<?>) options.body();
        assertThat(field(list.get(0), "staffId")).isEqualTo(sunil.toString());   // free now first
        assertThat(field(list.get(0), "freeNow")).isEqualTo(true);
        assertThat(field(list.get(1), "freeNow")).isEqualTo(false);
        assertThat(field(list.get(1), "time")).isEqualTo("10:45");

        // Without a time a walk-in starts now (keeping a later time is SalonDayHelpIntegrationTest's): a field it
        // doesn't know is refused, and so is a barber who isn't free now
        Map<String, Object> later = new HashMap<>(Map.of("serviceIds", List.of(haircut), "staffId", sunil.toString(),
                "startsAt", at("12:00").toString()));
        assertThat(field(call(HttpMethod.POST, "/salon/walk-ins", later, owner, UUID.randomUUID()).body(), "code"))
                .isEqualTo("UNKNOWN_FIELD");
        Reply busy = walkIn(owner, List.of(beard), raju, UUID.randomUUID());
        assertThat(field(busy.body(), "code")).as(busy.text()).isEqualTo("BARBER_BUSY");
        assertThat(field(field(busy.body(), "details"), "freeAt")).isEqualTo(at("10:45").toString());
    }

    // ---------- barbers with their own sign-in ----------

    @Test
    void aBarberWithASignInSeesAndWorksOnlyHisOwnDay() {
        // Invited: nothing joins yet, no account is made, the profile shows the phone as invited
        Reply invited = put("/salon/staff/" + raju + "/login", Map.of("phone", "9000000201"), owner);
        assertThat(invited.status()).as(invited.text()).isEqualTo(200);
        assertThat(field(invited.body(), "loginPhone")).isNull();
        assertThat(field(invited.body(), "invitedPhone")).isEqualTo("9000000201");
        assertThat(count("users WHERE phone = '9000000201'")).isZero();
        // He signs in with that phone and accepts: now he is a BARBER of the salon, linked to the profile
        UUID rajuUser = acceptInvite("9000000201");
        assertThat(jdbc.queryForObject("SELECT role FROM shop_members WHERE user_id = ?", String.class, rajuUser))
                .isEqualTo("BARBER");
        Object profile = ((List<?>) get("/salon/staff", owner).body()).stream()
                .filter(x -> raju.toString().equals(field(x, "id"))).findFirst().orElseThrow();
        assertThat(field(profile, "loginPhone")).isEqualTo("9000000201");
        assertThat(field(profile, "invitedPhone")).isNull();

        UUID onSunil = id(book(customer, at("12:00"), List.of(haircut, facial).subList(0, 1),
                UUID.randomUUID()));   // Raju added first → Raju
        UUID onSunil2 = id(book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID()));   // then Sunil
        UUID sunilsBooking = staffOf(onSunil).equals(sunil) ? onSunil : onSunil2;
        UUID rajusBooking = sunilsBooking.equals(onSunil) ? onSunil2 : onSunil;

        Reply day = get("/salon/day?date=2026-11-10", rajuUser);
        assertThat((List<?>) field(day.body(), "barbers")).hasSize(1);
        assertThat(day.text()).contains(rajusBooking.toString()).doesNotContain(sunilsBooking.toString());
        CLOCK.set(at("11:50"));
        assertThat(start(sunilsBooking, Map.of("withoutCode", true), rajuUser).status()).isEqualTo(404);
        assertThat(start(rajusBooking, Map.of("withoutCode", true), rajuUser).status()).isEqualTo(403);
        // His own break yes; leave and walk-ins no
        assertThat(post("/salon/staff/" + raju + "/blocks", block("BREAK", "15:00", "15:30"), rajuUser).status())
                .isEqualTo(201);
        assertThat(field(post("/salon/staff/" + raju + "/blocks", block("LEAVE", "17:00", "21:00"), rajuUser)
                .body(), "code")).isEqualTo("OWNER_ONLY");
        assertThat(walkIn(rajuUser, List.of(haircut), raju, UUID.randomUUID()).status()).isEqualTo(403);

        // The same phone can't be a second barber here (the owner sees him in the salon anyway)
        Reply twice = put("/salon/staff/" + sunil + "/login", Map.of("phone", "9000000201"), owner);
        assertThat(field(twice.body(), "code")).isEqualTo("ALREADY_A_MEMBER");

        // Unlinked: membership gone, his old sign-in stops working at once
        String oldToken = token(rajuUser);
        assertThat(delete("/salon/staff/" + raju + "/login", owner).status()).isEqualTo(200);
        assertThat(count("shop_members WHERE user_id = '" + rajuUser + "'")).isZero();
        Integer oldTokenStatus = http.get().uri("/salon/day").headers(h -> h.setBearerAuth(oldToken))
                .exchange((rq, res) -> Integer.valueOf(res.getStatusCode().value()));
        assertThat(oldTokenStatus).isEqualTo(401);
    }

    private Reply rename(UUID who, String name, Boolean samePerson) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("version", field(staffRow(who), "version"), "name", name));
        if (samePerson != null) {
            body.put("samePerson", samePerson);
        }
        return patch("/salon/staff/" + who, body, owner);
    }

    private int with(String token, String path) {
        return http.get().uri(path).headers(h -> h.setBearerAuth(token)).exchange((rq, res) -> Integer.valueOf(res.getStatusCode().value()));
    }

    /** Padma: Priya left, the owner typed Kavitha and tapped "Somebody else". Priya could go on opening the salon's bookings. */
    @Test
    void whoeverHadTheProfileCantOpenTheSalonAnyMoreOnceItIsSomebodyElses() {
        for (boolean askedFor : new boolean[] {false, true}) {
            String phone = askedFor ? "9000000202" : "9000000201";
            UUID who = askedFor ? sunil : raju;
            String name = askedFor ? "Sunil" : "Raju";
            assertThat(field(staffRow(who), "askSamePerson")).as("nobody to ask about").isEqualTo(false);
            UUID login = linkBarber(who, phone);
            put("/salon/members/" + login + "/walk-in-access", Map.of("allowed", true), owner);
            if (askedFor) {
                id(bookWith(customer, who, at("12:00"), List.of(haircut), UUID.randomUUID()));
            }
            String token = token(login);
            assertThat(with(token, "/salon/day")).isEqualTo(200);
            // Nikhil's A1: the sign-in alone is reason enough to ask; without an answer nobody is signed out, and nobody forgotten
            assertThat(field(staffRow(who), "askSamePerson")).isEqualTo(true);
            Reply unsaid = rename(who, "Kavitha", null);
            assertThat(field(unsaid.body(), "code")).as(unsaid.text()).isEqualTo("SAME_PERSON_NEEDED");
            assertThat(field(staffRow(who), "name")).isEqualTo(name);
            assertThat(field(staffRow(who), "loginPhone")).isEqualTo(phone);
            assertThat(with(token, "/salon/day")).isEqualTo(200);
            // Only capitals: nothing is asked
            assertThat(rename(who, name.toUpperCase(java.util.Locale.ROOT), null).status()).isEqualTo(200);
            // A corrected name leaves the sign-in alone
            Object corrected = rename(who, askedFor ? "Priyanka" : "Priya", true).body();
            assertThat(field(corrected, "loginPhone")).isEqualTo(phone);
            assertThat(field(corrected, "askSamePerson")).isEqualTo(true);
            assertThat(with(token, "/salon/day")).isEqualTo(200);

            Reply next = rename(who, askedFor ? "Kavitha" : "Imran", false);
            assertThat(next.status()).as(next.text()).isEqualTo(200);
            assertThat(field(next.body(), "loginPhone")).isNull();
            assertThat(field(next.body(), "invitedPhone")).isNull();
            assertThat(count("shop_members WHERE user_id = '" + login + "'")).isZero();
            assertThat(count("walk_in_access WHERE user_id = '" + login + "'")).isZero();
            assertThat(count("salon_message_purges WHERE user_id = '" + login + "'")).as("his salon messages go").isEqualTo(1);
            assertThat(with(token, "/salon/day")).as("signed out at once").isEqualTo(401);
            assertThat(get("/salon/day", login).status()).as("signed in again: not of this salon").isIn(403, 404);
            // The new one gets an invitation of their own
            UUID theirs = linkBarber(who, "900000030" + (askedFor ? 2 : 1));
            assertThat(get("/salon/day", theirs).status()).isEqualTo(200);
        }
    }

    @Test
    void aWaitingInvitationOfTheOneBeforeCantBeAcceptedAnyMore() {
        assertThat(field(staffRow(raju), "askSamePerson")).isEqualTo(false);
        Reply invited = put("/salon/staff/" + raju + "/login", Map.of("phone", "9000000201"), owner);
        assertThat(field(invited.body(), "askSamePerson")).as(invited.text()).isEqualTo(true);
        assertThat(field(staffRow(raju), "askSamePerson")).isEqualTo(true);
        nothingSavedUntilHeSays(rename(raju, "Imran", null), raju, "Raju");
        assertThat(field(staffRow(raju), "invitedPhone")).isEqualTo("9000000201");
        assertThat(field(rename(raju, "Rajesh", true).body(), "invitedPhone")).as("a corrected name").isEqualTo("9000000201");
        assertThat(field(rename(raju, "Imran", false).body(), "invitedPhone")).isNull();
        assertThat(count("shop_invites WHERE status = 'PENDING'")).isZero();
        assertThat(field(staffRow(raju), "askSamePerson")).isEqualTo(false);
    }

    /** Two servers: the invited one accepts at the very moment the profile gets another name, with an answer and without. */
    @Test
    void anInvitationAcceptedAtTheMomentOfTheNewNameNeverOpensTheSalonUnderIt() throws Exception {
        for (int i = 1; i <= 6; i++) {
            boolean said = i % 2 == 1;
            String phone = "900000050" + i;
            UUID invited = person(phone);
            assertThat(put("/salon/staff/" + raju + "/login", Map.of("phone", phone), owner).status()).isEqualTo(200);
            UUID invite = jdbc.queryForObject("SELECT id FROM shop_invites WHERE to_phone = ? AND status = 'PENDING'", UUID.class, phone);
            Object before = staffRow(raju);
            String name = "Person " + (char) ('A' + i);
            Map<String, Object> body = new java.util.HashMap<>(Map.of("version", field(before, "version"), "name", name));
            if (said) {
                body.put("samePerson", false);
            }
            List<Reply> both = race(() -> patch("/salon/staff/" + raju, body, owner),
                    () -> post("/me/invites/" + invite + "/accept", Map.of(), invited));
            boolean renamed = both.get(0).status() == 200;
            boolean joined = both.get(1).status() == 200;
            assertThat(renamed && (joined || !said)).as(both.toString()).isFalse();
            if (!renamed) {
                assertThat(field(both.get(0).body(), "code")).as(both.toString()).isIn("STAFF_CHANGED", "SAME_PERSON_NEEDED", "TRY_AGAIN");
            }
            assertThat(field(staffRow(raju), "name")).isEqualTo(renamed ? name : field(before, "name"));
            assertThat(field(staffRow(raju), "loginPhone")).isEqualTo(joined ? phone : null);
            assertThat(count("shop_members WHERE user_id = '" + invited + "'")).isEqualTo(joined ? 1 : 0);
            assertThat(delete("/salon/staff/" + raju + "/login", owner).status()).isEqualTo(200);
        }
    }

    /** His own profile given to somebody else: he stays the owner, signed in. */
    @Test
    void theOwnerNeverLocksHimselfOut() {
        Reply me = post("/salon/staff/me", null, owner);
        assertThat(me.status()).as(me.text()).isBetween(200, 201);
        UUID mine = id(me);
        String token = token(owner);
        // His own sign-in is no reason to ask; a customer who chose him is
        assertThat(field(me.body(), "askSamePerson")).isEqualTo(false);
        assertThat(field(staffRow(mine), "askSamePerson")).isEqualTo(false);
        Reply corrected = rename(mine, "Sharma ji", null);
        assertThat(corrected.status()).as(corrected.text()).isEqualTo(200);
        assertThat(field(corrected.body(), "loginPhone")).isNotNull();
        assertThat(field(rename(mine, "Imran", false).body(), "loginPhone")).isNull();
        assertThat(with(token, "/salon/day")).as("the same session").isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT role FROM shop_members WHERE user_id = ?", String.class, owner)).isEqualTo("OWNER");
        assertThat(count("salon_message_purges WHERE user_id = '" + owner + "'")).isZero();
        linkBarber(mine, "9000000201");
        assertThat(post("/salon/staff/me", null, owner).status()).as("and can have a profile of his own again").isBetween(200, 201);
    }

    /**
     * Two servers: he leaves by himself at the very moment the profile becomes somebody else's. Both wait for the salon's calendar, in each
     * order; when the new name is first, it alone ends his sign-in.
     */
    @Test
    void leavingAndTheNewPersonAtTheSameMomentLeaveNobodySignedIn() throws Exception {
        for (int i = 1; i <= 4; i++) {
            UUID login = linkBarber(raju, "900000040" + i);
            String name = "Person " + (char) ('A' + i);
            java.util.function.Supplier<Reply> newName = () -> rename(raju, name, false);
            java.util.function.Supplier<Reply> leaving = () -> post("/shops/me/leave", Map.of(), login);
            if (i % 2 == 1) {
                List<Reply> both = oneAfterTheOther(newName, leaving);
                assertThat(both.get(0).status()).as(both.toString()).isEqualTo(200);
                assertThat(field(both.get(0).body(), "loginPhone")).as("ended by the new name, before he left").isNull();
                assertThat(both.get(1).status()).as(both.toString()).isLessThan(500);
            } else {
                List<Reply> both = oneAfterTheOther(leaving, newName);
                assertThat(both.get(0).status()).as(both.toString()).isBetween(200, 204);
                assertThat(field(both.get(1).body(), "code")).as(both.toString()).isEqualTo("STAFF_CHANGED");
                assertThat(rename(raju, name, false).status()).isEqualTo(200);
            }
            assertThat(count("shop_members WHERE user_id = '" + login + "'")).isZero();
            assertThat(count("salon_staff WHERE user_id = '" + login + "'")).isZero();
        }
    }

    /** Nikhil's A3: the owner's change waits while the new owner accepts. He isn't the owner any more when its turn comes. */
    @Test
    void whoeverHasJustHandedTheSalonOverCantGiveTheNewOwnersProfileAway() throws Exception {
        handedOverBefore(() -> rename(raju, "Imran", false));
    }

    @Test
    void whoeverHasJustHandedTheSalonOverCantRemoveTheNewOwner() throws Exception {
        handedOverBefore(() -> delete("/salon/staff/" + raju, owner));
    }

    private void handedOverBefore(java.util.function.Supplier<Reply> change) throws Exception {
        UUID next = person("9000000201");
        assertThat(linkBarber(raju, "9000000201")).isEqualTo(next);
        Reply asked = post("/shops/me/handover", Map.of("phone", "9000000201", "version", field(get("/shops/me", owner).body(), "version")), owner);
        assertThat(asked.status()).as(asked.text()).isBetween(200, 202);
        Object request = field(((List<?>) get("/me/handover", next).body()).get(0), "id");
        List<Reply> both = oneAfterTheOther(() -> post("/me/handover/" + request + "/accept", null, next), change);
        assertThat(both.get(0).status()).as(both.toString()).isEqualTo(200);
        assertThat(both.get(1).status()).as(both.toString()).isEqualTo(404);
        assertThat(field(both.get(1).body(), "code")).isEqualTo("NO_SHOP");
        assertThat(count("shop_members WHERE user_id = '" + next + "' AND role = 'OWNER'")).isEqualTo(1);
        assertThat(count("salon_staff WHERE id = '" + raju + "' AND name = 'Raju' AND active AND user_id = '" + next + "'")).isEqualTo(1);
        assertThat(((List<?>) get("/salon/staff", next).body())).as("the new owner sees his own profile").hasSize(2);
    }

    /** Both arrive while the salon's calendar is locked, the first one first; it is let go when both wait, and they go in that order. */
    private List<Reply> oneAfterTheOther(java.util.function.Supplier<Reply> first, java.util.function.Supplier<Reply> second) throws Exception {
        try (Held calendar = new Held(() -> jdbc.queryForList("SELECT pg_advisory_xact_lock(7102, hashtext(?))::text", salon.toString()))) {
            Future<Reply> a = background(first::get);
            waitForTheCalendar(1);
            Future<Reply> b = background(second::get);
            waitForTheCalendar(2);
            calendar.commit();
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    private void waitForTheCalendar(int waiting) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (count("pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE 'SELECT pg_advisory_xact_lock(7102%'") >= waiting) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Fewer than " + waiting + " wait for the calendar");
    }

    @Test
    void aBarberWithWalkInAccessSeesEveryBarberAndStartsHisOwnBookingWithTheCode() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", true), owner);
        assertThat((List<?>) field(get("/salon/day?date=2026-11-10", rajuUser).body(), "barbers")).hasSize(2);
        assertThat(walkIn(rajuUser, List.of(haircut), sunil, UUID.randomUUID()).status()).isEqualTo(201);
        // Other members don't see barbers' sign-in phones
        assertThat(get("/salon/staff", rajuUser).text()).doesNotContain("9000000201");
        assertThat(get("/salon/staff", owner).text()).contains("9000000201");

        Reply booked = book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID());   // Raju
        CLOCK.set(at("11:50"));
        Reply started = start(id(booked), Map.of("code", field(booked.body(), "startCode")), rajuUser);
        assertThat(field(started.body(), "status")).as(started.text()).isEqualTo("IN_SERVICE");
    }

    @Test
    void aBarberCantUseTheShopsFiles() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        UUID bill = id(upload(owner, salon, "BILL", 7));
        Integer status = http.get().uri("/files/" + bill + "/link")
                .headers(h -> h.setBearerAuth(jwt.issue(new AuthPrincipal(rajuUser, salon, "BARBER", false),
                        sessions.currentGeneration(rajuUser)).token()))
                .exchange((rq, res) -> Integer.valueOf(res.getStatusCode().value()));
        assertThat(status).isEqualTo(403);
    }

    @Test
    void aBarberWithUpcomingBookingsCantBeSwitchedOff() {
        book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID());   // Raju
        long version = ((Number) field(((List<?>) get("/salon/staff", owner).body()).get(0), "version")).longValue();
        Reply r = patch("/salon/staff/" + raju, Map.of("version", version, "active", false), owner);
        assertThat(field(r.body(), "code")).as(r.text()).isEqualTo("STAFF_HAS_BOOKINGS");
    }

    @Test
    void aBarberSwitchedBackOnGetsTheClosedDayAndHisOldBreakThatDayGoes() {
        Reply brk = post("/salon/staff/" + raju + "/blocks", Map.of("type", "BREAK",
                "startAt", at("13:00").plus(Duration.ofDays(2)).toString(),
                "endAt", at("14:00").plus(Duration.ofDays(2)).toString()), owner);
        assertThat(brk.status()).as(brk.text()).isEqualTo(201);
        long version = rajuVersion();
        assertThat(patch("/salon/staff/" + raju, Map.of("version", version, "active", false), owner).status())
                .isEqualTo(200);
        post("/salon/closures", Map.of("date", "2026-11-12"), owner);   // only Sunil is active now
        Reply on = patch("/salon/staff/" + raju, Map.of("version", rajuVersion(), "active", true), owner);
        assertThat(on.status()).as(on.text()).isEqualTo(200);
        assertThat(count("appointments WHERE staff_id = '" + raju + "' AND block_type = 'CLOSED' "
                + "AND status = 'BLOCKED'")).isEqualTo(1);
        assertThat(status(id(brk))).isEqualTo("REMOVED");
        assertThat(slots(haircut.toString(), "2026-11-12")).isEmpty();
    }

    @Test
    void aLeaveReachingOutsideAClosedDayStopsTheBarberBeingSwitchedBackOnUntilItIsShortened() {
        Instant day12 = at("00:00").plus(Duration.ofDays(2));
        Reply leave = post("/salon/staff/" + raju + "/blocks", Map.of("type", "LEAVE",
                "startAt", day12.minus(Duration.ofDays(1)).toString(),
                "endAt", day12.plus(Duration.ofDays(2)).toString()), owner);   // 11 to 13 Nov
        assertThat(leave.status()).as(leave.text()).isEqualTo(201);
        patch("/salon/staff/" + raju, Map.of("version", rajuVersion(), "active", false), owner);
        post("/salon/closures", Map.of("date", "2026-11-12"), owner);   // only Sunil is active now
        Reply refused = patch("/salon/staff/" + raju, Map.of("version", rajuVersion(), "active", true), owner);
        assertThat(field(refused.body(), "code")).as(refused.text()).isEqualTo("BLOCK_CONFLICTS");
        assertThat(status(id(leave))).isEqualTo("BLOCKED");   // nothing of his leave removed

        // The owner removes the leave; now Raju comes back and the closed day is closed for him too
        assertThat(delete("/salon/staff/" + raju + "/blocks/" + id(leave), owner).status()).isEqualTo(204);
        Reply on = patch("/salon/staff/" + raju, Map.of("version", rajuVersion(), "active", true), owner);
        assertThat(on.status()).as(on.text()).isEqualTo(200);
        assertThat(count("appointments WHERE staff_id = '" + raju + "' AND block_type = 'CLOSED' "
                + "AND status = 'BLOCKED'")).isEqualTo(1);
        assertThat(slots(haircut.toString(), "2026-11-12")).isEmpty();
    }

    @Test
    void aBarberAddedAfterADayWasClosedIsClosedThatDayToo() {
        post("/salon/closures", Map.of("date", "2026-11-12"), owner);
        UUID amit = barber("Amit", List.of(haircut));
        assertThat(count("appointments WHERE staff_id = '" + amit + "' AND block_type = 'CLOSED'")).isEqualTo(1);
        assertThat(slots(haircut.toString(), "2026-11-12")).isEmpty();
    }

    // ---------- breaks, leave, closed days, reassign, salon cancel ----------

    @Test
    void aBlockOverABookingIsRefusedUntilTheBookingIsMoved() {
        UUID b = id(book(customer, at("15:00"), List.of(haircut, beard), UUID.randomUUID()));   // Raju
        Reply conflicts = get("/salon/staff/" + raju + "/blocks/conflicts?from=" + at("14:30") + "&to="
                + at("16:00"), owner);
        assertThat((List<?>) conflicts.body()).hasSize(1);
        Reply refused = post("/salon/staff/" + raju + "/blocks", block("BREAK", "14:30", "16:00"), owner);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(field(refused.body(), "code")).isEqualTo("BLOCK_CONFLICTS");
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();

        // Sunil doesn't do beard: can't take it
        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", sunil.toString()), owner)
                .status()).isEqualTo(400);
        Reply cancelled = post("/salon/appointments/" + b + "/cancel", Map.of("reason", "Raju is unwell"), owner);
        assertThat(field(cancelled.body(), "status")).isEqualTo("CANCELLED_BY_SALON");
        assertThat(jobs(b)).contains("BOOKING_REMINDER:CANCELLED", "BOOKING_CANCELLED_BY_SALON:PENDING");
        assertThat(count("customer_strikes")).isZero();

        Reply saved = post("/salon/staff/" + raju + "/blocks", block("BREAK", "14:30", "16:00"), owner);
        assertThat(saved.status()).as(saved.text()).isEqualTo(201);
        assertThat(times(haircut + "," + beard)).doesNotContain("14:30", "15:00").contains("16:00");
        assertThat(delete("/salon/staff/" + raju + "/blocks/" + id(saved), owner).status()).isEqualTo(204);
        assertThat(times(haircut + "," + beard)).contains("15:00");
    }

    @Test
    void reassignMovesABookingToAnotherFreeBarber() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        UUID other = staffOf(b).equals(raju) ? sunil : raju;
        Reply moved = post("/salon/appointments/" + b + "/reassign", Map.of("staffId", other.toString()), owner);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(staffOf(b)).isEqualTo(other);
        // The first barber now has another booking at 12:00: moving it back on top of that is refused
        book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID());
        Reply busy = post("/salon/appointments/" + b + "/reassign",
                Map.of("staffId", (staffOf(b).equals(raju) ? sunil : raju).toString()), owner);
        assertThat(field(busy.body(), "code")).isEqualTo("BARBER_BUSY");
    }

    @Test
    void aClosedDayIsAllOrNothingAndRemovesEveryOnlineSlot() {
        book(customer, at("12:00").plus(Duration.ofDays(1)), List.of(haircut), UUID.randomUUID());
        Reply refused = post("/salon/closures", Map.of("date", "2026-11-11"), owner);
        assertThat(field(refused.body(), "code")).isEqualTo("BLOCK_CONFLICTS");
        assertThat(count("appointments WHERE kind = 'BLOCK'")).isZero();

        Reply closed = post("/salon/closures", Map.of("date", "2026-11-12"), owner);
        assertThat(closed.status()).as(closed.text()).isEqualTo(201);
        assertThat(field(closed.body(), "barbers")).isEqualTo(2);
        assertThat(slots(haircut.toString(), "2026-11-12")).isEmpty();
        assertThat(post("/salon/closures", Map.of("date", "2026-11-12"), customer).status()).isEqualTo(404);
        assertThat(delete("/salon/closures/" + field(closed.body(), "closureId"), owner).status()).isEqualTo(204);
        assertThat(slots(haircut.toString(), "2026-11-12")).isNotEmpty();
    }

    @Test
    void aSalonsNumberFindsItsIdForTheCustomerApp() {
        long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        Reply found = get("/salons/by-code/" + code, customer);
        assertThat(found.status()).as(found.text()).isEqualTo(200);
        assertThat(found.body()).isEqualTo(Map.of("id", salon.toString()));
        assertThat(get("/salons/by-code/" + code, null).status()).as("sign-in needed").isEqualTo(401);
        // Not a number we hand out: 400 (code)
        for (String bad : List.of("1000", "0", "abc", "12a4", "-1001", "1001.0", "1234567890123")) {
            Reply r = get("/salons/by-code/" + bad, customer);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(field(r.body(), "code")).as(bad).isEqualTo("VALIDATION_FAILED");
            assertThat(((Map<?, ?>) field(r.body(), "details")).containsKey("code")).as(bad).isTrue();
        }
        assertThat(get("/salons/by-code/123456789012", customer).status()).as("12 digits: unknown").isEqualTo(404);
        // Unknown, not a salon, not approved: 404 SALON_NOT_FOUND
        Reply unknown = get("/salons/by-code/" + (code + 500), customer);
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(field(unknown.body(), "code")).isEqualTo("SALON_NOT_FOUND");
        UUID kirana = UUID.randomUUID();
        TestData.shop(jdbc, kirana, person("9000000202"));
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", kirana);
        long kiranaCode = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, kirana);
        assertThat(field(get("/salons/by-code/" + kiranaCode, customer).body(), "code")).isEqualTo("SALON_NOT_FOUND");
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(field(get("/salons/by-code/" + code, customer).body(), "code")).isEqualTo("SALON_NOT_FOUND");
    }

    @Test
    void aSalonsLinkCodeFindsItsIdWithTheSameAnswersAsItsNumber() {
        jdbc.update("UPDATE shops SET link_code = '87v5vig' WHERE id = ?", salon);
        for (String code : List.of("87v5vig", "87V5VIG")) {
            Reply found = get("/salons/by-code/" + code, customer);
            assertThat(found.status()).as(found.text()).isEqualTo(200);
            assertThat(found.body()).isEqualTo(Map.of("id", salon.toString()));
        }
        assertThat(get("/salons/by-code/87v5vig", null).status()).as("sign-in needed").isEqualTo(401);
        // Too short, too long, a letter or digit no code has
        for (String bad : List.of("87v5vi", "87v5vigg", "87v5vil", "87v5vi0", "87v5vi1", "87o5vig", "87v5-ig")) {
            Reply r = get("/salons/by-code/" + bad, customer);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(field(r.body(), "code")).as(bad).isEqualTo("VALIDATION_FAILED");
        }
        // Digits alone are a number, also when some salon's code looks like that
        jdbc.update("UPDATE shops SET link_code = '2345678' WHERE id = ?", salon);
        Reply unknown = get("/salons/by-code/2345678", customer);
        assertThat(unknown.status()).isEqualTo(404);
        jdbc.update("UPDATE shops SET link_code = '87v5vig' WHERE id = ?", salon);
        // Unknown, not a salon, not live: one and the same answer, as for a number
        UUID kirana = UUID.randomUUID();
        TestData.shop(jdbc, kirana, person("9000000202"));
        jdbc.update("UPDATE shops SET status = 'APPROVED', link_code = 'k7m2q9x' WHERE id = ?", kirana);
        List<Reply> none = new ArrayList<>(List.of(get("/salons/by-code/zzzzzzz", customer), get("/salons/by-code/k7m2q9x", customer)));
        for (String status : List.of("DRAFT", "PENDING_VISIT", "SUSPENDED", "CLOSED")) {
            jdbc.update("UPDATE shops SET status = ? WHERE id = ?", status, salon);
            none.add(get("/salons/by-code/87v5vig", customer));
        }
        for (Reply r : none) {
            assertThat(r.status()).as(r.text()).isEqualTo(404);
            assertThat(field(r.body(), "code")).isEqualTo("SALON_NOT_FOUND");
            assertThat(field(r.body(), "message")).isEqualTo(field(unknown.body(), "message"));
        }
    }

    @Test
    void aSalonsNumberCountsAsASalonRead() {
        long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        jdbc.update("UPDATE shops SET link_code = '87v5vig' WHERE id = ?", salon);
        for (int i = 0; i < 60; i++) {
            assertThat(get(i % 3 == 0 ? "/salons/by-code/" + code : i % 3 == 1 ? "/salons/by-code/87v5vig" : "/salons/" + salon,
                    customer).status())
                    .as("read " + (i + 1)).isEqualTo(200);
        }
        Reply over = get("/salons/by-code/" + code, customer);
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(get("/salons/by-code/87v5vig", customer).status()).isEqualTo(429);
        assertThat(get("/salons/by-code/zzzzzzz", customer).status()).as("nor guess on").isEqualTo(429);
        // A wrong number is refused before it counts
        assertThat(get("/salons/by-code/12", customer2).status()).isEqualTo(400);
    }

    @Test
    void whilePaymentsArentSetUpALapsedSalonIsStillFoundAndBooked() {
        // No Razorpay settings here (PaymentsReady false): its subscription lapsed a day ago, yet nothing is hidden,
        // as it couldn't have paid (with payments set up: SubscriptionIntegrationTest's aLapsedSalonIsHidden...)
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?)", salon, java.sql.Timestamp.from(CLOCK.instant().minus(Duration.ofDays(10))),
                java.sql.Timestamp.from(CLOCK.instant().minus(Duration.ofDays(1))),
                java.sql.Timestamp.from(CLOCK.instant()), java.sql.Timestamp.from(CLOCK.instant()));
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).hasSize(1);
        Reply booked = book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
    }

    @Test
    void pausingHidesTheSalonAndStopsBookingsUntilResumed() {
        assertThat(post("/salon/pause", Map.of(), owner).status()).isEqualTo(200);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).isEmpty();
        assertThat(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()).text())
                .contains("SALON_NOT_BOOKABLE");
        CLOCK.set(at("23:59").plus(Duration.ofMinutes(1)));   // midnight: the pause ran out by itself
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).hasSize(1);
        post("/salon/pause", Map.of(), owner);
        post("/salon/resume", Map.of(), owner);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).hasSize(1);
    }

    @Test
    void appointmentsOfAnotherSalonAreNotFound() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        UUID otherOwner = person("9000000009");
        TestData.salon(jdbc, UUID.randomUUID(), otherOwner);
        CLOCK.set(at("12:20"));
        assertThat(post("/salon/appointments/" + b + "/no-show", Map.of(), otherOwner).status()).isEqualTo(404);
        assertThat(status(b)).isEqualTo("CONFIRMED");
    }

    // ---------- shops waiting for approval ----------

    @Test
    void registrationNeedsBothPhotosThenTheFieldTeamApprovesAfterTheVisit() {
        UUID newOwner = person("9000000010");
        UUID newSalon = UUID.randomUUID();
        TestData.salon(jdbc, newSalon, newOwner);
        assertThat(get("/salons/" + newSalon, customer).status()).isEqualTo(404);   // not approved: invisible

        Reply early = post("/shops/me/submit", Map.of("version", 0), newOwner);
        assertThat(field(early.body(), "code")).as(early.text()).isEqualTo("PHOTOS_REQUIRED");
        UUID ownerPhoto = id(upload(newOwner, newSalon, "OWNER_PHOTO", 1));
        UUID shopPhoto = id(upload(newOwner, newSalon, "SHOP_PHOTO", 2));
        // A photo uploaded for something else doesn't count
        UUID bill = id(upload(newOwner, newSalon, "BILL", 3));
        assertThat(put("/shops/me/photos", Map.of("version", 0, "ownerPhotoFileId", bill.toString()), newOwner)
                .status()).isEqualTo(400);
        Reply photos = put("/shops/me/photos", Map.of("version", 0, "ownerPhotoFileId", ownerPhoto.toString(),
                "shopPhotoFileId", shopPhoto.toString()), newOwner);
        assertThat(photos.status()).as(photos.text()).isEqualTo(200);
        // An attached photo can't be deleted
        assertThat(delete("/files/" + ownerPhoto, newOwner, newSalon).status()).isEqualTo(409);
        // Nor submitted without the salon video (its upload is tested in SalonVideoIntegrationTest)
        Reply noVideo = post("/shops/me/submit", Map.of("version", field(photos.body(), "version")), newOwner);
        assertThat(field(noVideo.body(), "code")).as(noVideo.text()).isEqualTo("PHOTOS_REQUIRED");
        UUID video = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, "
                + "created_at) VALUES (?, ?, 'SHOP_VIDEO', ?, 'video/mp4', 10, ?, ?, now())", video, newSalon,
                "test/" + video + ".mp4", video.toString().replace("-", "") + "0".repeat(32), newOwner);
        Reply withVideo = put("/shops/me/video", Map.of("version", field(photos.body(), "version"),
                "fileId", video.toString()), newOwner);
        assertThat(withVideo.status()).as(withVideo.text()).isEqualTo(200);

        UUID admin = person("9000000099");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        assertThat(approve(newSalon, admin).status()).isEqualTo(409);   // DRAFT
        TestData.setUpForVisit(jdbc, newSalon, newOwner);   // document, services, hours (SalonRegistrationIntegrationTest)
        Reply submitted = post("/shops/me/submit", Map.of("version", field(withVideo.body(), "version")), newOwner);
        assertThat(field(submitted.body(), "status")).as(submitted.text()).isEqualTo("PENDING_VISIT");

        assertThat(get("/admin/shops", customer).status()).isEqualTo(403);   // not the field team
        List<?> waiting = (List<?>) get("/admin/shops?type=SALON&group=FIRST_VISIT", admin).body();
        assertThat(waiting).hasSize(1);
        assertThat((String) field(waiting.get(0), "ownerPhotoUrl")).isNotBlank();
        assertThat((String) field(waiting.get(0), "shopPhotoUrl")).isNotBlank();
        // The owner changes the shop photo after the field team loaded the list: approving the old version fails
        long checked = ((Number) field(waiting.get(0), "version")).longValue();
        UUID otherPhoto = id(upload(newOwner, newSalon, "SHOP_PHOTO", 9));
        put("/shops/me/photos", Map.of("version", checked, "shopPhotoFileId", otherPhoto.toString()), newOwner);
        Reply stale = post("/admin/shops/" + newSalon + "/approve", Map.of("version", checked), admin);
        assertThat(field(stale.body(), "code")).as(stale.text()).isEqualTo("SHOP_CHANGED");
        assertThat(approve(newSalon, admin).status()).isEqualTo(200);
        assertThat(approve(newSalon, admin).status()).isEqualTo(409);
        Reply page = get("/salons/" + newSalon, customer);
        assertThat(page.status()).isEqualTo(200);
        assertThat((String) field(page.body(), "photoUrl")).isNotBlank();
        // A new shop photo after approval: the field team re-checks it, and the salon stays live meanwhile
        UUID newPhoto = id(upload(newOwner, newSalon, "SHOP_PHOTO", 8));
        long version = ((Number) field(get("/shops/me", newOwner).body(), "version")).longValue();
        Reply changed = put("/shops/me/photos", Map.of("version", version, "shopPhotoFileId", newPhoto.toString()),
                newOwner);
        assertThat(field(changed.body(), "status")).as(changed.text()).isEqualTo("APPROVED");
        assertThat(field(changed.body(), "recheckSince")).isNotNull();
        assertThat(get("/salons/" + newSalon, customer).status()).isEqualTo(200);
        assertThat(approve(newSalon, admin).status()).isEqualTo(200);
        assertThat(field(get("/shops/me", newOwner).body(), "recheckSince")).isNull();
        assertThat(count("notification_jobs WHERE type = 'SHOP_RECHECKED'")).isPositive();
        assertThat(approve(newSalon, admin).status()).isEqualTo(409);   // nothing waits any more
        // A new name alone doesn't need a check; a verified address can't be changed by the owner at all
        version = ((Number) field(get("/shops/me", newOwner).body(), "version")).longValue();
        Reply renamed = patch("/shops/me", Map.of("version", version, "name", "Sharma Hair Studio"), newOwner);
        assertThat(field(renamed.body(), "status")).as(renamed.text()).isEqualTo("APPROVED");
        assertThat(field(renamed.body(), "recheckSince")).isNull();
        Reply moved = patch("/shops/me", Map.of("version", field(renamed.body(), "version"),
                "addressLine", "Shop 9, New Market Road"), newOwner);
        assertThat(field(moved.body(), "code")).as(moved.text()).isEqualTo("ADDRESS_LOCKED");
        // A new owner photo: checked again too
        UUID newOwnerPhoto = id(upload(newOwner, newSalon, "OWNER_PHOTO", 10));
        version = ((Number) field(get("/shops/me", newOwner).body(), "version")).longValue();
        assertThat(field(put("/shops/me/photos", Map.of("version", version, "ownerPhotoFileId",
                newOwnerPhoto.toString()), newOwner).body(), "recheckSince")).isNotNull();
        assertThat(approve(newSalon, admin).status()).isEqualTo(200);
        // A salon has no GSTIN or Udyam number now: one sent is ignored, and nothing waits for a re-check
        version = ((Number) field(get("/shops/me", newOwner).body(), "version")).longValue();
        Reply gstin = patch("/shops/me", Map.of("version", version, "gstin", "27AAPFU0939F1ZV", "udyamNumber",
                "UDYAM-TS-02-0012345"), newOwner);
        assertThat(field(gstin.body(), "status")).as(gstin.text()).isEqualTo("APPROVED");
        assertThat(field(gstin.body(), "gstin")).isNull();
        assertThat(field(gstin.body(), "udyamNumber")).isNull();
        assertThat(field(gstin.body(), "recheckSince")).isNull();
        assertThat(field(gstin.body(), "version")).isEqualTo(field(get("/shops/me", newOwner).body(), "version"));
    }

    @Test
    void aMoveWaitsForBookingsInProgressAndDoesntResendRemindersAlreadySent() throws Exception {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        jdbc.update("UPDATE notification_jobs SET status = 'SENT' WHERE ref_id = ? AND type = 'BOOKING_REMINDER'", b);
        // A real booking is in progress: it has taken the shop (FOR SHARE) and now waits for a barber, whose rows a
        // held transaction keeps locked. The field team saves a new address meanwhile: the move must wait for it.
        Future<Reply> second;
        Future<Reply> move;
        try (Held barbers = new Held(() -> jdbc.queryForList("SELECT id FROM salon_staff WHERE shop_id = ? "
                + "FOR UPDATE", salon))) {
            second = background(() -> book(customer2, at("13:00"), List.of(haircut), UUID.randomUUID()));
            waitUntilBlocked("select active from salon_staff");
            move = background(() -> moveByFieldTeam(salon, "Shop 9, New Market Road"));
            // Blocked by the booking's hold on the shop: the decision takes the shop's row first (ShopAssignmentStore.lock)
            waitUntilBlocked("select id, status, recheck_since");
            barbers.commit();
        }
        Reply booked = second.get(10, TimeUnit.SECONDS);
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);   // booked before the move
        assertThat(move.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        // The booking that finished first got its reminder rewritten with the new address
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE ref_id = ? AND channel = 'PUSH' "
                + "AND type = 'BOOKING_REMINDER'", String.class, id(booked))).contains("New Market Road");
        // Its reminder had already gone out: no second one with the new address
        assertThat(jobs(b)).containsExactly("BOOKING_CONFIRMED:PENDING", "BOOKING_REMINDER:SENT");
    }

    @Test
    void aVerifiedAddressIsLockedForTheOwnerAndTheFieldTeamsMoveRewritesPendingReminders() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        long version = ((Number) field(get("/shops/me", owner).body(), "version")).longValue();
        assertThat(field(get("/shops/me", owner).body(), "addressLocked")).isEqualTo(true);
        Reply refused = patch("/shops/me", Map.of("version", version, "addressLine", "Shop 9, New Market Road"), owner);
        assertThat(field(refused.body(), "code")).as(refused.text()).isEqualTo("ADDRESS_LOCKED");
        Reply pin = patch("/shops/me", Map.of("version", version, "latitude", 17.4702), owner);
        assertThat(field(pin.body(), "code")).as(pin.text()).isEqualTo("ADDRESS_LOCKED");
        // The name still changes (no check needed)
        assertThat(patch("/shops/me", Map.of("version", version, "name", "Raju Hair Studio"), owner).status())
                .isEqualTo(200);

        Reply moved = moveByFieldTeam(salon, "Shop 9, New Market Road");
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(field(moved.body(), "status")).isEqualTo("APPROVED");   // no re-check: they checked it
        assertThat(field(moved.body(), "waitingForVisit")).isEqualTo(false);
        assertThat(count("notification_jobs WHERE type = 'SHOP_ADDRESS_CHANGED'")).isPositive();
        assertThat(jobs(b)).containsExactly("BOOKING_CONFIRMED:PENDING", "BOOKING_REMINDER:PENDING");   // rewritten
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE ref_id = ? AND status = 'PENDING' "
                + "AND type = 'BOOKING_REMINDER' AND channel = 'PUSH'", String.class, b)).contains("New Market Road");

        Reply mine = get("/bookings/" + b, customer);
        assertThat(field(mine.body(), "canChange")).isEqualTo(true);
        // Moved by the field team: still live, bookings move as usual
        assertThat(field(mine.body(), "canMove")).isEqualTo(true);
        assertThat(post("/bookings/" + b + "/cancel", Map.of(), customer).status()).isEqualTo(200);
    }

    @Test
    void aBarberPhotoIsOptionalAndMustBeAStaffPhotoOfThisSalon() {
        UUID photo = id(upload(owner, salon, "STAFF_PHOTO", 4));
        UUID shopPhoto = id(upload(owner, salon, "SHOP_PHOTO", 5));
        assertThat(put("/salon/staff/" + raju + "/photo", Map.of("fileId", shopPhoto.toString()), owner).status())
                .isEqualTo(400);
        Reply set = put("/salon/staff/" + raju + "/photo", Map.of("fileId", photo.toString()), owner);
        assertThat(field(set.body(), "photoFileId")).as(set.text()).isEqualTo(photo.toString());
        Map<String, Object> remove = new HashMap<>();
        remove.put("fileId", null);
        assertThat(field(put("/salon/staff/" + raju + "/photo", remove, owner).body(), "photoFileId")).isNull();
    }

    // ---------- notifications ----------

    @Test
    void messagesGoToTheCustomersDevicesWhenDue() {
        assertThat(post("/me/push-subscriptions", subscription("https://evil.example/x"), customer).status())
                .isEqualTo(400);
        assertThat(post("/me/push-subscriptions", subscription(FCM), customer).status()).isEqualTo(204);
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        // Someone with no device
        id(book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID()));

        // The two confirmations and the owner's two "new booking" notices; the reminders aren't due yet
        assertThat(sender.runOnce()).isEqualTo(4);
        assertThat(PUSHED).hasSize(1);
        assertThat(PUSHED.get(0)).contains("\"type\":\"BOOKING_CONFIRMED\"").contains("/bookings/" + b);
        assertThat(jdbc.queryForList("SELECT status FROM notification_jobs WHERE type = 'BOOKING_CONFIRMED' "
                + "ORDER BY status", String.class)).containsExactly("NO_DEVICE", "SENT");

        CLOCK.set(at("11:00"));
        pushResult = PushSender.Result.FAILED;
        sender.runOnce();
        assertThat(jdbc.queryForObject("SELECT status || ':' || attempts FROM notification_jobs WHERE ref_id = ? "
                + "AND type = 'BOOKING_REMINDER'", String.class, b)).isEqualTo("PENDING:1");
        CLOCK.advance(Duration.ofMinutes(1));
        pushResult = PushSender.Result.GONE;   // the device unsubscribed meanwhile
        sender.runOnce();
        assertThat(count("push_subscriptions")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE ref_id = ? "
                + "AND type = 'BOOKING_REMINDER'", String.class, b)).isEqualTo("NO_DEVICE");
    }

    @Test
    void theAndroidAppSavesItsTokenAndGetsTheMessagesThroughFirebaseBesideTheBrowsers() {
        // The app asks first whether it can turn notifications on
        assertThat(field(get("/push/public-key", customer).body(), "appPush")).isEqualTo(true);
        // Not a token: refused; a browser's address isn't a token either
        Reply notAToken = post("/me/push-devices", Map.of("token", "short"), customer);
        assertThat(notAToken.status()).isEqualTo(400);
        assertThat(notAToken.text()).contains("VALIDATION_FAILED").contains("token");
        assertThat(post("/me/push-devices", Map.of("token", FCM), customer).status()).isEqualTo(400);
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        // Saved twice (every sign-in sends it again): still one row
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        assertThat(post("/me/push-subscriptions", subscription(FCM), customer).status()).isEqualTo(204);
        assertThat(jdbc.queryForList("SELECT kind FROM push_subscriptions ORDER BY kind", String.class))
                .containsExactly("APP", "WEB");

        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        sender.runOnce();
        // The same confirmation to both: the browser by Web Push, the app by FCM with its screen
        assertThat(PUSHED).hasSize(1);
        assertThat(APP_PUSHED).singleElement().asString()
                .startsWith(APP_TOKEN + " BOOKING_CONFIRMED /bookings/" + b + " ");
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE type = 'BOOKING_CONFIRMED' "
                + "AND user_id = ?", String.class, customer)).isEqualTo("SENT");

        // The app was uninstalled: FCM says so, the row goes; the browser stays
        CLOCK.set(at("11:00"));
        appPushResult = PushSender.Result.GONE;
        sender.runOnce();
        assertThat(jdbc.queryForList("SELECT kind FROM push_subscriptions", String.class)).containsExactly("WEB");
    }

    @Test
    void firebaseDownWhileTheBrowserGotItTriesTheAppAgainAndNeverSendsTheBrowserTwice() {
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        assertThat(post("/me/push-subscriptions", subscription(FCM), customer).status()).isEqualTo(204);
        appPushResult = PushSender.Result.FAILED;
        book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        sender.runOnce();
        assertThat(PUSHED).hasSize(1);
        assertThat(APP_PUSHED).hasSize(1);
        // The browser has it; the app doesn't yet: tried again, for the app only
        assertThat(jdbc.queryForObject("SELECT status || ' ' || cardinality(sent_devices) FROM notification_jobs "
                + "WHERE type = 'BOOKING_CONFIRMED' AND user_id = ?", String.class, customer)).isEqualTo("PENDING 1");
        appPushResult = PushSender.Result.SENT;
        CLOCK.advance(Duration.ofMinutes(2));
        sender.runOnce();
        assertThat(PUSHED).hasSize(1);
        assertThat(APP_PUSHED).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE type = 'BOOKING_CONFIRMED' "
                + "AND user_id = ?", String.class, customer)).isEqualTo("SENT");
    }

    @Test
    void theAppsTokenMovesToWhoeverSignsInOnThePhoneAndSignOutRemovesIt() {
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        // Someone else signs in on the same phone: the token is theirs now, the first person gets nothing there
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer2).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT user_id FROM push_subscriptions", UUID.class)).isEqualTo(customer2);
        // Removing someone else's token does nothing; one's own: gone
        assertThat(call(HttpMethod.DELETE, "/me/push-devices", Map.of("token", APP_TOKEN), customer, null).status())
                .isEqualTo(204);
        assertThat(count("push_subscriptions")).isOne();
        assertThat(call(HttpMethod.DELETE, "/me/push-devices", Map.of("token", APP_TOKEN), customer2, null).status())
                .isEqualTo(204);
        assertThat(count("push_subscriptions")).isZero();
        // Signed out: not allowed at all
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), null).status()).isEqualTo(401);
    }

    @Test
    void withoutFirebaseOnTheServerTheAppIsToldNotificationsArentAvailable() {
        appPushOn = false;
        assertThat(field(get("/push/public-key", customer).body(), "appPush")).isEqualTo(false);
        Reply refused = post("/me/push-devices", Map.of("token", APP_TOKEN), customer);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.text()).contains("APP_PUSH_OFF");
        assertThat(count("push_subscriptions")).isZero();
    }

    @Test
    void anAppAndBrowsersShareTheTenDevicesLimit() {
        for (int i = 0; i < 10; i++) {
            redis.delete(redis.keys("rl:push-devices:*"));   // over hours: 5 new devices an hour at most (F1)
            assertThat(post("/me/push-subscriptions", subscription(FCM + "-" + i), customer).status()).isEqualTo(204);
            CLOCK.advance(Duration.ofSeconds(1));
        }
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        assertThat(count("push_subscriptions")).isEqualTo(10);
        // The newest (the app) stays; the oldest browser went
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE kind = 'APP'", Integer.class))
                .isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE endpoint = ?", Integer.class,
                FCM + "-0")).isZero();
        // Nikhil's F1: kept 30 days for the account-moved message only
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_devices_retired WHERE endpoint = ?", Integer.class,
                FCM + "-0")).isOne();
    }

    @Test
    void atMostFiveNewDevicesAnHourAndOneAlreadySavedDoesntCount() {
        // Nikhil's F1: nobody registers device after device to push the owner's phone off the ten in moments
        // A refused one (not a push service) doesn't use one up
        assertThat(post("/me/push-subscriptions", subscription("https://evil.example/x"), customer).status())
                .isEqualTo(400);
        for (int i = 0; i < 4; i++) {
            assertThat(post("/me/push-subscriptions", subscription(FCM + "-" + i), customer).status()).isEqualTo(204);
        }
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        // The same ones again (the apps send theirs after every sign-in): no new device
        assertThat(post("/me/push-devices", Map.of("token", APP_TOKEN), customer).status()).isEqualTo(204);
        assertThat(post("/me/push-subscriptions", subscription(FCM + "-0"), customer).status()).isEqualTo(204);
        // The 6th new one in the hour is refused
        Reply sixth = post("/me/push-subscriptions", subscription(FCM + "-5"), customer);
        assertThat(sixth.status()).isEqualTo(429);
        assertThat(sixth.text()).contains("TOO_MANY_REQUESTS");
        assertThat(count("push_subscriptions")).isEqualTo(5);
    }

    @Test
    void theInAppListShowsEachAppItsOwnMessagesNewestFirstAndMarksThemRead() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        // Not sent yet (the sender hasn't run), but already due: cancelling later must not take it off the list
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(post("/bookings/" + b + "/cancel", null, customer).status()).isEqualTo(200);

        // The customer app: confirmation and cancellation, newest first; the reminder was cancelled, not shown
        Reply list = get("/me/notifications", customer);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        List<?> items = (List<?>) field(list.body(), "items");
        assertThat(items).extracting(i -> field(i, "type")).containsExactly("BOOKING_CANCELLED", "BOOKING_CONFIRMED");
        assertThat(field(items.get(1), "url")).isEqualTo("/bookings/" + b);
        assertThat(field(list.body(), "unread")).isEqualTo(2);
        assertThat(field(list.body(), "next")).isNull();

        // The owner's salon messages show only in the partner app, never in their customer list
        assertThat((List<?>) field(get("/me/notifications", owner).body(), "items")).isEmpty();
        assertThat((List<?>) field(get("/me/notifications?app=partner", owner).body(), "items"))
                .extracting(i -> field(i, "type")).containsExactly("SALON_BOOKING_CANCELLED", "SALON_NEW_BOOKING");
        assertThat(get("/me/notifications?app=kirana", owner).status()).isEqualTo(400);

        // Marking one read, then all; someone else's id changes nothing
        String first = (String) field(items.get(0), "id");
        assertThat(post("/me/notifications/read", Map.of("ids", List.of(first)), customer2).status()).isEqualTo(204);
        assertThat(field(get("/me/notifications/unread-count", customer).body(), "unread")).isEqualTo(2);
        assertThat(post("/me/notifications/read", Map.of("ids", List.of(first)), customer).status()).isEqualTo(204);
        assertThat(field(get("/me/notifications/unread-count", customer).body(), "unread")).isEqualTo(1);
        assertThat(post("/me/notifications/read", Map.of(), customer).status()).isEqualTo(204);
        assertThat(field(get("/me/notifications/unread-count", customer).body(), "unread")).isEqualTo(0);
        assertThat(field(get("/me/notifications/unread-count?app=partner", owner).body(), "unread")).isEqualTo(2);
        assertThat(get("/me/notifications?cursor=nonsense", customer).status()).isEqualTo(400);
        java.util.List<Object> withEmpty = new java.util.ArrayList<>();
        withEmpty.add(null);
        assertThat(post("/me/notifications/read", Map.of("ids", withEmpty), customer).status()).isEqualTo(400);
    }

    @Test
    void deletingAnAccountBlanksTheSalonsMessagesThatNameThem() {
        patch("/auth/me", Map.of("name", "Ravi Kumar"), customer);
        id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(get("/me/notifications?app=partner", owner).text()).contains("Ravi");
        post("/auth/me/delete-code", Map.of(), customer);
        String code = in.apnidukan.support.CapturingSenders.codeSentTo(
                in.apnidukan.support.CapturingSenders.LAST_SMS, "9000000101");
        assertThat(post("/auth/me/delete", Map.of("code", code), customer).status()).isEqualTo(204);
        Reply list = get("/me/notifications?app=partner", owner);
        assertThat(list.text()).doesNotContain("Ravi");
        // The salon still learns the time is free, from the notice that names nobody
        assertThat((List<?>) field(list.body(), "items")).extracting(i -> field(i, "type"))
                .containsExactly("SALON_BOOKING_CANCELLED");
        // A blanked message that was still waiting is never sent empty
        sender.runOnce();
        assertThat(jdbc.queryForList("SELECT status FROM notification_jobs WHERE title = '' AND status <> 'CANCELLED'",
                String.class)).isEmpty();

        // Their own messages are emptied by the wipe job, a slice at a time, over as many runs as it takes
        assertThat(count("notification_jobs WHERE user_id = '" + customer + "' AND title <> ''")).isPositive();
        assertThat(count("account_wipes")).isEqualTo(1);
        int own = count("notification_jobs WHERE user_id = '" + customer + "'");
        wipes.runOnce();
        if (own > 4) {   // more than one run's share: it remembers how far it got and carries on from there
            assertThat(count("account_wipes WHERE after_id <> '00000000-0000-0000-0000-000000000000'")).isEqualTo(1);
        }
        int runs = 0;
        while (count("account_wipes") > 0 && runs < 20) {
            wipes.runOnce();
            runs++;
        }
        assertThat(count("account_wipes")).isZero();
        assertThat(count("notification_jobs WHERE user_id = '" + customer + "' AND (title <> '' OR body <> '' "
                + "OR url IS NOT NULL OR sms_variables IS NOT NULL)")).isZero();
        assertThat(count("notification_jobs WHERE user_id <> '" + customer + "' AND title = ''")).isEqualTo(
                count("notification_jobs WHERE about_user_id = '" + customer + "'"));   // nobody else's emptied
    }

    @Test
    void aMessageAddedBehindAWipeThatGotFarIsStillEmptied() {
        // The wipe had got past every id (ids are random), then a message with a low id was added for the person:
        // the end check finds it and the wipe goes round once more instead of ending
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, attempts, "
                + "next_try_at, created_at) VALUES ('00000000-0000-0000-0000-000000000001', ?, 'PUSH', 'BOOKING_X', "
                + "'Late', 'Late text', now(), 'CANCELLED', 0, now(), now())", customer);
        jdbc.update("INSERT INTO account_wipes (user_id, queued_at, after_id) VALUES (?, now(), "
                + "'ffffffff-ffff-ffff-ffff-ffffffffffff')", customer);
        assertThat(wipes.runOnce()).isZero();   // nothing past the end, but not done: back to the first id
        assertThat(count("account_wipes WHERE after_id = '00000000-0000-0000-0000-000000000000'")).isEqualTo(1);
        assertThat(wipes.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE title = 'Late'")).isZero();
        assertThat(count("account_wipes")).isZero();
    }

    @Test
    void aRefreshedSalonListKeepsItsPhotoLinksAndAnUnchangedOneIsA304() throws InterruptedException {
        UUID photo = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, "
                + "uploaded_by, created_at) VALUES (?, ?, 'SHOP_PHOTO', ?, 'image/jpeg', 10, ?, ?, now())", photo, salon,
                "test/" + photo, photo.toString().replace("-", ""), owner);
        jdbc.update("UPDATE shops SET shop_photo_file_id = ? WHERE id = ?", photo, salon);
        String path = "/salons?lat=17.466&lng=78.365";
        var first = http.get().uri(path).headers(h -> h.setBearerAuth(token(customer)))
                .exchange((rq, res) -> java.util.Map.entry(String.valueOf(res.getHeaders().getETag()),
                        new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(first.getValue()).contains("test/" + photo);
        // Read again at once: nothing changed (the busy labels move with the quarter hours, so a list read a
        // quarter hour later is a new answer anyway; the photo link stays the same within the hour)
        var again = http.get().uri(path).headers(h -> {
            h.setBearerAuth(token(customer));
            h.setIfNoneMatch(first.getKey());
        }).exchange((rq, res) -> res.getStatusCode().value());
        assertThat(again).isEqualTo(304);
        CLOCK.advance(Duration.ofMinutes(40));   // 10:40 in India, 05:10 UTC: the next hour, a new link, the list changed
        var fresh = http.get().uri(path).headers(h -> {
            h.setBearerAuth(token(customer));
            h.setIfNoneMatch(first.getKey());
        }).exchange((rq, res) -> res.getStatusCode().value());
        assertThat(fresh).isEqualTo(200);
    }

    @Test
    void theInAppListPagesWithoutSkippingMessagesSentAtTheSameMoment() {
        Instant now = CLOCK.instant();
        for (int i = 0; i < 35; i++) {
            jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, "
                    + "attempts, next_try_at, created_at) VALUES (?, ?, 'PUSH', 'BOOKING_REMINDER', 'Soon', ?, ?, "
                    + "'SENT', 1, ?, ?)", UUID.randomUUID(), customer, "message " + i,
                    java.sql.Timestamp.from(now), java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
        }
        Reply one = get("/me/notifications", customer);
        String next = (String) field(one.body(), "next");
        assertThat((List<?>) field(one.body(), "items")).hasSize(30);
        assertThat(next).isNotNull();
        Reply two = get("/me/notifications?cursor=" + next, customer);   // only letters, digits, - : . _
        assertThat(two.status()).as(two.text()).isEqualTo(200);
        assertThat((List<?>) field(two.body(), "items")).hasSize(5);
        assertThat(field(two.body(), "next")).isNull();
        java.util.Set<Object> seen = new java.util.HashSet<>();
        ((List<?>) field(one.body(), "items")).forEach(i -> seen.add(field(i, "id")));
        ((List<?>) field(two.body(), "items")).forEach(i -> seen.add(field(i, "id")));
        assertThat(seen).hasSize(35);
    }

    @Test
    void aMessageThatKeepsFailingIsGivenUpAfterFourTriesAndALeasedOneIsntTakenTwice() {
        post("/me/push-subscriptions", subscription(FCM), customer);
        UUID b = id(book(customer, at("11:15"), List.of(haircut), UUID.randomUUID()));   // confirmation only
        pushResult = PushSender.Result.FAILED;
        assertThat(sender.runOnce()).isEqualTo(2);   // and the owner's notice, who has no device (done)
        assertThat(sender.runOnce()).isZero();   // waiting for its retry: not taken again
        for (int minutes : new int[] {1, 5, 15}) {
            CLOCK.advance(Duration.ofMinutes(minutes));
            assertThat(sender.runOnce()).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("SELECT status || ':' || attempts FROM notification_jobs WHERE ref_id = ?",
                String.class, b)).isEqualTo("FAILED:4");
        assertThat(PUSHED).hasSize(4);
    }

    @Test
    void aMessageTypeWithAnSmsTemplateAlsoGoesOutAsSms() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        // No template for confirmations here: push only
        assertThat(count("notification_jobs WHERE channel = 'SMS'")).isZero();
        post("/salon/appointments/" + b + "/cancel", Map.of("reason", "Power cut today"), owner);
        assertThat(jdbc.queryForList("SELECT channel || ':' || type FROM notification_jobs WHERE status = 'PENDING' "
                + "AND ref_id IS NOT NULL ORDER BY channel", String.class)).containsExactly("PUSH:BOOKING_CANCELLED_BY_SALON",
                "SMS:BOOKING_CANCELLED_BY_SALON");
        sender.runOnce();
        assertThat(TEXTED).containsExactly("9000000101 tpl-salon-cancel {REASON=Power cut today, SALON=Test Shop, "
                + "WHEN=Tue 10 Nov, 12:00 PM}");
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE channel = 'SMS'", String.class))
                .isEqualTo("SENT");
    }

    @Test
    void aMessageWhoseLeaseRanOutAndWasTakenByAnotherServerIsNotSentByTheFirst() {
        UUID b = id(book(customer, at("11:15"), List.of(haircut), UUID.randomUUID()));
        Instant t0 = CLOCK.instant();
        List<NotificationJob> mine = store.claimDue(t0, 10, Duration.ofMinutes(5), 8).stream()
                .filter(j -> j.type().equals("BOOKING_CONFIRMED")).toList();   // not the owner's notice
        assertThat(mine).hasSize(1);
        Instant myLease = t0.plus(Duration.ofMinutes(5));
        // This server stalls; after its lease another server claims the same message
        Instant later = t0.plus(Duration.ofMinutes(6));
        assertThat(store.claimDue(later, 10, Duration.ofMinutes(5), 8))
                .anyMatch(j -> j.id().equals(mine.get(0).id()));
        assertThat(store.renew(mine.get(0).id(), myLease, later.plus(Duration.ofMinutes(5)))).isFalse();
        store.finish(mine.get(0).id(), in.apnidukan.notifications.domain.JobStatus.SENT, later, myLease);
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE ref_id = ?", String.class, b))
                .isEqualTo("PENDING");   // the first server's late result doesn't count
    }

    @Test
    void aReminderBeingSentWhenTheSalonMovesGoesOutOnceAndIsntQueuedAgain() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("11:00"));
        Instant now = CLOCK.instant();
        List<NotificationJob> claimed = store.claimDue(now, 10, Duration.ofMinutes(5), 8);
        NotificationJob reminder = claimed.stream().filter(j -> j.type().equals("BOOKING_REMINDER")).findFirst()
                .orElseThrow();
        // While this server is sending it, the field team saves a new address
        assertThat(moveByFieldTeam(salon, "Shop 9, New Market Road").status()).isEqualTo(200);
        // The send finishes with the lease it claimed: still valid, so the reminder counts as sent, once (its row
        // already holds the new text; the copy being sent goes out with the old one)
        store.finish(reminder.id(), in.apnidukan.notifications.domain.JobStatus.SENT, now, now.plus(Duration.ofMinutes(5)));
        assertThat(jdbc.queryForList("SELECT status || ':' || (body LIKE '%New Market Road%') FROM notification_jobs "
                + "WHERE ref_id = ? AND type = 'BOOKING_REMINDER'", String.class, b)).containsExactly("SENT:true");
    }

    @Test
    void aReminderKeepsTheStartCodeAndHeldUntilWhenALongAddressMakesItTooLong() {
        jdbc.update("UPDATE shops SET address_line = ?, area = ? WHERE id = ?", "A".repeat(200), "B".repeat(100), salon);
        Reply booked = book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        String body = jdbc.queryForObject("SELECT body FROM notification_jobs WHERE ref_id = ? "
                + "AND type = 'BOOKING_REMINDER'", String.class, id(booked));
        assertThat(body).hasSizeLessThanOrEqualTo(500)
                .contains("Start code " + field(booked.body(), "startCode"))
                .contains("Held until 12:10 PM");
    }

    @Test
    void aMessageClaimedTooOftenWithoutAnOutcomeIsGivenUp() {
        UUID b = id(book(customer, at("11:15"), List.of(haircut), UUID.randomUUID()));
        jdbc.update("UPDATE notification_jobs SET attempts = 8");   // the owner's notice too
        assertThat(sender.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE ref_id = ?", String.class, b))
                .isEqualTo("FAILED");
    }

    @Test
    void bookingSmsStopsAtTheDailyLimitPerPerson() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        redis.opsForValue().set("rl:sms-booking-person:" + customer, "10");   // 10 already today
        post("/salon/appointments/" + b + "/cancel", Map.of("reason", "Power cut today"), owner);
        sender.runOnce();
        assertThat(TEXTED).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE channel = 'SMS'", String.class))
                .isEqualTo("FAILED");
    }

    @Test
    void bookingSmsStopsAtTheDailyLimitForEveryone() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        redis.opsForValue().set("rl:sms-booking-day", "300");   // the day's total is used up
        post("/salon/appointments/" + b + "/cancel", Map.of("reason", "Power cut today"), owner);
        sender.runOnce();
        assertThat(TEXTED).isEmpty();
        assertThat(redis.opsForValue().get("rl:sms-booking-person:" + customer)).isNull();   // nothing counted
    }

    @Test
    void customersSetTheirNameAndTheSalonSeesIt() {
        Reply named = patch("/auth/me", Map.of("name", "  Ravi   Kumar "), customer);
        assertThat(field(named.body(), "name")).as(named.text()).isEqualTo("Ravi Kumar");
        book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(get("/salon/day", owner).text()).contains("\"customerName\":\"Ravi Kumar\"");
    }

    @Test
    void theOwnerSeesTheCustomersPhoneToCallButABarberNeverDoes() {
        book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID());   // only Raju does both
        assertThat(get("/salon/day", owner).text()).contains("\"customerPhone\":\"9000000101\"");
        UUID rajuUser = linkBarber(raju, "9000000201");
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", true), owner);
        Reply hisDay = get("/salon/day", rajuUser);
        assertThat(hisDay.text()).contains("\"customerName\":\"Test person\"").doesNotContain("9000000101");
    }

    @Test
    void onceABookingIsOverTheSalonNoLongerSeesTheCustomersPhone() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(get("/salon/day", owner).text()).contains("\"customerPhone\":\"9000000101\"");
        Reply cancelled = post("/salon/appointments/" + b + "/cancel", Map.of("reason", "Power cut today"), owner);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(200);
        // DPDP: no more than the purpose needs; the name stays for the salon's history
        assertThat(cancelled.text()).contains("\"customerName\":\"Test person\"").doesNotContain("9000000101");
        assertThat(get("/salon/day", owner).text()).doesNotContain("9000000101");
    }

    @Test
    void theSalonIsToldWhenACustomerBooksMovesOrCancels() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        patch("/auth/me", Map.of("name", "Ravi Kumar"), customer);
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));   // only Raju
        assertThat(salonNotices()).containsExactlyInAnyOrder(
                owner + " SALON_NEW_BOOKING Ravi Kumar booked Haircut + Beard trim with Raju, Tue 10 Nov, 12:00 PM.",
                rajuUser + " SALON_NEW_BOOKING Ravi Kumar booked Haircut + Beard trim with Raju, Tue 10 Nov, 12:00 PM.");

        jdbc.update("DELETE FROM notification_jobs WHERE ref_id IS NULL");
        post("/bookings/" + b + "/reschedule", Map.of("startAt", at("14:00").toString()), customer);
        assertThat(salonNotices()).hasSize(2).allMatch(n -> n.contains("SALON_BOOKING_MOVED Ravi Kumar moved booking")
                && n.contains("from Tue 10 Nov, 12:00 PM to Tue 10 Nov, 2:00 PM, with Raju."));

        jdbc.update("DELETE FROM notification_jobs WHERE ref_id IS NULL");
        post("/bookings/" + b + "/cancel", Map.of(), customer);
        assertThat(salonNotices()).hasSize(2).allMatch(n -> n.contains("SALON_BOOKING_CANCELLED Ravi Kumar cancelled "
                + "Tue 10 Nov, 2:00 PM with Raju."));
        // A later change never cancels what the salon was already told
        assertThat(count("notification_jobs WHERE ref_id IS NULL AND status = 'CANCELLED'")).isZero();
    }

    @Test
    void theUpcomingListShowsWhatsComingAcrossDaysSoonestFirst() {
        UUID tomorrow = id(book(customer, at("12:00").plus(Duration.ofDays(1)), List.of(haircut, beard),
                UUID.randomUUID()));   // Raju
        UUID today = id(book(customer2, at("13:00"), List.of(facial), UUID.randomUUID()));   // Sunil
        UUID later = id(book(customer2, at("15:00"), List.of(haircut, beard), UUID.randomUUID()));   // Raju
        post("/salon/staff/" + raju + "/blocks", block("BREAK", "16:00", "16:30"), owner);   // not listed
        id(walkIn(owner, List.of(haircut), sunil, UUID.randomUUID()));   // in service now: not listed

        List<?> all = (List<?>) get("/salon/upcoming", owner).body();
        assertThat(all.stream().map(x -> field(x, "id"))).containsExactly(today.toString(), later.toString(),
                tomorrow.toString());
        // Still listed while the customer may arrive late, gone once marked
        CLOCK.set(at("13:10"));
        assertThat(get("/salon/upcoming", owner).text()).contains(today.toString());

        UUID rajuUser = linkBarber(raju, "9000000201");
        List<?> his = (List<?>) get("/salon/upcoming", rajuUser).body();
        assertThat(his.stream().map(x -> field(x, "id"))).containsExactly(later.toString(), tomorrow.toString());
    }

    @Test
    void aNoShowIsUndoneByTheOwnerTheStrikeGoesAndTheBookingIsClosed() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));   // Raju, to 12:45
        CLOCK.set(at("12:20"));
        assertThat(post("/salon/appointments/" + b + "/no-show", Map.of(), owner).status()).isEqualTo(200);
        assertThat(count("customer_strikes")).isEqualTo(1);
        UUID rajuUser = linkBarber(raju, "9000000201");
        assertThat(post("/salon/appointments/" + b + "/undo-no-show", Map.of(), rajuUser).status()).isEqualTo(403);

        Reply undone = post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner);
        assertThat(undone.status()).as(undone.text()).isEqualTo(200);
        assertThat(field(undone.body(), "status")).isEqualTo("CANCELLED_BY_SALON");
        assertThat(field(undone.body(), "cancelReason")).isEqualTo("No-show undone");
        // The customer: installed apps compare the words, the next ones the code
        Object hers = get("/bookings/" + b, customer).body();
        assertThat(field(hers, "cancelReason")).isEqualTo("No-show undone");
        assertThat(field(hers, "cancelReasonCode")).isEqualTo("NO_SHOW_UNDONE");
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("appointment_events WHERE event = 'NO_SHOW_UNDONE' AND detail = 'strike removed'"))
                .isEqualTo(1);
        assertThat(jobs(b)).noneMatch(j -> j.startsWith("BOOKING_CANCELLED_BY_SALON"));   // the customer isn't told
        assertThat(post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner).text())
                .contains("WRONG_STATUS");
    }

    @Test
    void afterADaySupportTakesBackTheStrikeInsteadOfTheSalon() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:20"));
        post("/salon/appointments/" + b + "/no-show", Map.of(), owner);
        CLOCK.advance(Duration.ofHours(24));
        assertThat(post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner).text())
                .contains("WRONG_STATUS").contains("support");

        UUID admin = person("9000000999");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        assertThat(post("/admin/salon/strikes/lookup", Map.of("phone", "9000000101"), owner).status()).isEqualTo(403);
        Reply list = post("/admin/salon/strikes/lookup", Map.of("phone", "9000000101"), admin);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        assertThat(field(list.body(), "blockedUntil")).isNull();
        List<?> strikes = (List<?>) field(list.body(), "strikes");
        assertThat(strikes).hasSize(1);
        assertThat(field(strikes.get(0), "kind")).isEqualTo("NO_SHOW");
        assertThat(field(strikes.get(0), "salonName")).isEqualTo("Test Shop");

        assertThat(post("/admin/salon/strikes/" + b + "/remove", Map.of("reason", "Barber pressed it by mistake"),
                admin).status()).isEqualTo(204);
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("appointment_events WHERE event = 'STRIKE_REMOVED'")).isEqualTo(1);
        assertThat(field(post("/admin/salon/strikes/" + b + "/remove", Map.of("reason", "again"), admin).body(),
                "code")).isEqualTo("STRIKE_NOT_FOUND");
        assertThat(field(post("/admin/salon/strikes/lookup", Map.of("phone", "9000000555"), admin).body(), "code"))
                .isEqualTo("CUSTOMER_NOT_FOUND");
    }

    @Test
    void aSuspendedSalonDisappearsItsUpcomingBookingsAreCancelledAndItCanComeBack() {
        UUID admin = person("9000000999");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        UUID b2 = id(book(customer2, at("12:00"), List.of(haircut), UUID.randomUUID()));   // Sunil
        UUID tomorrow = id(book(customer, at("12:00").plus(Duration.ofDays(1)), List.of(beard), UUID.randomUUID()));
        UUID walk = id(walkIn(owner, List.of(haircut), sunil, UUID.randomUUID()));   // in the chair: not cancelled
        assertThat(field(post("/admin/shops/" + salon + "/reject", Map.of("version", shopVersion(), "reason",
                "Photo is blurry"), admin).body(), "code")).isEqualTo("WRONG_STATUS");   // only before approval
        assertThat(post("/admin/shops/" + salon + "/suspend", Map.of("version", shopVersion() - 1, "reason",
                "Closed for months"), admin).text()).contains("SHOP_CHANGED");

        Reply suspended = post("/admin/shops/" + salon + "/suspend", Map.of("version", shopVersion(), "reason",
                "Customers report it closed for months."), admin);
        assertThat(suspended.status()).as(suspended.text()).isEqualTo(200);
        assertThat(field(suspended.body(), "status")).isEqualTo("SUSPENDED");
        assertThat(closings.runOnce()).isEqualTo(3);   // the background job cancels them (SalonClosingJob)
        assertThat(List.of(status(b), status(b2), status(tomorrow))).containsOnly("CANCELLED_BY_SALON");
        assertThat(status(walk)).isEqualTo("IN_SERVICE");
        assertThat(count("appointment_events WHERE event = 'CANCELLED_BY_SALON'")).isEqualTo(3);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_CANCELLED_BY_SALON' AND channel = 'PUSH'"))
                .isEqualTo(3);
        String toCustomer = jdbc.queryForObject("SELECT body FROM notification_jobs WHERE ref_id = ? "
                + "AND type = 'BOOKING_CANCELLED_BY_SALON' AND channel = 'PUSH'", String.class, b);
        assertThat(toCustomer).contains("isn't taking online bookings").doesNotContain("months");
        assertThat(field(get("/shops/me", owner).body(), "statusReason"))
                .isEqualTo("Customers report it closed for months.");
        assertThat(count("notification_jobs WHERE type = 'SHOP_SUSPENDED' AND user_id = '" + owner + "'"))
                .isEqualTo(1);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).isEmpty();
        assertThat(book(customer, at("13:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(404);
        // The salon still runs its own day (walk-ins)
        assertThat(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()).status()).isEqualTo(201);

        // Ending the suspension puts it back in the visit list: live only after a new check
        Reply back = post("/admin/shops/" + salon + "/reinstate", Map.of("version", shopVersion()), admin);
        assertThat(field(back.body(), "status")).as(back.text()).isEqualTo("PENDING_VISIT");
        assertThat(field(back.body(), "statusReason")).isNull();
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).isEmpty();
        assertThat(approve(salon, admin).status()).isEqualTo(200);
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", customer).body()).hasSize(1);
        assertThat(status(b)).isEqualTo("CANCELLED_BY_SALON");   // cancelled bookings stay cancelled
    }

    @Test
    void aShopWhoseVisitDidntPassGoesBackToDraftWithTheReason() {
        UUID admin = person("9000000999");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT' WHERE id = ?", salon);
        assertThat(post("/admin/shops/" + salon + "/reject", Map.of("version", shopVersion(), "reason", "x"), admin)
                .status()).isEqualTo(400);
        Reply sentBack = post("/admin/shops/" + salon + "/reject", Map.of("version", shopVersion(), "reason",
                "The shop photo doesn't show the name board."), admin);
        assertThat(field(sentBack.body(), "status")).as(sentBack.text()).isEqualTo("DRAFT");
        Reply mine = get("/shops/me", owner);
        assertThat(field(mine.body(), "statusReason")).isEqualTo("The shop photo doesn't show the name board.");
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'SHOP_NOT_APPROVED'",
                String.class)).contains("name board").contains("submit again");
    }

    @Test
    void aCustomerWhoDeletesTheirAccountLosesUpcomingBookingsTheSalonIsToldAndRecordsStay() {
        patch("/auth/me", Map.of("name", "Ravi Kumar"), customer);
        post("/me/push-subscriptions", subscription(FCM), customer);
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));   // Raju
        String oldToken = token(customer);

        assertThat(field(post("/auth/me/delete-code", Map.of(), owner).body(), "code")).isEqualTo("SHOP_OWNER");
        assertThat(post("/auth/me/delete-code", Map.of(), customer).status()).isEqualTo(202);
        String code = in.apnidukan.support.CapturingSenders.codeSentTo(
                in.apnidukan.support.CapturingSenders.LAST_SMS, "9000000101");
        Reply wrong = post("/auth/me/delete", Map.of("code", code.equals("000000") ? "111111" : "000000"), customer);
        assertThat(wrong.status()).as(wrong.text()).isEqualTo(400);
        assertThat(count("users WHERE deleted_at IS NOT NULL")).isZero();
        assertThat(post("/auth/me/delete", Map.of("code", code), customer).status()).isEqualTo(204);

        // Who it was is gone; the row and its history stay
        assertThat(jdbc.queryForObject("SELECT (phone IS NULL) AND (name IS NULL) AND (deleted_at IS NOT NULL) "
                + "FROM users WHERE id = ?", Boolean.class, customer)).isTrue();
        assertThat(status(b)).isEqualTo("CANCELLED_BY_CUSTOMER");
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("push_subscriptions")).isZero();
        assertThat(count("notification_jobs WHERE status = 'PENDING' AND user_id = '" + customer + "'")).isZero();
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'SALON_BOOKING_CANCELLED' "
                + "AND user_id = ?", String.class, owner)).startsWith("A customer cancelled")
                .contains("deleted their account").doesNotContain("Ravi");
        // Their own messages keep no text once the wipe job has run (it empties them a slice at a time)
        while (count("account_wipes") > 0) {
            wipes.runOnce();
        }
        assertThat(count("notification_jobs WHERE user_id = '" + customer + "' AND body <> ''")).isZero();
        // A token from before the deletion can't book, even if the sign-out check let it through (Redis down)
        assertThat(field(book(customer, at("15:00"), List.of(haircut), UUID.randomUUID()).body(), "code"))
                .isEqualTo("NOT_SIGNED_IN");
        String day = get("/salon/day", owner).text();
        assertThat(day).contains(b.toString()).contains("\"customerName\":\"Customer\"").doesNotContain("9000000101");
        // Sessions in use stop at once
        Integer status = http.get().uri("/salon/upcoming").headers(h -> h.setBearerAuth(oldToken))
                .exchange((rq, res) -> Integer.valueOf(res.getStatusCode().value()));
        assertThat(status).isEqualTo(401);
        // The phone is free for a brand-new account
        linkBarber(raju, "9000000101");
        assertThat(jdbc.queryForObject("SELECT id FROM users WHERE phone = '9000000101'", UUID.class))
                .isNotEqualTo(customer);
    }

    @Test
    void aBarberWhoDeletesHisAccountLeavesTheSalonButHisNameAndHistoryStay() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", true), owner);
        assertThat(post("/auth/me/delete-code", Map.of(), rajuUser).status()).isEqualTo(202);
        String code = in.apnidukan.support.CapturingSenders.codeSentTo(
                in.apnidukan.support.CapturingSenders.LAST_SMS, "9000000201");
        assertThat(post("/auth/me/delete", Map.of("code", code), rajuUser).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT user_id FROM salon_staff WHERE id = ?", UUID.class, raju)).isNull();
        assertThat(jdbc.queryForObject("SELECT name FROM salon_staff WHERE id = ?", String.class, raju))
                .isEqualTo("Raju");
        assertThat(count("shop_members WHERE user_id = '" + rajuUser + "'")).isZero();
        assertThat(count("walk_in_access")).isZero();
    }

    @Test
    void bookingNeedsAVerifiedEmailAndANameFirst() {
        UUID fresh = UUID.randomUUID();
        TestData.bareUser(jdbc, fresh, "9000000150");   // signed in with the phone only
        assertThat((List<?>) get("/salons?lat=17.466&lng=78.365", fresh).body()).hasSize(1);   // browsing is fine
        Reply r = book(fresh, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(r.status()).isEqualTo(403);
        assertThat(field(r.body(), "code")).isEqualTo("PROFILE_INCOMPLETE");
        assertThat(field(field(r.body(), "details"), "missing")).isEqualTo(List.of("email", "name"));
        jdbc.update("UPDATE users SET email = 'fresh@test.in', email_verified_at = now() WHERE id = ?", fresh);
        assertThat(field(field(book(fresh, at("12:00"), List.of(haircut), UUID.randomUUID()).body(), "details"),
                "missing")).isEqualTo(List.of("name"));
        patch("/auth/me", Map.of("name", "Meera"), fresh);
        assertThat(book(fresh, at("12:00"), List.of(haircut), UUID.randomUUID()).status()).isEqualTo(201);
    }

    @Test
    void theOwnerAddsAHelperWhoWorksTheSalonAndCanBeRemovedOrLeave() {
        UUID helper = addHelper("9000000301");
        assertThat(jdbc.queryForObject("SELECT role FROM shop_members WHERE user_id = ?", String.class, helper))
                .isEqualTo("HELPER");
        assertThat(field(post("/shops/me/helpers", Map.of("phone", "9000000302"), helper).body(), "code"))
                .isEqualTo("OWNER_ONLY");
        assertThat(field(post("/shops/me/helpers", Map.of("phone", "9000000301"), owner).body(), "code"))
                .isEqualTo("ALREADY_A_MEMBER");
        assertThat(get("/shops/me/members", owner).text()).contains("9000000301").contains("HELPER");

        // A helper works the whole day: starts a booking without the customer's code
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        put("/salon/members/" + helper + "/walk-in-access", Map.of("allowed", true), owner);
        CLOCK.set(at("11:50"));
        assertThat(start(b, Map.of("withoutCode", true), helper).status()).isEqualTo(200);

        // Removed: membership and walk-in access go, and his session stops at once
        String oldToken = token(helper);
        Reply removed = delete("/shops/me/helpers/" + helper, owner);
        assertThat(removed.status()).as(removed.text()).isEqualTo(200);
        assertThat(count("shop_members WHERE user_id = '" + helper + "'")).isZero();
        assertThat(count("walk_in_access")).isZero();
        Integer status = http.get().uri("/salon/day").headers(h -> h.setBearerAuth(oldToken))
                .exchange((rq, res) -> Integer.valueOf(res.getStatusCode().value()));
        assertThat(status).isEqualTo(401);
        assertThat(field(delete("/shops/me/helpers/" + helper, owner).body(), "code")).isEqualTo("HELPER_NOT_FOUND");
    }

    @Test
    void aBarberAddedWithoutAskingCanLeaveAndHisProfileStays() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        assertThat(field(post("/shops/me/leave", Map.of(), owner).body(), "code")).isEqualTo("OWNER_CANT_LEAVE");
        assertThat(post("/shops/me/leave", Map.of(), rajuUser).status()).isEqualTo(204);
        assertThat(count("shop_members WHERE user_id = '" + rajuUser + "'")).isZero();
        assertThat(jdbc.queryForObject("SELECT user_id FROM salon_staff WHERE id = ?", UUID.class, raju)).isNull();
        assertThat(jdbc.queryForObject("SELECT name FROM salon_staff WHERE id = ?", String.class, raju))
                .isEqualTo("Raju");
    }

    @Test
    void aBookingCantBeMovedInItsLastHourOnlyCancelled() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("11:01"));
        Reply moved = post("/bookings/" + b + "/reschedule", Map.of("startAt", at("14:00").toString()), customer);
        assertThat(field(moved.body(), "code")).as(moved.text()).isEqualTo("TOO_LATE_TO_MOVE");
        assertThat(field(get("/bookings/" + b, customer).body(), "canMove")).isEqualTo(false);
        assertThat(field(get("/bookings/" + b, customer).body(), "canChange")).isEqualTo(true);
    }

    @Test
    void newHoursOrServicesCantStrandABarbersUpcomingBookings() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID()));   // Raju
        List<Map<String, Object>> noTuesday = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            if (day != 2) {
                noTuesday.add(Map.of("weekday", day, "start", "10:00", "end", "21:00"));
            }
        }
        Reply hours = put("/salon/staff/" + raju + "/hours", Map.of("version", rajuVersion(), "hours", noTuesday),
                owner);
        assertThat(field(hours.body(), "code")).as(hours.text()).isEqualTo("BOOKINGS_IN_THE_WAY");
        assertThat(hours.text()).contains(b.toString());
        Reply services = put("/salon/staff/" + raju + "/services", Map.of("version", rajuVersion(),
                "serviceIds", List.of(haircut)), owner);
        assertThat(field(services.body(), "code")).as(services.text()).isEqualTo("BOOKINGS_IN_THE_WAY");
        // Hours that still cover it are fine
        List<Map<String, Object>> shorter = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            shorter.add(Map.of("weekday", day, "start", "11:00", "end", "20:00"));
        }
        assertThat(put("/salon/staff/" + raju + "/hours", Map.of("version", rajuVersion(), "hours", shorter), owner)
                .status()).isEqualTo(200);
    }

    @Test
    void finishedMessagesAreDeletedAfter90DaysButWaitingOnesStay() {
        book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        jdbc.update("UPDATE notification_jobs SET status = 'SENT', finished_at = ? WHERE type = 'BOOKING_CONFIRMED'",
                java.sql.Timestamp.from(TUESDAY_10_00.minus(Duration.ofDays(91))));
        int before = count("notification_jobs");
        assertThat(messageCleanup.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs")).isEqualTo(before - 1);
        assertThat(count("notification_jobs WHERE status = 'PENDING'")).isEqualTo(before - 1);
    }

    // ---------- came late, still served: a walk-in added from a missed booking ----------

    /** Her booking at 12:00 (Raju), missed: the job marked it at 12:12. The clock is at 12:20. */
    private UUID missedAtNoon() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:12"));
        autoEnd.runOnce();
        assertThat(status(b)).isEqualTo("NO_SHOW");
        assertThat(count("customer_strikes")).isEqualTo(1);
        CLOCK.set(at("12:20"));
        return b;
    }

    private Reply lateWalkIn(UUID who, UUID booking, UUID staffId, Instant startAt, UUID key) {
        Map<String, Object> body = new HashMap<>();
        body.put("serviceIds", List.of(haircut));
        body.put("staffId", staffId.toString());
        body.put("lateBookingId", booking.toString());
        if (startAt != null) {
            body.put("startAt", startAt.toString());
        }
        return call(HttpMethod.POST, "/salon/walk-ins", body, who, key);
    }

    private Object onTheDay(UUID appointment) {
        return ((List<?>) field(get("/salon/day", owner).body(), "barbers")).stream()
                .flatMap(c -> ((List<?>) field(c, "appointments")).stream())
                .filter(a -> appointment.toString().equals(field(a, "id"))).findFirst().orElseThrow();
    }

    private int told(UUID booking) {
        return count("notification_jobs WHERE ref_id = '" + booking + "' AND type = 'BOOKING_NO_SHOW_UNDONE' AND channel = 'PUSH'");
    }

    private void unchangedMissed(UUID b) {
        assertThat(status(b)).isEqualTo("NO_SHOW");
        assertThat(count("customer_strikes WHERE appointment_id = '" + b + "'")).isEqualTo(1);
        assertThat(told(b)).isZero();
    }

    @Test
    void aWalkInAddedFromAMissedBookingTakesTheMissedMarkAwayForGood() {
        UUID b = missedAtNoon();
        // The owner only opens New walk-in and goes back: nothing changes
        assertThat(get("/salon/walk-ins/options?services=" + haircut, owner).status()).isEqualTo(200);
        unchangedMissed(b);

        Reply added = lateWalkIn(owner, b, raju, null, UUID.randomUUID());
        UUID w = id(added);
        assertThat(field(added.body(), "lateBookingId")).isEqualTo(b.toString());
        assertThat(field(added.body(), "status")).isEqualTo("IN_SERVICE");
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("appointment_events WHERE appointment_id = '" + b + "' AND event = 'CAME_LATE' "
                + "AND detail = 'strike removed'")).isEqualTo(1);
        // Both apps: the stored status and words as installed apps know them, and the new code
        for (Object seen : List.of(get("/bookings/" + b, customer).body(), onTheDay(b))) {
            assertThat(field(seen, "status")).isEqualTo("CANCELLED_BY_SALON");
            assertThat(field(seen, "cancelReason")).isEqualTo("No-show undone");
            assertThat(field(seen, "cancelReasonCode")).isEqualTo("CAME_LATE");
        }
        assertThat(field(onTheDay(w), "lateBookingId")).isEqualTo(b.toString());
        assertThat(field(onTheDay(w), "cancelReasonCode")).isNull();
        // The "Missed booking" message was still waiting: it doesn't go; the new one does, never by SMS
        assertThat(jobs(b)).contains("BOOKING_NO_SHOW:CANCELLED").doesNotContain("BOOKING_NO_SHOW:PENDING");
        assertThat(jdbc.queryForObject("SELECT DISTINCT title || ' / ' || body FROM notification_jobs WHERE ref_id = ? "
                + "AND type = 'BOOKING_NO_SHOW_UNDONE'", String.class, b)).startsWith("Not counted as missed / You came late to ")
                .contains("12:00 PM").endsWith(", and they added you as a walk-in. This booking doesn't count as missed.");
        assertThat(count("notification_jobs WHERE type = 'BOOKING_NO_SHOW_UNDONE' AND channel = 'SMS'")).isZero();
        assertThat(post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner).text()).contains("WRONG_STATUS");

        // The owner's numbers: one visit, at the walk-in's price; no cancellation. Support reads what happened
        CLOCK.set(at("12:55"));
        autoEnd.runOnce();
        Object history = get("/salon/history?from=2026-11-10&to=2026-11-10", owner).body();
        assertThat(field(history, "counts")).isEqualTo(Map.of("COMPLETED", 1));
        assertThat(((Number) field(history, "completedPaise")).longValue()).isEqualTo(15000);
        assertThat((List<?>) field(history, "appointments")).hasSize(2);
        assertThat(supportFacts.about(customer).toString()).contains("came late, added as a walk-in")
                .doesNotContain("cancelled by the salon");
        assertThat(supportVisits.ofCustomer(customer, b).orElseThrow().cancelReasonCode()).isEqualTo("CAME_LATE");
        assertThat(supportVisits.findForTeam(List.of(b)).get(b).cancelReasonCode()).isEqualTo("CAME_LATE");
    }

    @Test
    void theMissedMessageThatWentStaysAndHerPausedBookingEndsAtOnce() {
        UUID first = id(bookWith(customer, raju, at("11:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("11:12"));
        autoEnd.runOnce();
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:12"));
        autoEnd.runOnce();
        // A third strike from before, and the message went already
        UUID old = id(bookWith(customer2, sunil, at("13:00"), List.of(haircut), UUID.randomUUID()));
        jdbc.update("INSERT INTO customer_strikes (id, customer_id, appointment_id, kind, struck_at) VALUES (?, ?, ?, 'NO_SHOW', ?)",
                UUID.randomUUID(), customer, old, java.sql.Timestamp.from(at("10:30")));
        jdbc.update("UPDATE notification_jobs SET status = 'SENT' WHERE ref_id = ? AND type = 'BOOKING_NO_SHOW'", b);
        assertThat(field(book(customer, at("15:00"), List.of(haircut), UUID.randomUUID()).body(), "code")).isEqualTo("BOOKING_BLOCKED");
        CLOCK.set(at("12:20"));
        id(lateWalkIn(owner, b, raju, null, UUID.randomUUID()));
        assertThat(jobs(b)).contains("BOOKING_NO_SHOW:SENT", "BOOKING_NO_SHOW_UNDONE:PENDING");
        assertThat(status(first)).isEqualTo("NO_SHOW");
        id(book(customer, at("15:00"), List.of(haircut), UUID.randomUUID()));   // two strikes left: she may book
    }

    @Test
    void aWalkInKeptForLaterTakesTheMarkAwayNowAndMissingThatOneIsNoStrike() {
        UUID b = missedAtNoon();
        UUID w = id(lateWalkIn(owner, b, raju, at("16:00"), UUID.randomUUID()));
        assertThat(status(w)).isEqualTo("CONFIRMED");
        assertThat(count("customer_strikes")).isZero();
        CLOCK.set(at("16:12"));
        autoEnd.runOnce();
        assertThat(status(w)).isEqualTo("NO_SHOW");
        assertThat(count("customer_strikes")).isZero();
        assertThat(field(get("/bookings/" + b, customer).body(), "cancelReasonCode")).isEqualTo("CAME_LATE");
        assertThat(told(b)).isEqualTo(1);
    }

    /** She leaves before her turn, or it was the wrong booking: she did come, as far as the mark goes. */
    @Test
    void cancellingTheWalkInDoesNotBringTheMissedMarkBack() {
        UUID b = missedAtNoon();
        UUID inChair = id(lateWalkIn(owner, b, raju, null, UUID.randomUUID()));
        CLOCK.set(at("12:25"));
        assertThat(post("/salon/appointments/" + inChair + "/cancel", Map.of("reason", "Wrong booking"), owner).status()).isEqualTo(200);
        autoEnd.runOnce();
        assertThat(status(b)).isEqualTo("CANCELLED_BY_SALON");
        assertThat(field(get("/bookings/" + b, customer).body(), "cancelReasonCode")).isEqualTo("CAME_LATE");
        assertThat(count("customer_strikes")).isZero();
        assertThat(told(b)).isEqualTo(1);
        // She does come after all: linked once already, so an ordinary walk-in, without a second message
        Reply again = lateWalkIn(owner, b, raju, null, UUID.randomUUID());
        id(again);
        assertThat(field(again.body(), "lateBookingId")).isNull();
        assertThat(told(b)).isEqualTo(1);
    }

    @Test
    void anOrdinaryWalkInLeavesTheMissedMark() {
        UUID b = missedAtNoon();
        Reply w = walkIn(owner, List.of(haircut), raju, UUID.randomUUID());   // an older partner app, or the owner wants it to stay
        id(w);
        assertThat(field(w.body(), "lateBookingId")).isNull();
        unchangedMissed(b);
        // Before this was live: "Undo no-show" as ever, with its own code
        Reply undone = post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner);
        assertThat(field(undone.body(), "cancelReasonCode")).isEqualTo("NO_SHOW_UNDONE");
        assertThat(field(get("/salon/history?from=2026-11-10&to=2026-11-10", owner).body(), "counts"))
                .isEqualTo(Map.of("CANCELLED_BY_SALON", 1, "IN_SERVICE", 1));
    }

    @Test
    void staffWithWalkInAccessMayDoItForTheirOwnBookingsOnly() {
        UUID b = missedAtNoon();
        UUID sunilUser = linkBarber(sunil, "9000000202");
        assertThat(field(lateWalkIn(sunilUser, b, sunil, null, UUID.randomUUID()).body(), "code")).isEqualTo("WALK_INS_NOT_ALLOWED");
        unchangedMissed(b);
        put("/salon/members/" + sunilUser + "/walk-in-access", Map.of("allowed", true), owner);
        assertThat(post("/salon/appointments/" + b + "/undo-no-show", Map.of(), sunilUser).status()).isEqualTo(403);
        // Raju's booking: Sunil sees it, but doesn't act for Raju. She is there, so the walk-in is added, and nothing else
        Reply notHis = lateWalkIn(sunilUser, b, sunil, null, UUID.randomUUID());
        id(notHis);
        assertThat(field(notHis.body(), "lateBookingId")).isNull();
        unchangedMissed(b);
        // Raju's own
        UUID rajuUser = linkBarber(raju, "9000000201");
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", true), owner);
        Reply w = lateWalkIn(rajuUser, b, raju, null, UUID.randomUUID());
        id(w);
        assertThat(field(w.body(), "lateBookingId")).isEqualTo(b.toString());
        assertThat(count("customer_strikes")).isZero();
        // He takes it back within its first 15 minutes: the owner hears of it
        CLOCK.set(at("12:25"));
        assertThat(post("/salon/appointments/" + id(w) + "/cancel", Map.of("reason", "By mistake"), rajuUser).status()).isEqualTo(200);
        assertThat(count("notification_jobs WHERE user_id = '" + owner + "' AND type = 'SALON_WALK_IN_CANCELLED'")).isPositive();
    }

    @Test
    void aBookingThatCantBeTakenBackLeavesOnlyTheWalkIn() {
        UUID b = missedAtNoon();
        // Another salon's missed booking, a number of nobody's, a walk-in, a booking still to come
        UUID otherOwner = person("9000000002");
        UUID otherSalon = UUID.randomUUID();
        TestData.salon(jdbc, otherSalon, otherOwner);
        UUID theirs = id(bookWith(customer2, sunil, at("18:00"), List.of(haircut), UUID.randomUUID()));
        UUID ahead = id(bookWith(customer2, sunil, at("19:00"), List.of(haircut), UUID.randomUUID()));
        UUID theirBarber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Imran', true, 0, now(), now())", theirBarber, otherSalon);
        jdbc.update("UPDATE appointments SET shop_id = ?, staff_id = ?, status = 'NO_SHOW', starts_at = ?, ends_at = ? WHERE id = ?",
                otherSalon, theirBarber,
                java.sql.Timestamp.from(at("11:00")), java.sql.Timestamp.from(at("11:30")), theirs);
        UUID guest = id(walkIn(owner, List.of(haircut), sunil, UUID.randomUUID()));
        int i = 0;
        for (UUID not : List.of(theirs, UUID.randomUUID(), guest, ahead)) {
            Reply w = lateWalkIn(owner, not, raju, at("13:00").plus(Duration.ofMinutes(30L * i++)), UUID.randomUUID());
            id(w);
            assertThat(field(w.body(), "lateBookingId")).isNull();
        }
        assertThat(status(theirs)).isEqualTo("NO_SHOW");
        assertThat(status(ahead)).isEqualTo("CONFIRMED");
        assertThat(status(guest)).isEqualTo("IN_SERVICE");
        unchangedMissed(b);
        // Undone already; and older than 24 hours
        post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner);
        Reply w = lateWalkIn(owner, b, raju, at("16:00"), UUID.randomUUID());
        id(w);
        assertThat(field(w.body(), "lateBookingId")).isNull();
        assertThat(field(get("/bookings/" + b, customer).body(), "cancelReasonCode")).isEqualTo("NO_SHOW_UNDONE");
        assertThat(told(b)).isEqualTo(1);
        CLOCK.set(at("19:12"));
        autoEnd.runOnce();
        CLOCK.set(at("19:01").plus(Duration.ofDays(1)));
        Reply tooOld = lateWalkIn(owner, ahead, raju, null, UUID.randomUUID());
        id(tooOld);
        assertThat(field(tooOld.body(), "lateBookingId")).isNull();
        unchangedMissed(ahead);
    }

    @Test
    void aWalkInThatFailsTakesNothingAway() {
        UUID b = missedAtNoon();
        id(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()));
        Reply busy = lateWalkIn(owner, b, raju, null, UUID.randomUUID());
        assertThat(field(busy.body(), "code")).isEqualTo("BARBER_BUSY");
        unchangedMissed(b);
        assertThat(jobs(b)).contains("BOOKING_NO_SHOW:PENDING");
        assertThat(count("appointment_events WHERE event = 'CAME_LATE'")).isZero();
        assertThat(field(lateWalkIn(owner, b, sunil, null, UUID.randomUUID()).body(), "lateBookingId")).isEqualTo(b.toString());
    }

    @Test
    void theSameTapTwiceAddsOneWalkInAndTellsHerOnce() throws Exception {
        UUID b = missedAtNoon();
        UUID key = UUID.randomUUID();
        Future<Reply> one = background(() -> lateWalkIn(owner, b, raju, null, key));
        Reply two = lateWalkIn(owner, b, raju, null, key);
        assertThat(id(one.get(20, TimeUnit.SECONDS))).isEqualTo(id(two));
        assertThat(field(one.get().body(), "lateBookingId")).isEqualTo(b.toString());
        assertThat(field(two.body(), "lateBookingId")).isEqualTo(b.toString());
        assertThat(count("appointments WHERE kind = 'WALK_IN'")).isEqualTo(1);
        assertThat(told(b)).isEqualTo(1);
    }

    @Test
    void twoPeopleAtOnceLinkItOnceAndUndoingItMeanwhileIsOneOfTheTwo() throws Exception {
        UUID b = missedAtNoon();
        UUID helper = addHelper("9000000301");
        put("/salon/members/" + helper + "/walk-in-access", Map.of("allowed", true), owner);
        Future<Reply> hers = background(() -> lateWalkIn(helper, b, sunil, null, UUID.randomUUID()));
        Reply his = lateWalkIn(owner, b, raju, null, UUID.randomUUID());
        id(his);
        id(hers.get(20, TimeUnit.SECONDS));
        assertThat(count("appointments WHERE late_booking_id = '" + b + "'")).isEqualTo(1);
        assertThat(count("appointment_events WHERE appointment_id = '" + b + "' AND event = 'CAME_LATE'")).isEqualTo(1);
        assertThat(told(b)).isEqualTo(1);

        // "Undo no-show" first, the walk-in waiting for the booking's row: added, the undo stands
        UUID b2 = id(bookWith(customer2, raju, at("14:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("14:12"));
        autoEnd.runOnce();
        try (Held undo = new Held(() -> jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_SALON', "
                + "cancel_reason = 'No-show undone' WHERE id = ?", b2))) {
            Future<Reply> late = background(() -> lateWalkIn(owner, b2, raju, null, UUID.randomUUID()));
            waitUntilBlocked("SELECT");
            undo.commit();
            Reply w = late.get(20, TimeUnit.SECONDS);
            id(w);
            assertThat(field(w.body(), "lateBookingId")).isNull();
        }
        assertThat(field(get("/bookings/" + b2, customer2).body(), "cancelReasonCode")).isEqualTo("NO_SHOW_UNDONE");
        assertThat(told(b2)).isZero();
    }

    /** The 10 minutes are over, the job hasn't marked it yet (it runs each minute): no mark, no strike, and Raju is free. */
    @Test
    void aBookingAboutToBeMarkedMissedCountsAsCameLateToo() {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:10"));
        // Its reminder and the like may still wait (nothing was sent here), and an earlier time offered to her
        assertThat(jobs(b)).anyMatch(j -> j.endsWith(":PENDING"));
        assertThat(count("notification_jobs WHERE ref_id = '" + b + "' AND type = 'BOOKING_REMINDER' AND status = 'PENDING'"))
                .isPositive();
        Reply w = lateWalkIn(owner, b, raju, null, UUID.randomUUID());
        id(w);
        assertThat(field(w.body(), "lateBookingId")).isEqualTo(b.toString());
        autoEnd.runOnce();
        assertThat(status(b)).isEqualTo("CANCELLED_BY_SALON");
        assertThat(field(get("/bookings/" + b, customer).body(), "cancelReasonCode")).isEqualTo("CAME_LATE");
        assertThat(count("customer_strikes")).isZero();
        assertThat(jobs(b)).noneMatch(j -> j.startsWith("BOOKING_NO_SHOW:"));
        assertThat(jdbc.queryForList("SELECT DISTINCT type FROM notification_jobs WHERE ref_id = ? AND status = 'PENDING'",
                String.class, b)).as("only the new message still goes").containsExactly("BOOKING_NO_SHOW_UNDONE");
        assertThat(told(b)).isEqualTo(1);
    }

    /** While the job marks it, the walk-in waits for the booking's row, then takes the fresh mark and strike away. */
    @Test
    void aWalkInWaitsForTheJobMarkingTheBookingMissed() throws Exception {
        UUID b = id(bookWith(customer, raju, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:12"));
        try (Held job = new Held(() -> {
            jdbc.update("UPDATE appointments SET status = 'NO_SHOW' WHERE id = ?", b);
            jdbc.update("INSERT INTO customer_strikes (id, customer_id, appointment_id, kind, struck_at) VALUES (?, ?, ?, 'NO_SHOW', ?)",
                    UUID.randomUUID(), customer, b, java.sql.Timestamp.from(at("12:00")));
        })) {
            Future<Reply> late = background(() -> lateWalkIn(owner, b, raju, null, UUID.randomUUID()));
            waitUntilBlocked("SELECT");
            job.commit();
            Reply w = late.get(20, TimeUnit.SECONDS);
            id(w);
            assertThat(field(w.body(), "lateBookingId")).isEqualTo(b.toString());
        }
        assertThat(status(b)).isEqualTo("CANCELLED_BY_SALON");
        assertThat(count("customer_strikes")).isZero();
    }

    @Test
    void theOwnersHistoryCountsTheDayAndWhatWasDone() {
        id(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()));   // 10:00-10:30, ₹150
        UUID missed = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:15"));
        autoEnd.runOnce();   // the walk-in completes, the booking becomes a no-show
        Reply h = get("/salon/history?from=2026-11-10&to=2026-11-10", owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        assertThat(field(h.body(), "counts")).isEqualTo(Map.of("COMPLETED", 1, "NO_SHOW", 1));
        assertThat(((Number) field(h.body(), "completedPaise")).longValue()).isEqualTo(15000);
        List<?> list = (List<?>) field(h.body(), "appointments");
        assertThat(field(list.get(0), "id")).isEqualTo(missed.toString());   // latest first
        assertThat(get("/salon/history?from=2026-10-01&to=2026-11-10", owner).status()).isEqualTo(400);
        UUID rajuUser = linkBarber(raju, "9000000201");
        assertThat(get("/salon/history?from=2026-11-10&to=2026-11-10", rajuUser).status()).isEqualTo(403);
    }

    // ---------- helpers ----------

    // ---------- partner gaps (fixed after the partner app's reviews) ----------

    @Test
    void aWalkInAddedToTheWrongBarberCanBeMovedOrCancelledAndADoneOneFinishedEarly() {
        UUID first = id(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()));   // Raju 10:00-10:30, in the chair
        CLOCK.set(at("10:05"));
        // Given to Sunil: the rest of the visit is with him from now, and Raju is free
        Reply moved = post("/salon/appointments/" + first + "/reassign", Map.of("staffId", sunil.toString()), owner);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(field(moved.body(), "status")).isEqualTo("IN_SERVICE");
        assertThat(field(moved.body(), "startsAt")).isEqualTo(at("10:05").toString());
        assertThat(field(moved.body(), "endsAt")).isEqualTo(at("10:30").toString());
        assertThat(staffOf(first)).isEqualTo(sunil);
        assertThat(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()).status()).isEqualTo(201);

        // Added by mistake: cancelled while in the chair, with a reason; Sunil is free again
        Reply cancelled = post("/salon/appointments/" + first + "/cancel", Map.of("reason", "Added twice"), owner);
        assertThat(field(cancelled.body(), "status")).as(cancelled.text()).isEqualTo("CANCELLED_BY_SALON");
        assertThat(field(cancelled.body(), "cancelReason")).isEqualTo("Added twice");
        UUID next = id(walkIn(owner, List.of(haircut), sunil, UUID.randomUUID()));   // Sunil 10:05-10:35
        CLOCK.set(at("10:21"));
        Reply tooLong = post("/salon/appointments/" + next + "/cancel", Map.of("reason", "Mistake"), owner);
        assertThat(field(field(tooLong.body(), "details"), "reason")).as(tooLong.text()).isEqualTo("IN_CHAIR_TOO_LONG");
        CLOCK.set(at("10:20"));

        // Done early: finished now, and the rest of his time is free
        CLOCK.set(at("10:20"));
        Reply done = post("/salon/appointments/" + next + "/finish", Map.of(), owner);
        assertThat(field(done.body(), "status")).as(done.text()).isEqualTo("COMPLETED");
        assertThat(field(done.body(), "endsAt")).isEqualTo(at("10:20").toString());
        assertThat(walkIn(owner, List.of(haircut), sunil, UUID.randomUUID()).status()).isEqualTo(201);
        assertThat(field(post("/salon/appointments/" + next + "/finish", Map.of(), owner).body(), "details"))
                .isEqualTo(Map.of("reason", "CHANGED", "status", "COMPLETED"));
        // A booking that hasn't started can't be "finished"
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        assertThat(field(post("/salon/appointments/" + b + "/finish", Map.of(), owner).body(), "code"))
                .isEqualTo("WRONG_STATUS");
    }

    @Test
    void aBarberWhoAddedAWalkInToTheWrongBarberCanFixItAndTheOwnerIsTold() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", true), owner);
        UUID wrong = id(walkIn(rajuUser, List.of(haircut), sunil, UUID.randomUUID()));   // meant for himself
        UUID other = id(walkIn(owner, List.of(beard), raju, UUID.randomUUID()));
        // He can't touch walk-ins someone else added, even ones he can see
        assertThat(post("/salon/appointments/" + other + "/cancel", Map.of("reason", "Mine"), rajuUser).status())
                .isEqualTo(403);
        CLOCK.set(at("10:02"));
        Reply moved = post("/salon/appointments/" + wrong + "/reassign", Map.of("staffId", raju.toString()), rajuUser);
        assertThat(moved.status()).as(moved.text()).isEqualTo(409);   // Raju is busy with the beard trim until 10:15
        CLOCK.set(at("10:16"));
        Reply cancelled = post("/salon/appointments/" + wrong + "/cancel", Map.of("reason", "Wrong barber"), rajuUser);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(409);   // over 15 minutes in the chair
        assertThat(field(field(cancelled.body(), "details"), "reason")).isEqualTo("IN_CHAIR_TOO_LONG");
        CLOCK.set(at("10:10"));
        assertThat(post("/salon/appointments/" + wrong + "/cancel", Map.of("reason", "Wrong barber"), rajuUser).status())
                .isEqualTo(200);
        assertThat(count("notification_jobs WHERE type = 'SALON_WALK_IN_CANCELLED' AND user_id = '" + owner + "'"))
                .isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SALON_WALK_IN_CANCELLED' AND channel = 'SMS'")).isZero();
        assertThat(walkIn(owner, List.of(haircut), sunil, UUID.randomUUID()).status()).isEqualTo(201);   // Sunil free
    }

    @Test
    void aBarberCanFinishAWalkInHeAddedOnlyWhileHeStillHasWalkInAccessAndTheChairsBarberIsTold() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        UUID sunilUser = linkBarber(sunil, "9000000202");
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", true), owner);
        UUID first = id(walkIn(rajuUser, List.of(haircut), sunil, UUID.randomUUID()));   // in Sunil's chair
        CLOCK.set(at("10:05"));
        Reply done = post("/salon/appointments/" + first + "/finish", Map.of(), rajuUser);
        assertThat(field(done.body(), "status")).as(done.text()).isEqualTo("COMPLETED");

        UUID second = id(walkIn(rajuUser, List.of(haircut), sunil, UUID.randomUUID()));
        UUID own = id(walkIn(rajuUser, List.of(haircut), raju, UUID.randomUUID()));
        // Someone else's walk-in on another column isn't his, even with walk-in access
        jdbc.update("UPDATE appointments SET created_by = ? WHERE id = ?", owner, second);
        assertThat(post("/salon/appointments/" + second + "/finish", Map.of(), rajuUser).status()).isEqualTo(404);
        jdbc.update("UPDATE appointments SET created_by = ? WHERE id = ?", rajuUser, second);
        jdbc.update("DELETE FROM notification_jobs");

        // Walk-in access taken away: what he added is no longer his to fix, nor shown as his
        put("/salon/members/" + rajuUser + "/walk-in-access", Map.of("allowed", false), owner);
        CLOCK.set(at("10:08"));
        assertThat(post("/salon/appointments/" + second + "/finish", Map.of(), rajuUser).status()).isEqualTo(404);
        assertThat(post("/salon/appointments/" + second + "/cancel", Map.of("reason", "Mistake"), rajuUser).status())
                .isEqualTo(404);   // another barber's column: he no longer sees it
        assertThat(post("/salon/appointments/" + own + "/cancel", Map.of("reason", "Mistake"), rajuUser).status())
                .isEqualTo(403);   // his own column, but cancelling is for whoever may add walk-ins
        assertThat(get("/salon/day?date=2026-11-10", rajuUser).text()).doesNotContain("\"addedByMe\":true");
        assertThat(status(second)).isEqualTo("IN_SERVICE");
        assertThat(status(own)).isEqualTo("IN_SERVICE");
        // The owner cancels it: Sunil, whose chair it was in, is told in the app
        assertThat(post("/salon/appointments/" + second + "/cancel", Map.of("reason", "Mistake"), owner).status())
                .isEqualTo(200);
        assertThat(count("notification_jobs WHERE type = 'SALON_WALK_IN_CANCELLED' AND channel = 'PUSH' AND user_id = '"
                + sunilUser + "'")).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SALON_WALK_IN_CANCELLED' AND user_id = '" + owner + "'"))
                .isZero();   // not the one who did it

        // A barber who cancels one in his own chair isn't told about it himself
        put("/salon/members/" + sunilUser + "/walk-in-access", Map.of("allowed", true), owner);
        CLOCK.set(at("10:10"));
        UUID his = id(walkIn(sunilUser, List.of(haircut), sunil, UUID.randomUUID()));
        assertThat(post("/salon/appointments/" + his + "/cancel", Map.of("reason", "Mistake"), sunilUser).status())
                .isEqualTo(200);
        assertThat(count("notification_jobs WHERE type = 'SALON_WALK_IN_CANCELLED' AND user_id = '" + sunilUser + "'"))
                .isEqualTo(1);   // only the one the owner cancelled
    }

    @Test
    void aBarberCantRemoveHisOwnBreakOnceItHasStarted() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        assertThat(post("/salon/staff/" + raju + "/blocks", block("BREAK", "11:00", "11:30"), rajuUser).status())
                .isEqualTo(201);
        UUID hisBreak = jdbc.queryForObject("SELECT id FROM appointments WHERE kind = 'BLOCK' AND created_by = ?",
                UUID.class, rajuUser);
        CLOCK.set(at("11:00"));
        Reply started = delete("/salon/staff/" + raju + "/blocks/" + hisBreak, rajuUser);
        assertThat(field(started.body(), "code")).as(started.text()).isEqualTo("WRONG_STATUS");
        assertThat(field(field(started.body(), "details"), "reason")).isEqualTo("STARTED");
        // The owner still can
        assertThat(delete("/salon/staff/" + raju + "/blocks/" + hisBreak, owner).status()).isEqualTo(204);
    }

    @Test
    void movingAWalkInToAnotherBarberDoesntRestartItsFifteenMinutesToCancel() {
        UUID w = id(walkIn(owner, List.of(haircut), raju, UUID.randomUUID()));   // in Raju's chair from 10:00
        CLOCK.set(at("10:14"));
        assertThat(post("/salon/appointments/" + w + "/reassign", Map.of("staffId", sunil.toString()), owner).status())
                .isEqualTo(200);
        CLOCK.set(at("10:16"));   // 2 minutes with Sunil, 16 in the salon's chair
        Reply late = post("/salon/appointments/" + w + "/cancel", Map.of("reason", "Mistake"), owner);
        assertThat(field(field(late.body(), "details"), "reason")).as(late.text()).isEqualTo("IN_CHAIR_TOO_LONG");
    }

    @Test
    void aBookingStartedLateRunsItsFullLengthWhenTheBarberIsFree() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));   // 12:00-12:30
        CLOCK.set(at("12:09"));
        Reply started = start(b, Map.of("withoutCode", true), owner);
        assertThat(field(started.body(), "endsAt")).as(started.text()).isEqualTo(at("12:39").toString());
        // Another one, with the next booking right after it: it keeps its planned end
        UUID c1 = id(book(customer2, at("13:00"), List.of(haircut), UUID.randomUUID()));
        UUID barber = staffOf(c1);
        insertWalkIn(barber, "13:30", 30);
        CLOCK.set(at("13:09"));
        Reply late = start(c1, Map.of("withoutCode", true), owner);
        assertThat(field(late.body(), "endsAt")).as(late.text()).isEqualTo(at("13:30").toString());
    }

    @Test
    void startingEarlyHoldsTheBarberFromNowAndWaitsForTheCustomerBeforeIt() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));   // Raju 12:00-12:30
        UUID onRaju = staffOf(b);
        insertWalkIn(onRaju, "11:30", 20);   // someone in his chair 11:30-11:50
        CLOCK.set(at("11:46"));
        Reply busy = start(b, Map.of("withoutCode", true), owner);
        assertThat(field(busy.body(), "code")).as(busy.text()).isEqualTo("BARBER_BUSY");
        assertThat(field(field(busy.body(), "details"), "reason")).isEqualTo("STILL_BUSY");
        assertThat(status(b)).isEqualTo("CONFIRMED");

        CLOCK.set(at("11:52"));
        Reply started = start(b, Map.of("withoutCode", true), owner);
        assertThat(field(started.body(), "status")).as(started.text()).isEqualTo("IN_SERVICE");
        assertThat(field(started.body(), "startsAt")).isEqualTo(at("11:52").toString());
        assertThat(field(started.body(), "endsAt")).isEqualTo(at("12:22").toString());
        // His time from 11:52 is taken: a walk-in can't squeeze in before the booking's old start
        Reply squeeze = walkIn(owner, List.of(beard), onRaju, UUID.randomUUID());
        assertThat(field(squeeze.body(), "code")).as(squeeze.text()).isEqualTo("BARBER_BUSY");
        assertThat(count("appointment_events WHERE event = 'STARTED' AND detail = 'without code, early'")).isEqualTo(1);
    }

    @Test
    void refusalsSayWhyInTheirDetails() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("11:40"));
        Reply early = start(b, Map.of("withoutCode", true), owner);
        assertThat(field(field(early.body(), "details"), "reason")).isEqualTo("TOO_EARLY");
        assertThat(field(field(early.body(), "details"), "startFrom")).isEqualTo(at("11:45").toString());
        CLOCK.set(at("12:10"));
        Reply late = start(b, Map.of("withoutCode", true), owner);
        assertThat(field(field(late.body(), "details"), "reason")).isEqualTo("HELD_OVER");
        assertThat(field(field(late.body(), "details"), "heldUntil")).isEqualTo(at("12:10").toString());
        post("/salon/appointments/" + b + "/no-show", Map.of(), owner);
        CLOCK.set(at("12:00").plus(Duration.ofHours(25)));
        Reply tooLate = post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner);
        assertThat(field(field(tooLate.body(), "details"), "reason")).as(tooLate.text()).isEqualTo("TOO_LATE");
    }

    @Test
    void aBarberIsToldWhenHisBookingIsGivenAwayAndKnowsWhichColumnIsHis() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        UUID sunilUser = linkBarber(sunil, "9000000202");
        assertThat(field(get("/salon/day?date=2026-11-10", rajuUser).body(), "myStaffId")).isEqualTo(raju.toString());
        assertThat(field(get("/salon/day?date=2026-11-10", owner).body(), "myStaffId")).isNull();

        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        UUID from = staffOf(b);
        UUID to = from.equals(raju) ? sunil : raju;
        UUID fromUser = from.equals(raju) ? rajuUser : sunilUser;
        UUID toUser = from.equals(raju) ? sunilUser : rajuUser;
        jdbc.update("DELETE FROM notification_jobs");
        assertThat(post("/salon/appointments/" + b + "/reassign", Map.of("staffId", to.toString()), owner).status())
                .isEqualTo(200);
        assertThat(count("notification_jobs WHERE type = 'SALON_BOOKING_REASSIGNED' AND channel = 'PUSH' AND user_id IN ('"
                + fromUser + "', '" + toUser + "')")).isEqualTo(2);
        assertThat(count("notification_jobs WHERE type = 'SALON_BOOKING_REASSIGNED' AND user_id = '" + owner + "'"))
                .isZero();   // not the one who did it
        assertThat(count("notification_jobs WHERE type = 'BOOKING_BARBER_CHANGED' AND channel = 'SMS'")).isZero();
        assertThat(jobs(b)).contains("BOOKING_BARBER_CHANGED:PENDING");

        // The old barber, still looking at it, is told it went to someone else (not "no such appointment")
        CLOCK.set(at("11:50"));
        Reply gone = start(b, Map.of("withoutCode", true), fromUser);
        assertThat(field(gone.body(), "code")).as(gone.text()).isEqualTo("WRONG_STATUS");
        assertThat(field(field(gone.body(), "details"), "reason")).isEqualTo("REASSIGNED");

        // Cancelled by the salon: the barber it is with is told too
        assertThat(post("/salon/appointments/" + b + "/cancel", Map.of("reason", "Power cut"), owner).status())
                .isEqualTo(200);
        assertThat(count("notification_jobs WHERE type = 'SALON_CANCELLED_BY_SALON' AND user_id = '" + toUser + "'"))
                .isEqualTo(1);
    }

    @Test
    void helpersGetTheSalonsMessagesInTheAppButNoSms() {
        UUID helper = person("9000000002");
        TestData.member(jdbc, salon, helper, "HELPER");
        book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(count("notification_jobs WHERE type = 'SALON_NEW_BOOKING' AND user_id = '" + helper
                + "' AND channel = 'PUSH'")).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'SALON_NEW_BOOKING' AND user_id = '" + helper
                + "' AND channel = 'SMS'")).isZero();

        // Removed: his salon messages are hidden from his list at once, and deleted in the background
        assertThat(delete("/shops/me/helpers/" + helper, owner).status()).isEqualTo(200);
        assertThat((List<?>) field(get("/me/notifications?app=partner", helper).body(), "items")).isEmpty();
        assertThat(field(get("/me/notifications/unread-count?app=partner", helper).body(), "unread")).isEqualTo(0);
        assertThat(purges.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE user_id = '" + helper + "'")).isZero();
        assertThat(count("salon_message_purges")).isZero();
        assertThat(count("notification_jobs WHERE type = 'SALON_NEW_BOOKING' AND user_id = '" + owner + "'"))
                .isPositive();
    }

    @Test
    void aBarbersOwnBreaksAreShortAndSoonAndHeCantRemoveTheOwnersBreak() {
        UUID rajuUser = linkBarber(raju, "9000000201");
        Reply longBreak = post("/salon/staff/" + raju + "/blocks", block("BREAK", "11:00", "16:00"), rajuUser);
        assertThat(field(longBreak.body(), "code")).as(longBreak.text()).isEqualTo("VALIDATION_FAILED");
        Map<String, Object> farAhead = Map.of("type", "BREAK", "startAt", at("15:00").plus(Duration.ofDays(3)).toString(),
                "endAt", at("15:30").plus(Duration.ofDays(3)).toString());
        assertThat(field(post("/salon/staff/" + raju + "/blocks", farAhead, rajuUser).body(), "code"))
                .isEqualTo("VALIDATION_FAILED");
        Map<String, Object> tomorrow = Map.of("type", "BREAK", "startAt", at("15:00").plus(Duration.ofDays(1)).toString(),
                "endAt", at("16:00").plus(Duration.ofDays(1)).toString());
        assertThat(post("/salon/staff/" + raju + "/blocks", tomorrow, rajuUser).status()).isEqualTo(201);
        // At most 4 hours of his own breaks a day: 3 more hours tomorrow fit, a further minute doesn't
        Map<String, Object> more = Map.of("type", "BREAK", "startAt", at("17:00").plus(Duration.ofDays(1)).toString(),
                "endAt", at("20:00").plus(Duration.ofDays(1)).toString());
        assertThat(post("/salon/staff/" + raju + "/blocks", more, rajuUser).status()).isEqualTo(201);
        Map<String, Object> over = Map.of("type", "BREAK", "startAt", at("20:00").plus(Duration.ofDays(1)).toString(),
                "endAt", at("20:15").plus(Duration.ofDays(1)).toString());
        Reply capped = post("/salon/staff/" + raju + "/blocks", over, rajuUser);
        assertThat(field(capped.body(), "code")).as(capped.text()).isEqualTo("VALIDATION_FAILED");
        assertThat(capped.text()).contains("240 minutes used");
        // The owner can still give a long break
        assertThat(post("/salon/staff/" + raju + "/blocks", block("BREAK", "11:00", "16:00"), owner).status())
                .isEqualTo(201);

        UUID ownersBreak = jdbc.queryForObject("SELECT id FROM appointments WHERE kind = 'BLOCK' AND created_by = ?",
                UUID.class, owner);
        Reply refused = delete("/salon/staff/" + raju + "/blocks/" + ownersBreak, rajuUser);
        assertThat(field(refused.body(), "code")).as(refused.text()).isEqualTo("NOT_ALLOWED");
        UUID hisBreak = jdbc.queryForList("SELECT id FROM appointments WHERE kind = 'BLOCK' AND created_by = ?",
                UUID.class, rajuUser).get(0);
        assertThat(get("/salon/day?date=2026-11-11", rajuUser).text()).contains("\"addedByMe\":true");
        assertThat(delete("/salon/staff/" + raju + "/blocks/" + hisBreak, rajuUser).status()).isEqualTo(204);

        // Sign-in removed: his salon messages go too
        java.sql.Timestamp sentAt = java.sql.Timestamp.from(CLOCK.instant().minusSeconds(60));   // the app's clock
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, status, attempts, "
                + "send_at, next_try_at, created_at) VALUES (gen_random_uuid(), ?, 'PUSH', 'SALON_NEW_BOOKING', 't', "
                + "'b', 'SENT', 1, ?, ?, ?)", rajuUser, sentAt, sentAt, sentAt);
        assertThat(delete("/salon/staff/" + raju + "/login", owner).status()).isEqualTo(200);
        assertThat((List<?>) field(get("/me/notifications?app=partner", rajuUser).body(), "items")).isEmpty();
        purges.runOnce();
        assertThat(count("notification_jobs WHERE user_id = '" + rajuUser + "'")).isZero();
    }

    @Test
    void undoingANoShowTellsTheCustomerItNoLongerCounts() {
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:15"));
        post("/salon/appointments/" + b + "/no-show", Map.of(), owner);
        assertThat(post("/salon/appointments/" + b + "/undo-no-show", Map.of(), owner).status()).isEqualTo(200);
        assertThat(jobs(b)).contains("BOOKING_NO_SHOW_UNDONE:PENDING");
        assertThat(count("notification_jobs WHERE type = 'BOOKING_NO_SHOW_UNDONE' AND channel = 'SMS'")).isZero();
    }

    @Test
    void aSuspensionAlsoCancelsBookingsWhoseCustomerMayStillArrive() {
        UUID admin = person("9000000999");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        UUID b = id(book(customer, at("12:00"), List.of(haircut), UUID.randomUUID()));
        CLOCK.set(at("12:05"));   // started 5 minutes ago, still held until 12:10
        Reply suspended = post("/admin/shops/" + salon + "/suspend", Map.of("version", shopVersion(), "reason",
                "Fake shop"), admin);
        assertThat(suspended.status()).as(suspended.text()).isEqualTo(200);
        assertThat(closings.runOnce()).isEqualTo(1);
        assertThat(status(b)).isEqualTo("CANCELLED_BY_SALON");
        CLOCK.set(at("12:16"));
        assertThat(autoEnd.runOnce()).isZero();
        assertThat(count("customer_strikes")).isZero();   // no no-show strike for a salon that was shut down
    }

    private long shopVersion() {
        Long v = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
        return v == null ? 0 : v;
    }

    /** The salon-side messages queued: "user TYPE body", without the booking number at the end. */
    private List<String> salonNotices() {
        return jdbc.queryForList("SELECT user_id || ' ' || type || ' ' || body FROM notification_jobs "
                + "WHERE ref_id IS NULL AND channel = 'PUSH'", String.class).stream()
                .map(s -> s.replaceAll(" Booking [A-Z0-9]+\\..*$", "")).toList();
    }

    /**
     * The owner gives this barber profile a sign-in: an invitation to the phone, which its holder (made here, as a
     * bare sign-in, if nobody signed in with it yet) accepts. Returns the holder.
     */
    private UUID linkBarber(UUID staffId, String phone) {
        Reply invited = put("/salon/staff/" + staffId + "/login", Map.of("phone", phone), owner);
        assertThat(invited.status()).as(invited.text()).isEqualTo(200);
        return acceptInvite(phone);
    }

    /** The owner invites a helper by phone; its holder (made if needed) accepts. Returns the holder. */
    private UUID addHelper(String phone) {
        Reply invited = post("/shops/me/helpers", Map.of("phone", phone), owner);
        assertThat(invited.status()).as(invited.text()).isEqualTo(202);
        return acceptInvite(phone);
    }

    /** The person with this phone (a bare sign-in if nobody has one) accepts the invitation waiting for it. */
    private UUID acceptInvite(String phone) {
        UUID who = jdbc.query("SELECT id FROM users WHERE phone = ?", (rs, i) -> rs.getObject(1, UUID.class), phone)
                .stream().findFirst().orElseGet(() -> {
                    UUID id = UUID.randomUUID();
                    TestData.bareUser(jdbc, id, phone);
                    return id;
                });
        UUID invite = jdbc.queryForObject("SELECT id FROM shop_invites WHERE to_phone = ? AND status = 'PENDING'",
                UUID.class, phone);
        Reply accepted = post("/me/invites/" + invite + "/accept", Map.of(), who);
        assertThat(accepted.status()).as(accepted.text()).isEqualTo(200);
        return who;
    }

    /**
     * The field team moves the salon (once verified the owner can't: ShopService.update answers ADDRESS_LOCKED), as
     * PATCH /admin/shops/{id}/address does, with its other address fields as they are.
     */
    private Reply moveByFieldTeam(UUID shop, String addressLine) {
        UUID admin = jdbc.queryForList("SELECT id FROM users WHERE phone = '9000000777'", UUID.class).stream()
                .findFirst().orElseGet(() -> {
                    UUID id = person("9000000777");
                    jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", id);
                    return id;
                });
        Map<String, Object> row = jdbc.queryForMap("SELECT version, area, city, pincode, latitude, longitude "
                + "FROM shops WHERE id = ?", shop);
        return patch("/admin/shops/" + shop + "/address", Map.of("version", row.get("version"), "addressLine",
                addressLine, "area", row.get("area"), "city", row.get("city"), "pincode", row.get("pincode"),
                "latitude", row.get("latitude"), "longitude", row.get("longitude")), admin);
    }

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
    }

    private UUID barber(String name, List<UUID> services) {
        Reply added = post("/salon/staff", Map.of("name", name), owner);
        UUID id = id(added);
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", services), owner);
        List<Map<String, Object>> week = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            week.add(Map.of("weekday", day, "start", "10:00", "end", "21:00"));
        }
        put("/salon/staff/" + id + "/hours", Map.of("version", field(s.body(), "version"), "hours", week), owner);
        return id;
    }

    /** Uploads a small real JPEG (its colour depends on seed, so each one is a different file) as the owner. */
    private Reply upload(UUID who, UUID shopId, String purpose, int seed) {
        byte[] bytes = jpeg(64, 48, new java.awt.Color(seed * 37 % 256, seed * 91 % 256, seed * 53 % 256));
        org.springframework.util.MultiValueMap<String, Object> form = new org.springframework.util.LinkedMultiValueMap<>();
        form.add("purpose", purpose);
        form.add("file", new org.springframework.core.io.ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return "photo.jpg";
            }
        });
        return http.post().uri("/files").headers(h -> h.setBearerAuth(shopToken(who, shopId)))
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .exchange((rq, res) -> read(res));
    }

    private static byte[] jpeg(int width, int height, java.awt.Color colour) {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(width, height,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = image.createGraphics();
        g.setColor(colour);
        g.fillRect(0, 0, width, height);
        g.dispose();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(image, "jpeg", out);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private Reply delete(String path, UUID who, UUID shopId) {
        return http.delete().uri(path).headers(h -> h.setBearerAuth(shopToken(who, shopId)))
                .exchange((rq, res) -> read(res));
    }

    /** A token that carries the shop (the files module takes the shop from the token). */
    // ---------- how busy salons are (cards and day buttons) ----------

    @Test
    void theSalonCardSaysHowBusyTodayIsAndWhenTheNextFreeTimeIs() {
        // Empty: many free times, the first start after the 30 minutes' notice
        Object load = load();
        assertThat(field(load, "date")).isEqualTo("2026-11-10");
        assertThat(field(load, "level")).isEqualTo("MANY");
        assertThat(field(load, "nextFree")).isEqualTo(at("10:30").toString());
        assertThat(field(load, "nextFreeTime")).isEqualTo("10:30");

        // Raju busy the whole day: half of the bookable time is taken, which isn't filling fast yet
        insertWalkIn(raju, "10:00", 660);
        assertThat(field(load(), "level")).isEqualTo("MANY");
        // Sunil too from 3 PM: more than three quarters; he is still free at 10:30
        insertWalkIn(sunil, "15:00", 350);
        assertThat(field(load(), "level")).isEqualTo("FILLING");
        assertThat(field(load(), "nextFreeTime")).isEqualTo("10:30");

        // Sunil busy until 20:50: no 30-minute haircut or 45-minute facial fits any more today: full, free tomorrow
        insertWalkIn(sunil, "10:00", 300);
        load = load();
        assertThat(field(load, "date")).isEqualTo("2026-11-10");
        assertThat(field(load, "level")).isEqualTo("FULL");
        assertThat(field(load, "nextFree")).isEqualTo(at("10:00").plus(Duration.ofDays(1)).toString());

        // After closing, the label is about tomorrow
        CLOCK.set(at("21:30"));
        load = load();
        assertThat(field(load, "date")).isEqualTo("2026-11-11");
        assertThat(field(load, "level")).isEqualTo("MANY");
        assertThat(field(load, "nextFreeTime")).isEqualTo("10:00");
    }

    @Test
    void aSalonFullForItsWholeShortBookingWindowSaysFullWithNoNextFreeTime() {
        // Bookings up to tomorrow only; both barbers busy today and tomorrow
        Map<String, Object> settings = new HashMap<>();
        settings.put("maxDaysAhead", 1);
        assertThat(patch("/salon/settings", settings, owner).status()).isEqualTo(200);
        insertWalkIn(raju, "10:00", 660);
        insertWalkIn(sunil, "10:00", 660);
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, "
                + "created_at, updated_at) SELECT gen_random_uuid(), shop_id, staff_id, kind, starts_at + interval '1 day', "
                + "ends_at + interval '1 day', status, created_by, created_at, updated_at FROM appointments "
                + "WHERE shop_id = ? AND kind = 'WALK_IN'", salon);
        Object load = load();
        assertThat(load).as("a full salon keeps its label").isNotNull();
        assertThat(field(load, "date")).isEqualTo("2026-11-10");
        assertThat(field(load, "level")).isEqualTo("FULL");
        assertThat(field(load, "nextFree")).isNull();
    }

    @Test
    void aBookingOrCancelChangesTheLabelAtOnceAndCustomersNeverSeeHowFewBookingsASalonHas() {
        assertThat(field(load(), "level")).isEqualTo("MANY");
        // Leave only Raju's 12:00 haircut-and-beard window free today... then book it
        insertWalkIn(raju, "10:00", 120);
        insertWalkIn(raju, "12:45", 495);
        insertWalkIn(sunil, "10:00", 660);
        assertThat(field(load(), "level")).isEqualTo("FILLING");   // read again: the counter moved
        Reply booked = book(customer, at("12:00"), List.of(haircut, beard), UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        assertThat(field(load(), "level")).isEqualTo("FULL");
        assertThat(post("/bookings/" + id(booked) + "/cancel", null, customer).status()).isEqualTo(200);
        assertThat(field(load(), "level")).isEqualTo("FILLING");
        // Only three levels ever: nothing says "no bookings"
        assertThat(get("/salons?lat=17.466&lng=78.365", customer).text()).doesNotContain("NONE", "EMPTY", "QUIET");
    }

    @Test
    void aSalonWithNobodyWorkingThisWeekHasNoLabelAndAClosedTodayLabelsItsNextWorkingDay() {
        // A festival closure today: the label is about tomorrow
        assertThat(post("/salon/closures", Map.of("date", "2026-11-10"), owner).status())
                .isEqualTo(201);
        Object load = load();
        assertThat(field(load, "date")).isEqualTo("2026-11-11");
        assertThat(field(load, "nextFree")).isEqualTo(at("10:00").plus(Duration.ofDays(1)).toString());
        // No barbers doing any service: no label at all
        jdbc.update("UPDATE salon_staff SET active = false WHERE shop_id = ?", salon);
        assertThat(field(near().get(0), "load")).isNull();
    }

    @Test
    void theFreeTimesAnswerColoursEveryDayOfTheBookingWindowForTheChosenServices() {
        String path = "/salons/" + salon + "/availability?services=" + facial + "&date=2026-11-10";
        List<?> days = (List<?>) field(get(path, customer).body(), "days");
        assertThat(days).hasSize(8);   // today and the 7 days ahead (the default window)
        assertThat(field(days.get(0), "date")).isEqualTo("2026-11-10");
        assertThat(days.stream().map(d -> field(d, "level")).distinct().toList()).containsExactly("MANY");
        // Only Sunil does facials: with him busy today, today is full for a facial, but not for a haircut
        insertWalkIn(sunil, "10:00", 660);
        days = (List<?>) field(get(path, customer).body(), "days");
        assertThat(field(days.get(0), "level")).isEqualTo("FULL");
        assertThat(field(days.get(1), "level")).isEqualTo("MANY");
        insertWalkIn(raju, "15:00", 360);
        List<?> haircutDays = (List<?>) field(get("/salons/" + salon + "/availability?services=" + haircut
                + "&date=2026-11-11", customer).body(), "days");
        assertThat(field(haircutDays.get(0), "level")).isEqualTo("FILLING");
        // After closing, today can't be booked any more: no colour
        CLOCK.set(at("21:30"));
        days = (List<?>) field(get(path, customer).body(), "days");
        assertThat(field(days.get(0), "level")).isNull();
    }

    @Test
    void movingABookingCountsItsOwnTimeAsFreeInTheDayColoursToo() {
        insertWalkIn(sunil, "10:00", 660);
        insertWalkIn(raju, "10:00", 120);
        insertWalkIn(raju, "12:30", 510);
        Reply booked = book(customer, at("12:00"), List.of(haircut), UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        String path = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-11-10";
        assertThat(field(((List<?>) field(get(path, customer).body(), "days")).get(0), "level")).isEqualTo("FULL");
        List<?> moving = (List<?>) field(get(path + "&moving=" + id(booked), customer).body(), "days");
        assertThat(field(moving.get(0), "level")).isEqualTo("FILLING");
    }

    @Test
    void salonsWithoutBarbersOnTheSamePageHaveNoLabelAndOursKeepsItsOwn() {
        for (int i = 0; i < 5; i++) {
            UUID other = UUID.randomUUID();
            TestData.salon(jdbc, other, person("97000001" + String.format("%02d", i)));
            jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", other);
        }
        List<?> page = near();
        assertThat(page).hasSize(6);
        assertThat(page.stream().filter(s -> field(s, "load") != null).map(s -> field(s, "id")).toList())
                .containsExactly(salon.toString());
        assertThat(field(load(), "level")).isEqualTo("MANY");
    }

    private List<?> near() {
        Reply r = get("/salons?lat=17.466&lng=78.365", customer);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (List<?>) r.body();
    }

    /** Our salon's card load. */
    private Object load() {
        return field(near().stream().filter(s -> salon.toString().equals(field(s, "id"))).findFirst().orElseThrow(),
                "load");
    }

    private String shopToken(UUID who, UUID shopId) {
        return jwt.issue(new AuthPrincipal(who, shopId, "OWNER", false), sessions.currentGeneration(who)).token();
    }

    private Reply book(UUID who, Instant start, List<UUID> services, UUID key) {
        Map<String, Object> body = Map.of("salonId", salon.toString(), "serviceIds", services,
                "startAt", start.toString());
        return call(HttpMethod.POST, "/bookings", body, who, key);
    }

    /** As book, with a chosen barber. */
    private Reply bookWith(UUID who, UUID staffId, Instant start, List<UUID> services, UUID key) {
        return call(HttpMethod.POST, "/bookings", Map.of("salonId", salon.toString(), "serviceIds", services,
                "startAt", start.toString(), "staffId", staffId.toString()), who, key);
    }

    private Reply bestAt(UUID staffId, List<UUID> services, UUID who) {
        Object version = jdbc.queryForObject("SELECT version FROM salon_staff WHERE id = ?", Long.class, staffId);
        return put("/salon/staff/" + staffId + "/best-at", Map.of("version", version, "serviceIds", services), who);
    }

    private UUID requestedOf(UUID appointment) {
        return jdbc.queryForObject("SELECT requested_staff_id FROM appointments WHERE id = ?", UUID.class, appointment);
    }

    private Reply walkIn(UUID who, List<UUID> services, UUID staffId, UUID key) {
        Map<String, Object> body = new HashMap<>();
        body.put("serviceIds", services);
        body.put("staffId", staffId.toString());
        return call(HttpMethod.POST, "/salon/walk-ins", body, who, key);
    }

    private Reply start(UUID appointment, Map<String, Object> body, UUID who) {
        return post("/salon/appointments/" + appointment + "/start", body, who);
    }

    private List<String> times(String services) {
        return slots(services, "2026-11-10");
    }

    private List<String> slots(String services, String date) {
        Reply r = get("/salons/" + salon + "/availability?services=" + services + "&date=" + date, customer);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return ((List<?>) field(r.body(), "starts")).stream().map(s -> (String) field(s, "time")).toList();
    }

    /** The free start moments of an availability answer. */
    private static List<String> startAts(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return ((List<?>) field(r.body(), "starts")).stream().map(s -> (String) field(s, "startAt")).toList();
    }

    private static Map<String, Object> block(String type, String from, String to) {
        return Map.of("type", type, "startAt", at(from).toString(), "endAt", at(to).toString());
    }

    private static Map<String, Object> service(String name, int minutes, long paise) {
        return Map.of("name", name, "durationMinutes", minutes, "pricePaise", paise);
    }

    private static Map<String, Object> subscription(String endpoint) {
        return Map.of("endpoint", endpoint, "keys", Map.of("p256dh", P256DH, "auth", DEVICE_A));
    }

    /** A moment on Tuesday 10 Nov 2026, India time. */
    private static Instant at(String hhmm) {
        return java.time.LocalDate.of(2026, 11, 10).atTime(java.time.LocalTime.parse(hhmm))
                .atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant();
    }

    private List<String> jobs(UUID ref) {
        return jdbc.queryForList("SELECT type || ':' || status FROM notification_jobs WHERE ref_id = ? "
                + "AND channel = 'PUSH' ORDER BY created_at, send_at", String.class, ref);
    }

    private String status(UUID appointment) {
        return jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String.class, appointment);
    }

    private UUID staffOf(UUID appointment) {
        return jdbc.queryForObject("SELECT staff_id FROM appointments WHERE id = ?", UUID.class, appointment);
    }

    /** The field team approves with the version it sees in its list. */
    private Reply approve(UUID shopId, UUID admin) {
        Object version = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, shopId);
        return post("/admin/shops/" + shopId + "/approve", Map.of("version", version, "sameOwner", true), admin);
    }

    private long rajuVersion() {
        return ((Number) field(((List<?>) get("/salon/staff", owner).body()).stream()
                .filter(x -> raju.toString().equals(field(x, "id"))).findFirst().orElseThrow(), "version")).longValue();
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    /** Inserts a walk-in row directly (inside a held transaction, to line up a race). */
    private void insertWalkIn(UUID staffId, String time, int minutes) {
        Instant start = at(time);
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, "
                        + "created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, 'CONFIRMED', ?, ?, ?)",
                UUID.randomUUID(), salon, staffId, java.sql.Timestamp.from(start),
                java.sql.Timestamp.from(start.plus(Duration.ofMinutes(minutes))), owner,
                java.sql.Timestamp.from(TUESDAY_10_00), java.sql.Timestamp.from(TUESDAY_10_00));
    }

    private static Future<Reply> background(java.util.concurrent.Callable<Reply> call) {
        ExecutorService one = Executors.newSingleThreadExecutor();
        Future<Reply> f = one.submit(call);
        one.shutdown();
        return f;
    }

    /** Waits (up to 10 s) until some session is waiting for a lock while running this kind of statement. */
    private void waitUntilBlocked(String statement) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = "
                    + "'Lock' AND query ILIKE ?", Integer.class, statement + "%");
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Nothing waited on the held transaction in a " + statement);
    }

    /** Runs SQL in a transaction on its own thread and keeps it open until commit(); close() rolls it back. */
    private final class Held implements AutoCloseable {
        private final CountDownLatch ready = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final ExecutorService thread = Executors.newSingleThreadExecutor();
        private final Future<?> done;

        Held(Runnable sql) throws Exception {
            done = thread.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions)
                    .executeWithoutResult(status -> {
                        sql.run();
                        ready.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            status.setRollbackOnly();   // closed without commit()
                            Thread.currentThread().interrupt();
                        }
                    }));
            if (!ready.await(10, TimeUnit.SECONDS)) {
                thread.shutdownNow();
                throw new AssertionError("The held transaction never started");
            }
        }

        void commit() throws Exception {
            release.countDown();
            done.get(10, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws InterruptedException {
            thread.shutdownNow();   // interrupts the wait: rolled back unless commit() ran
            thread.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    /** Runs two requests at the same moment and returns both replies. */
    private static List<Reply> race(java.util.function.Supplier<Reply> a, java.util.function.Supplier<Reply> b)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<Reply> fa = pool.submit(() -> {
                go.await();
                return a.get();
            });
            Future<Reply> fb = pool.submit(() -> {
                go.await();
                return b.get();
            });
            go.countDown();
            return List.of(fa.get(30, TimeUnit.SECONDS), fb.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * A fresh access token for this person at the test clock's time, like sign-in makes (the shop in it doesn't
     * matter here: the salon module reads the membership from the database).
     */
    private String token(UUID who) {
        Boolean admin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class,
                who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(admin)),
                sessions.currentGeneration(who)).token();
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

    private Reply patch(String path, Object body, UUID who) {
        return call(HttpMethod.PATCH, path, body, who, null);
    }

    private Reply delete(String path, UUID who) {
        return call(HttpMethod.DELETE, path, null, who, null);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who, UUID key) {
        if (path.startsWith("/shops/me") && method != HttpMethod.GET) {
            TestData.unlockEditing(jdbc, redis);   // the code before editing a verified shop: tested in AdminIT
        }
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
        String text = new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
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
