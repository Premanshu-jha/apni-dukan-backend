package in.apnidukan.salon;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.notifications.service.NotificationSendJob;
import in.apnidukan.salon.repo.OfferMessageStore;
import in.apnidukan.salon.service.BirthdayJob;
import in.apnidukan.salon.service.VisitFollowUpJob;
import in.apnidukan.salon.service.WalkInWhatsApp;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.RecordingPushes;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
 * The salons a customer saved (V285) and those whose messages they stopped (V284), end to end against real Postgres and
 * Redis: safe to repeat, two phones at once, both lists paged, a stop while a message waits, what the owner sees, and an
 * account's deletion.
 *
 * "Now" is Wednesday 16 Dec 2026, 12:00 in India. Sharma Hair is on Grow, open every day 10:00-21:00; Ravi does its
 * haircut.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, RecordingPushes.class, MySalonsIntegrationTest.Fakes.class})
class MySalonsIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final AtomicInteger STATEMENTS = new AtomicInteger();
    static final AtomicInteger BOOKINGS = new AtomicInteger();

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
        in.apnidukan.common.context.PaymentsReady paymentsReady() {
            return () -> true;
        }

        /** Counts the statements the requests prepare (as SalonScaleIntegrationTest). */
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
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired PlatformTransactionManager transactions;
    @Autowired List<AccountDeletionListener> deletions;
    @Autowired NotificationSendJob sender;
    @Autowired WalkInWhatsApp queue;
    @Autowired VisitFollowUpJob followUps;
    @Autowired BirthdayJob birthdays;
    @Autowired OfferMessageStore offerMessages;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID ravi;
    UUID asha;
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
        CLOCK.set(NOW);
        RecordingPushes.PUSHED.clear();
        RecordingPushes.failing = false;
        phones = 0;
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = 'Sharma Hair' WHERE id = ?",
                salon);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        haircut = id(post("/salon/services", Map.of("name", "Haircut", "durationMinutes", 30, "pricePaise", 20000,
                "returnAfterDays", 21), owner));
        Reply hours = put("/salon/hours", Map.of("days", week("10:00", "21:00")), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        ravi = barber();
        asha = person();
    }

    // ---------- save ----------

    @Test
    void savingIsSafeToRepeatAndOnlyEverMine() {
        UUID other = otherSalon("Glow Studio");
        assertThat(field(get("/salons/" + salon, asha).body(), "saved")).isEqualTo(false);
        assertThat(save(salon, asha).body()).isEqualTo(Map.of("saved", true, "total", 1));
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(save(other, asha).body()).isEqualTo(Map.of("saved", true, "total", 2));
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(save(salon, asha).body()).as("a double tap").isEqualTo(Map.of("saved", true, "total", 2));
        assertThat(names(saved("", asha))).as("the last saved first; saved again keeps its place")
                .containsExactly("Glow Studio", "Sharma Hair");
        assertThat(field(get("/salons/" + salon, asha).body(), "saved")).isEqualTo(true);

        // Nobody else's
        UUID ben = person();
        assertThat(saved("", ben)).isEqualTo(Map.of("total", 0, "more", false, "salons", List.of()));
        assertThat(field(get("/salons/" + salon, ben).body(), "saved")).isEqualTo(false);
        assertThat(remove(salon, ben).body()).isEqualTo(Map.of("saved", false, "total", 0));
        assertThat(count("salon_saves")).isEqualTo(2);
        assertThat(get("/me/saved-salons", null).status()).isEqualTo(401);

        assertThat(remove(salon, asha).body()).isEqualTo(Map.of("saved", false, "total", 1));
        assertThat(remove(salon, asha).body()).isEqualTo(Map.of("saved", false, "total", 1));
        assertThat(names(saved("", asha))).containsExactly("Glow Studio");
    }

    @Test
    void twoPhonesAtOnceSaveOnceAndNeverPassTheMost() throws Exception {
        assertThat(both(() -> save(salon, asha), () -> save(salon, asha))).containsExactly(200, 200);
        assertThat(count("salon_saves")).isEqualTo(1);
        List<UUID> many = otherSalons(100);
        for (UUID s : many.subList(0, 98)) {
            savedAt(asha, s, NOW);
        }
        // 99 saved: of two more at the same moment, one fits
        assertThat(both(() -> save(many.get(98), asha), () -> save(many.get(99), asha)))
                .containsExactlyInAnyOrder(200, 409);
        assertThat(count("salon_saves")).isEqualTo(100);
        UUID left = jdbc.queryForObject("SELECT id FROM shops s WHERE type = 'SALON' AND NOT EXISTS (SELECT 1 FROM "
                + "salon_saves x WHERE x.shop_id = s.id)", UUID.class);
        Reply full = save(left, asha);
        assertThat(field(full.body(), "code")).isEqualTo("TOO_MANY_SAVED");
        assertThat(field(full.body(), "details")).isEqualTo(Map.of("max", 100));
        assertThat(save(salon, asha).status()).as("one already saved").isEqualTo(200);
        assertThat(remove(salon, asha).status()).isEqualTo(200);
        assertThat(save(left, asha).status()).isEqualTo(200);
    }

    @Test
    void aSavedSalonShowsItsCardAndWhetherItCanBeBooked() {
        UUID paused = otherSalon("Paused");
        UUID lapsed = otherSalon("Lapsed");
        UUID gone = otherSalon("Style Corner");
        for (UUID s : List.of(salon, paused, lapsed, gone)) {
            assertThat(save(s, asha).status()).isEqualTo(200);
            CLOCK.advance(Duration.ofSeconds(1));
        }
        CLOCK.set(NOW);
        Instant until = NOW.plus(Duration.ofHours(3));
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, ?)",
                paused, Timestamp.from(until), owner, Timestamp.from(NOW));
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                + "VALUES (?, ?, ?, now(), now())", lapsed, Timestamp.from(NOW.minus(Duration.ofDays(9))),
                Timestamp.from(NOW.minus(Duration.ofDays(1))));
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", gone);
        UUID brand = UUID.randomUUID();
        jdbc.update("INSERT INTO brands (id, name, name_key, created_at) VALUES (?, 'Sharma', 'sharma', now())", brand);
        jdbc.update("UPDATE shops SET level = 'CITY_BRAND', brand_id = ? WHERE id = ?", brand, salon);
        jdbc.update("INSERT INTO salon_price_groups (shop_id, price_group, follows_until, checked_at) VALUES (?, 3, now(), now()) "
                + "ON CONFLICT (shop_id) DO UPDATE SET price_group = 3", salon);
        jdbc.update("INSERT INTO salon_pages (shop_id, known_for, updated_by, updated_at) VALUES (?, ARRAY[?::uuid], ?, now())", salon,
                haircut, owner);

        Object list = saved("?lat=17.465&lng=78.374", asha);
        assertThat(field(list, "total")).isEqualTo(4);
        List<?> rows = (List<?>) field(list, "salons");
        assertThat(rows.stream().map(r -> field(r, "state")).toList()).isEqualTo(List.of("NOT_ON_CLOZEST",
                "NOT_TAKING_BOOKINGS", "PAUSED", "BOOKABLE"));
        // Gone: its name, and nothing else
        assertThat(field(rows.get(0), "name")).isEqualTo("Style Corner");
        assertThat(field(rows.get(0), "salon")).isNull();
        assertThat(field(rows.get(0), "distanceKm")).isNull();
        assertThat(field(rows.get(2), "pausedUntil")).isEqualTo(until.toString());
        assertThat(field(field(rows.get(2), "salon"), "load")).isNull();
        // The same card as in the salon list
        Object mine = rows.get(3);
        assertThat(field(mine, "pausedUntil")).isNull();
        assertThat(field(mine, "distanceKm")).isEqualTo(1.1);
        Object card = field(mine, "salon");
        Object listed = ((List<?>) get("/salons?lat=17.465&lng=78.374", asha).body()).stream()
                .filter(c -> salon.toString().equals(field(c, "id"))).findFirst().orElseThrow();
        assertThat(field(field(card, "load"), "nextFree")).isNotNull();
        for (String same : List.of("name", "area", "distanceKm", "rating", "topServices", "serviceCount", "today",
                "openNow", "closedToday", "load")) {
            assertThat(field(card, same)).as(same).isEqualTo(field(listed, same));
        }
        // And the very card of the city's list, with its group, brand and what it is known for
        Object city = ((List<?>) field(ok(get("/salons/list?lat=17.465&lng=78.374", asha)), "salons")).stream()
                .filter(c -> salon.toString().equals(field(c, "id"))).findFirst().orElseThrow();
        Object full = field(mine, "card");
        Map<Object, Object> theirs = new java.util.HashMap<>((Map<?, ?>) city);
        theirs.put("distanceMetres", field(full, "distanceMetres"));   // the database measures a few metres otherwise
        assertThat(full).isEqualTo(theirs);
        assertThat(field(full, "priceGroup")).isEqualTo("HIGHER");
        assertThat(field(full, "brand")).isEqualTo(Map.of("name", "Sharma", "branches", 1));
        assertThat(((List<?>) field(full, "knownFor")).stream().map(k -> field(k, "name"))).hasToString("[Haircut]");
        assertThat(field(rows.get(0), "card")).as("gone").isNull();
        assertThat(field(field(rows.get(2), "card"), "name")).as("paused: its card, without a next free time").isEqualTo("Paused");
        assertThat(field(field(rows.get(2), "card"), "load")).isNull();
        // Without a point: no distance
        assertThat(field(((List<?>) field(saved("", asha), "salons")).get(3), "distanceKm")).isNull();

        // Taken off, then "Undo", though it isn't on Clozest now
        assertThat(field(remove(gone, asha).body(), "total")).isEqualTo(3);
        assertThat(field(save(gone, asha).body(), "total")).isEqualTo(4);
    }

    @Test
    void onlyASalonThatIsOrWasOnClozestCanBeSavedOrStopped() {
        UUID draft = otherSalon("Draft");
        jdbc.update("UPDATE shops SET status = 'DRAFT', ever_approved = false WHERE id = ?", draft);
        UUID waiting = otherSalon("Waiting");
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT', ever_approved = false WHERE id = ?", waiting);
        UUID kirana = otherSalon("Kirana");
        jdbc.update("UPDATE shops SET type = 'KIRANA' WHERE id = ?", kirana);
        UUID test = UUID.randomUUID();
        UUID tester = person();
        TestData.salon(jdbc, test, tester);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true WHERE id = ?", test);
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", tester);
        for (UUID s : List.of(UUID.randomUUID(), draft, waiting, kirana, test)) {
            for (Reply r : List.of(save(s, asha), messages(s, false, asha))) {
                assertThat(r.status()).as(r.text()).isEqualTo(404);
                assertThat(field(r.body(), "code")).isEqualTo("SALON_NOT_FOUND");
            }
            assertThat(remove(s, asha).status()).isEqualTo(200);
            assertThat(messages(s, true, asha).status()).as("starting again is always fine").isEqualTo(200);
        }
        assertThat(count("salon_saves") + count("salon_offer_mutes")).isZero();
        // One that became a test salon after it was saved
        savedAt(asha, test, NOW);
        assertThat(field(((List<?>) field(saved("", asha), "salons")).get(0), "state")).isEqualTo("NOT_ON_CLOZEST");
        assertThat(save(test, tester).status()).as("a test account sees it").isEqualTo(200);
    }

    @Test
    void bothListsArePagedWithTheSameReadsHoweverMany() {
        List<UUID> many = otherSalons(61);
        UUID few = person();
        for (int i = 0; i < 61; i++) {
            // Pairs saved at the same moment: the id decides
            Instant at = NOW.minus(Duration.ofMinutes(i / 2));
            savedAt(asha, many.get(i), at);
            stoppedAt(asha, many.get(i), at);
            if (i < 2) {
                savedAt(few, many.get(i), at);
                stoppedAt(few, many.get(i), at);
            }
        }
        for (String path : List.of("/me/saved-salons", "/me/stopped-salons")) {
            String at = path.contains("saved") ? "savedAt" : "stoppedAt";
            List<Object> seen = new ArrayList<>();
            List<Integer> sizes = new ArrayList<>();
            String after = "";
            boolean more = true;
            while (more) {
                Object page = ok(get(path + after, asha));
                assertThat(field(page, "total")).isEqualTo(61);
                List<?> rows = (List<?>) field(page, "salons");
                rows.forEach(r -> seen.add(field(r, "id")));
                sizes.add(rows.size());
                Object last = rows.get(rows.size() - 1);
                after = "?afterAt=" + field(last, at) + "&afterId=" + field(last, "id");
                more = (Boolean) field(page, "more");
            }
            assertThat(sizes).isEqualTo(List.of(30, 30, 1));
            assertThat(seen).doesNotHaveDuplicates().hasSize(61);
            // Exactly a full page: no empty page after it
            jdbc.update("DELETE FROM salon_saves WHERE user_id = ? AND shop_id = ?", asha, many.get(60));
            jdbc.update("DELETE FROM salon_offer_mutes WHERE user_id = ? AND shop_id = ?", asha, many.get(60));
            Object second = ok(get(path + cursor(ok(get(path, asha)), at), asha));
            assertThat((List<?>) field(second, "salons")).hasSize(30);
            assertThat(field(second, "more")).isEqualTo(false);
            savedAt(asha, many.get(60), NOW.minus(Duration.ofMinutes(30)));
            stoppedAt(asha, many.get(60), NOW.minus(Duration.ofMinutes(30)));

            assertThat(statements(path, asha)).as("30 salons as 2").isEqualTo(statements(path, few));
            assertThat(get(path + "?afterId=" + many.get(0), asha).status()).isEqualTo(400);
        }
        assertThat(get("/me/saved-salons?lat=17.4", asha).status()).isEqualTo(400);
        assertThat(get("/me/saved-salons?lat=51.5&lng=0.1", asha).status()).isEqualTo(400);
    }

    @Test
    void theOwnerSeesATotalFromFiveNeverWhoNorAnyNumberBelow() {
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        save(salon, owner);
        save(salon, helper);
        assertThat(savedBy()).as("0: its own people don't count").isEqualTo(fewer());
        for (int i = 0; i < 4; i++) {
            save(salon, person());
        }
        assertThat(savedBy()).as("4").isEqualTo(fewer());
        save(salon, asha);
        assertThat(savedBy()).as("5").isEqualTo(Map.of("count", 5, "fewerThan5", false));
        remove(salon, asha);
        assertThat(savedBy()).as("4 again").isEqualTo(fewer());
        // Helpers don't have the Dashboard at all
        assertThat(get("/salon/dashboard", helper).status()).isEqualTo(403);
        // Nothing the salon is sent or shown says a word about it
        assertThat(count("notification_jobs")).isZero();
        assertThat(count("salon_saves WHERE user_id = '" + asha + "'")).isZero();
    }

    @Test
    void theOwnerCantTellFromTheTotalThatOnePersonSavedTheSalonOrTookItOff() {
        for (int i = 0; i < 33; i++) {
            savedAt(person(), salon, NOW);
        }
        Object with33 = savedBy();
        assertThat(with33).isEqualTo(Map.of("count", 30, "fewerThan5", false));
        save(salon, asha);
        assertThat(savedBy()).as("34").isEqualTo(with33);
        remove(salon, asha);
        assertThat(savedBy()).isEqualTo(with33);
    }

    // ---------- stop ----------

    @Test
    void stoppingAndStartingAgainBringsBackWhatWasThere() {
        completedVisit(asha, NOW.minus(Duration.ofDays(20)));
        assertThat(messages(salon, false, asha).body()).isEqualTo(Map.of("on", false, "offerMessages", false));
        assertThat(messages(salon, false, asha).body()).as("a double tap")
                .isEqualTo(Map.of("on", false, "offerMessages", false));
        Object page = get("/salons/" + salon, asha).body();
        assertThat(field(page, "messagesStopped")).isEqualTo(true);
        assertThat(field(page, "offerMessages")).as("what an older app shows").isEqualTo(false);
        assertThat(offerMessages.counts(salon, LocalDate.of(2026, 12, 16)).turn()).isZero();
        assertThat(messages(salon, true, asha).body()).isEqualTo(Map.of("on", true, "offerMessages", true));
        assertThat(messages(salon, true, asha).body()).isEqualTo(Map.of("on", true, "offerMessages", true));
        assertThat(offerMessages.counts(salon, LocalDate.of(2026, 12, 16)).turn()).isEqualTo(1);
        assertThat(count("salon_offer_mutes")).isZero();

        // Only offers stopped before (as an older server wrote it too): exactly that afterwards
        jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at) VALUES (?, ?, now())", asha, salon);
        page = get("/salons/" + salon, asha).body();
        assertThat(field(page, "messagesStopped")).as("offers only").isEqualTo(false);
        assertThat(field(page, "offerMessages")).isEqualTo(false);
        assertThat(field(ok(get("/me/stopped-salons", asha)), "total")).isEqualTo(0);
        messages(salon, false, asha);
        assertThat(messages(salon, true, asha).body()).isEqualTo(Map.of("on", true, "offerMessages", false));
        assertThat(offerMessages.counts(salon, LocalDate.of(2026, 12, 16)).turn()).isZero();

        // An older app's offer switch while everything is stopped: still stopped, and offers come back with the rest
        messages(salon, false, asha);
        assertThat(put("/salons/" + salon + "/offer-messages", Map.of("on", true), asha).body())
                .isEqualTo(Map.of("on", false));
        assertThat(field(get("/salons/" + salon, asha).body(), "messagesStopped")).isEqualTo(true);
        assertThat(messages(salon, true, asha).body()).isEqualTo(Map.of("on", true, "offerMessages", true));
        // ... and off meanwhile: off afterwards
        messages(salon, false, asha);
        put("/salons/" + salon + "/offer-messages", Map.of("on", false), asha);
        assertThat(messages(salon, true, asha).body()).isEqualTo(Map.of("on", true, "offerMessages", false));

        // The general switches are never touched, and someone who never came has no offer switch
        assertThat(get("/me/salon-preferences", asha).body())
                .isEqualTo(Map.of("comeBackReminders", true, "salonOffers", true));
        assertThat(field(messages(salon, false, person()).body(), "offerMessages")).isNull();
        assertThat(put("/salons/" + salon + "/messages", Map.of(), asha).status()).isEqualTo(400);
    }

    @Test
    void twoPhonesStoppingAtOnceMakeOneStop() throws Exception {
        assertThat(both(() -> messages(salon, false, asha), () -> messages(salon, false, asha)))
                .containsExactly(200, 200);
        assertThat(count("salon_offer_mutes WHERE stopped_at IS NOT NULL AND NOT offers_stopped")).isEqualTo(1);
    }

    @Test
    void theStoppedListNamesASalonThatLeftToo() {
        UUID gone = otherSalon("Style Corner");
        messages(gone, false, asha);
        CLOCK.advance(Duration.ofMinutes(1));
        messages(salon, false, asha);
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", gone);
        Object list = ok(get("/me/stopped-salons", asha));
        assertThat(names(list)).containsExactly("Sharma Hair", "Style Corner");
        assertThat(((List<?>) field(list, "salons")).stream().map(r -> field(r, "live")).toList())
                .isEqualTo(List.of(true, false));
        assertThat(ok(get("/me/stopped-salons", person())))
                .isEqualTo(Map.of("total", 0, "more", false, "salons", List.of()));
        assertThat(messages(gone, true, asha).status()).isEqualTo(200);
        assertThat(field(ok(get("/me/stopped-salons", asha)), "total")).isEqualTo(1);
    }

    @Test
    void aMessageWaitingToGoIsCheckedAgainWhenItGoes() {
        UUID ben = person();
        UUID visit = completedVisit(asha, NOW.minus(Duration.ofDays(20)));
        UUID offer = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-17', '2026-12-18', 2, ?, ?)", offer, salon,
                owner, Timestamp.from(NOW));
        RecordingPushes.devices(jdbc, asha, "asha");
        RecordingPushes.devices(jdbc, ben, "ben");
        RecordingPushes.failing = true;   // the push service is down: they wait to be tried again
        waiting(asha, "BOOKING_OFFER", offer);
        waiting(asha, "BOOKING_COME_BACK", visit);
        waiting(asha, "BOOKING_BIRTHDAY", salon);
        waiting(asha, "BOOKING_REMINDER", visit);
        waiting(asha, "BOOKING_RATE_VISIT", visit);
        waiting(ben, "BOOKING_OFFER", offer);
        sender.runOnce();
        assertThat(count("notification_jobs WHERE status = 'PENDING' AND attempts = 1")).isEqualTo(6);

        messages(salon, false, asha);
        RecordingPushes.failing = false;
        CLOCK.advance(Duration.ofMinutes(2));
        sender.runOnce();
        assertThat(jdbc.queryForList("SELECT type FROM notification_jobs WHERE user_id = ? AND status = 'CANCELLED' "
                + "ORDER BY type", String.class, asha)).isEqualTo(List.of("BOOKING_BIRTHDAY", "BOOKING_COME_BACK",
                "BOOKING_OFFER"));
        assertThat(jdbc.queryForList("SELECT type FROM notification_jobs WHERE user_id = ? AND status = 'SENT' "
                + "ORDER BY type", String.class, asha)).as("about her booking").isEqualTo(List.of("BOOKING_RATE_VISIT",
                "BOOKING_REMINDER"));
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE user_id = ?", String.class, ben))
                .isEqualTo("SENT");
        assertThat(RecordingPushes.PUSHED).noneMatch(p -> p.startsWith("web-asha") && p.contains("BOOKING_OFFER"));

        // Only the offers stopped: only those are held back
        messages(salon, true, asha);
        put("/salons/" + salon + "/offer-messages", Map.of("on", false), asha);
        jdbc.update("DELETE FROM notification_jobs");
        waiting(asha, "BOOKING_OFFER", offer);
        waiting(asha, "BOOKING_BIRTHDAY", salon);
        sender.runOnce();
        assertThat(jdbc.queryForList("SELECT type || ' ' || status FROM notification_jobs ORDER BY 1", String.class))
                .isEqualTo(List.of("BOOKING_BIRTHDAY SENT", "BOOKING_OFFER CANCELLED"));
    }

    @Test
    void aStoppedSalonsRemindersAndWishesAreNotMadeAndQueuedOnesDontGo() {
        put("/me/birthday", Map.of("month", 12, "day", 16), asha);
        UUID visit = completedVisit(asha, NOW.minus(Duration.ofDays(21)));
        comeBackDue(visit);
        messages(salon, false, asha);
        assertThat(birthdays.runOnce()).isZero();
        assertThat(count("birthday_sent")).as("not used up").isZero();
        followUps.runOnce();
        queue.runOnce();
        assertThat(count("notification_jobs")).isZero();
        assertThat(count("whatsapp_messages")).isZero();

        // Started again the same day: her wish still comes
        messages(salon, true, asha);
        assertThat(birthdays.runOnce()).isEqualTo(1);
        comeBackDue(visit);
        followUps.runOnce();
        assertThat(count("whatsapp_messages WHERE status IN ('WAITING', 'READY')")).isEqualTo(2);
        // Stopped while both wait
        messages(salon, false, asha);
        queue.runOnce();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason IN ('NO_APP', 'NO_ACCOUNT')"))
                .as("never saying that she stopped it").isEqualTo(2);
        assertThat(count("notification_jobs")).isZero();
        // Another salon she visited isn't stopped
        UUID other = otherSalon("Glow Studio");
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", other);
        jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) "
                + "VALUES (?, ?, 3, 480, 1320, now())", UUID.randomUUID(), other);
        UUID barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Barber', true, 0, now(), now())", barber, other);
        visitAt(other, barber, asha, NOW.minus(Duration.ofDays(9)));
        assertThat(birthdays.runOnce()).isEqualTo(1);
        queue.runOnce();
        assertThat(jdbc.queryForObject("SELECT ref_id FROM notification_jobs WHERE type = 'BOOKING_BIRTHDAY'",
                UUID.class)).isEqualTo(other);
    }

    // ---------- who can stop ----------

    @Test
    void theSalonPageSaysOnToExactlyThoseItsMessagesCanReach() {
        jdbc.update("UPDATE users SET created_at = ?", Timestamp.from(NOW.minus(Duration.ofDays(400))));
        UUID never = customer();
        UUID notCame = customer();
        UUID walkedIn = customer();
        UUID elsewhere = customer();
        UUID lateAccount = customer();
        UUID stoppedBefore = customer();
        UUID helper = customer();
        TestData.member(jdbc, salon, helper, "HELPER");
        List<UUID> all = List.of(asha, never, notCame, walkedIn, elsewhere, lateAccount, stoppedBefore, helper, owner);
        for (UUID who : all) {
            assertThat(put("/me/birthday", Map.of("month", 12, "day", 16), who).status()).isEqualTo(200);
            assertThat(salonMessages(who)).as("before anyone came").isEqualTo("NONE");
        }
        Instant longAgo = NOW.minus(Duration.ofDays(30));
        comeBackDue(completedVisit(asha, longAgo));
        for (String status : List.of("CONFIRMED", "NO_SHOW", "CANCELLED_BY_CUSTOMER", "CANCELLED_BY_SALON")) {
            UUID booking = completedVisit(notCame, NOW.plus(Duration.ofDays(2)));
            jdbc.update("UPDATE appointments SET status = ? WHERE id = ?", status, booking);
        }
        walkInDue(walkInAt(salon, ravi, phone(walkedIn), longAgo.plus(Duration.ofHours(1))));
        UUID other = otherSalon("Glow Studio");
        UUID barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Barber', true, 0, now(), now())", barber, other);
        walkInDue(walkInAt(other, barber, phone(elsewhere), longAgo));
        // A walk-in without a number, and one whose number has no account: nobody to tell
        walkInAt(salon, ravi, null, longAgo.plus(Duration.ofHours(2)));
        walkInDue(walkInAt(salon, ravi, "9848012399", longAgo.plus(Duration.ofHours(3))));
        // The account was made after its number walked in (a salon can type any number)
        walkInDue(walkInAt(salon, ravi, phone(lateAccount), longAgo.plus(Duration.ofHours(4))));
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(9))),
                lateAccount);
        comeBackDue(completedVisit(stoppedBefore, longAgo.plus(Duration.ofHours(5))));
        messages(salon, false, stoppedBefore);
        comeBackDue(completedVisit(helper, longAgo.plus(Duration.ofHours(6))));
        walkInDue(walkInAt(salon, ravi, phone(helper), longAgo.plus(Duration.ofHours(7))));
        comeBackDue(completedVisit(owner, longAgo.plus(Duration.ofHours(8))));

        Map<UUID, Object> shown = new HashMap<>();
        all.forEach(who -> shown.put(who, salonMessages(who)));
        assertThat(shown).isEqualTo(Map.of(asha, "ON", never, "NONE", notCame, "NONE", walkedIn, "ON", elsewhere,
                "NONE", lateAccount, "NONE", stoppedBefore, "STOPPED", helper, "NONE", owner, "NONE"));
        // One more read than for somebody who stopped
        String page = "/salons/" + salon;
        int reads = statements(page, walkedIn);
        assertThat(reads).isEqualTo(statements(page, stoppedBefore) + 1);
        assertThat(statements(page, never)).isEqualTo(reads);

        // The senders themselves: exactly those two
        birthdays.runOnce();
        followUps.runOnce();
        queue.runOnce();
        for (String kind : List.of("APP_WISH", "COME_BACK")) {
            assertThat(jdbc.queryForList("SELECT u.id FROM whatsapp_messages m JOIN users u ON u.phone = m.phone "
                    + "WHERE m.shop_id = ? AND m.kind = ? AND m.status <> 'SKIPPED'", UUID.class, salon, kind)).as(kind)
                    .containsExactlyInAnyOrder(asha, walkedIn);
        }
        assertThat(offerMessages.counts(salon, LocalDate.of(2026, 12, 16)).turn()).as("offers: bookings only")
                .isEqualTo(1);

        // The general switches off: a wish can still come, and they can be switched on again
        assertThat(put("/me/salon-preferences", Map.of("comeBackReminders", false, "salonOffers", false), walkedIn)
                .status()).isEqualTo(200);
        assertThat(salonMessages(walkedIn)).isEqualTo("ON");
        // Only the offers stopped: the rest can be stopped too
        put(page + "/offer-messages", Map.of("on", false), asha);
        assertThat(salonMessages(asha)).isEqualTo("ON");
        // The later account's number walks in again: now it can be written to
        walkInAt(salon, ravi, phone(lateAccount), NOW.minus(Duration.ofDays(2)));
        assertThat(salonMessages(lateAccount)).isEqualTo("ON");
        // Works there since: still able to start again, then nothing to stop
        TestData.member(jdbc, salon, stoppedBefore, "HELPER");
        assertThat(salonMessages(stoppedBefore)).isEqualTo("STOPPED");
        messages(salon, true, stoppedBefore);
        assertThat(salonMessages(stoppedBefore)).isEqualTo("NONE");
    }

    @Test
    void aWalkInWithAnAccountStopsEverythingAlsoWhatWaitsAndTheOwnerSeesNoDifference() {
        CLOCK.set(Instant.parse("2026-12-16T03:00:00Z"));   // 08:30 in India: the salon opens at 10:00
        UUID mia = customer();
        put("/me/birthday", Map.of("month", 12, "day", 16), mia);
        UUID visit = walkInAt(salon, ravi, phone(mia), NOW.minus(Duration.ofDays(21)));
        assertThat(salonMessages(mia)).isEqualTo("ON");
        List<Object> before = ownerSees();

        // Both wait for the salon to open
        assertThat(birthdays.runOnce()).isEqualTo(1);
        walkInDue(visit);
        queue.runOnce();
        assertThat(count("whatsapp_messages WHERE status IN ('WAITING', 'READY')")).isEqualTo(2);
        Object stopped = ok(messages(salon, false, mia));
        assertThat(field(stopped, "on")).isEqualTo(false);
        assertThat(field(stopped, "offerMessages")).as("she never booked: no offers").isNull();
        assertThat(salonMessages(mia)).isEqualTo("STOPPED");
        assertThat(names(ok(get("/me/stopped-salons", mia)))).containsExactly("Sharma Hair");
        CLOCK.set(Instant.parse("2026-12-16T04:35:00Z"));   // 10:05
        queue.runOnce();
        assertThat(jdbc.queryForList("SELECT kind || ' ' || status || ' ' || reason FROM whatsapp_messages ORDER BY 1",
                String.class)).isEqualTo(List.of("APP_WISH SKIPPED NO_ACCOUNT", "COME_BACK SKIPPED NO_APP"));
        assertThat(count("notification_jobs")).isZero();

        // Nor the ones already on their way to her phone; what is about her visit still goes
        RecordingPushes.devices(jdbc, mia, "mia");
        waiting(mia, "BOOKING_COME_BACK", visit);
        waiting(mia, "BOOKING_BIRTHDAY", salon);
        waiting(mia, "BOOKING_RATE_VISIT", visit);
        sender.runOnce();
        assertThat(jdbc.queryForList("SELECT type || ' ' || status FROM notification_jobs ORDER BY 1", String.class))
                .isEqualTo(List.of("BOOKING_BIRTHDAY CANCELLED", "BOOKING_COME_BACK CANCELLED",
                        "BOOKING_RATE_VISIT SENT"));
        assertThat(ownerSees()).as("the owner reads the same").isEqualTo(before);

        // Nothing new is made either, until she starts again
        jdbc.update("DELETE FROM whatsapp_messages");
        jdbc.update("DELETE FROM birthday_sent");
        jdbc.update("DELETE FROM walk_in_follow_ups");
        walkInDue(visit);
        assertThat(birthdays.runOnce()).isZero();
        queue.runOnce();
        assertThat(count("whatsapp_messages")).isZero();
        Object again = ok(messages(salon, true, mia));
        assertThat(field(again, "on")).isEqualTo(true);
        assertThat(field(again, "offerMessages")).isNull();
        assertThat(salonMessages(mia)).isEqualTo("ON");
        assertThat(field(ok(get("/me/stopped-salons", mia)), "total")).isEqualTo(0);
        assertThat(birthdays.runOnce()).isEqualTo(1);
    }

    @Test
    void aComeBackDueWhileStoppedDoesntComeLateAfterStartingAgain() {
        UUID visit = completedVisit(asha, NOW.minus(Duration.ofDays(21)));
        comeBackDue(visit);
        messages(salon, false, asha);
        followUps.runOnce();
        messages(salon, true, asha);
        for (int hour = 0; hour < 48; hour++) {
            followUps.runOnce();
            queue.runOnce();
            CLOCK.advance(Duration.ofHours(1));
        }
        assertThat(count("whatsapp_messages")).isZero();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_COME_BACK'")).isZero();
    }

    @Test
    void theOwnerReadsTheSameOfACustomerWhoStoppedHisMessages() {
        put("/me/birthday", Map.of("month", 12, "day", 16), asha);
        UUID visit = completedVisit(asha, NOW.minus(Duration.ofDays(60)));
        String page = "/salon/customers/" + visit + "/whatsapp";
        assertThat(birthdays.runOnce()).isEqualTo(1);
        assertThat(count("birthday_sent")).isEqualTo(1);
        Object wished = ok(get(page, owner));
        assertThat(field(wished, "birthday")).isNotNull();
        assertThat(field(wished, "wishedOn")).as("no date beside anyone, so none is missing").isNull();
        jdbc.update("DELETE FROM birthday_sent");
        messages(salon, false, asha);
        assertThat(birthdays.runOnce()).isZero();
        assertThat(ok(get(page, owner))).isEqualTo(wished);
    }

    @Test
    void anOfferGoesOnlyFromNineToNineAndLivesUntilNine() {
        UUID ben = person();
        RecordingPushes.devices(jdbc, ben, "ben");
        UUID visit = completedVisit(ben, NOW.minus(Duration.ofDays(20)));
        UUID offer = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-17', '2026-12-18', 1, ?, ?)", offer, salon,
                owner, Timestamp.from(NOW));
        // 20:30 in India: half an hour is left, on the browser and in the app
        CLOCK.set(Instant.parse("2026-12-16T15:00:00Z"));
        waiting(ben, "BOOKING_OFFER", offer);
        sender.runOnce();
        assertThat(RecordingPushes.PUSHED).anyMatch(p -> p.startsWith("web-ben|ttl=1800 ") && p.contains("BOOKING_OFFER"));
        assertThat(RecordingPushes.APP_TTL).containsEntry("app-ben", Duration.ofMinutes(30));
        // It waited until 21:00, or until the middle of the night (the server was down): only the booking's message goes
        for (String late : List.of("2026-12-16T15:30:00Z", "2026-12-16T20:00:00Z", "2026-12-17T03:29:59Z")) {
            CLOCK.set(Instant.parse(late));
            jdbc.update("DELETE FROM notification_jobs");
            RecordingPushes.PUSHED.clear();
            waiting(ben, "BOOKING_OFFER", offer);
            waiting(ben, "BOOKING_REMINDER", visit);
            sender.runOnce();
            assertThat(jdbc.queryForList("SELECT type || ' ' || status FROM notification_jobs ORDER BY 1", String.class))
                    .as(late).isEqualTo(List.of("BOOKING_OFFER CANCELLED", "BOOKING_REMINDER SENT"));
            assertThat(RecordingPushes.PUSHED).as(late).noneMatch(p -> p.contains("BOOKING_OFFER"));
        }
        CLOCK.set(Instant.parse("2026-12-17T03:30:00Z"));   // 9:00
        waiting(ben, "BOOKING_OFFER", offer);
        sender.runOnce();
        assertThat(RecordingPushes.PUSHED).anyMatch(p -> p.startsWith("web-ben|ttl=21600 ") && p.contains("BOOKING_OFFER"));
    }

    @Test
    void somebodyWhoLookedAtManySalonsCanStillStopOne() {
        int last = 200;
        for (int i = 0; i < 61; i++) {
            last = get("/salons/" + salon, asha).status();
        }
        assertThat(last).isEqualTo(429);
        assertThat(messages(salon, false, asha).status()).isEqualTo(200);
        assertThat(put("/salons/" + salon + "/offer-messages", Map.of("on", false), asha).status()).isEqualTo(200);
        assertThat(count("salon_offer_mutes WHERE stopped_at IS NOT NULL")).isEqualTo(1);
    }

    // ---------- the account ----------

    @Test
    void bothListsGoWithTheAccountAndNothingIsWrittenAfterIt() {
        UUID ben = person();
        for (UUID who : List.of(asha, ben)) {
            save(salon, who);
            messages(salon, false, who);
        }
        String token = token(asha);
        new TransactionTemplate(transactions).executeWithoutResult(
                t -> deletions.forEach(l -> l.accountDeleted(asha, CLOCK.instant())));
        assertThat(count("salon_saves WHERE user_id = '" + asha + "'")).isZero();
        assertThat(count("salon_offer_mutes WHERE user_id = '" + asha + "'")).isZero();
        assertThat(count("salon_saves WHERE user_id = '" + ben + "'")).isEqualTo(1);
        assertThat(count("salon_offer_mutes WHERE user_id = '" + ben + "'")).isEqualTo(1);
        // A phone still holding its token
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL, email = NULL, name = NULL WHERE id = ?",
                asha);
        for (String path : List.of("/me/saved-salons/" + salon, "/salons/" + salon + "/messages")) {
            RestClient.RequestBodySpec put = http.put().uri(path).headers(h -> h.setBearerAuth(token))
                    .contentType(MediaType.APPLICATION_JSON);
            int status = put.body(path.endsWith("messages") ? Map.of("on", false) : Map.of())
                    .exchange((rq, res) -> res.getStatusCode().value());
            assertThat(status).as(path).isEqualTo(401);
        }
        assertThat(count("salon_saves WHERE user_id = '" + asha + "'")).isZero();
        assertThat(count("salon_offer_mutes WHERE user_id = '" + asha + "'")).isZero();
    }

    // ---------- helpers ----------

    private Reply save(UUID shop, UUID who) {
        return call(HttpMethod.PUT, "/me/saved-salons/" + shop, null, who, null);
    }

    private Reply remove(UUID shop, UUID who) {
        return call(HttpMethod.DELETE, "/me/saved-salons/" + shop, null, who, null);
    }

    private Reply messages(UUID shop, boolean on, UUID who) {
        return put("/salons/" + shop + "/messages", Map.of("on", on), who);
    }

    private Object saved(String query, UUID who) {
        return ok(get("/me/saved-salons" + query, who));
    }

    private static Object ok(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private static List<Object> names(Object list) {
        return ((List<?>) field(list, "salons")).stream().map(r -> field(r, "name")).toList();
    }

    private static String cursor(Object page, String at) {
        List<?> rows = (List<?>) field(page, "salons");
        Object last = rows.get(rows.size() - 1);
        return "?afterAt=" + field(last, at) + "&afterId=" + field(last, "id");
    }

    /** How many statements the list takes once this server holds the salons' setups. */
    private int statements(String path, UUID who) {
        ok(get(path, who));
        String token = token(who);
        STATEMENTS.set(0);
        int status = http.get().uri(path).headers(h -> h.setBearerAuth(token))
                .exchange((rq, res) -> res.getStatusCode().value());
        assertThat(status).isEqualTo(200);
        return STATEMENTS.get();
    }

    /** The Dashboard's saved count, read afresh (it is kept 5 minutes). */
    private Object savedBy() {
        CLOCK.advance(Duration.ofMinutes(6));
        return field(ok(get("/salon/dashboard", owner)), "saved");
    }

    private static Map<String, Object> fewer() {
        Map<String, Object> out = new HashMap<>();
        out.put("count", null);
        out.put("fewerThan5", true);
        return out;
    }

    private static List<Integer> both(java.util.concurrent.Callable<Reply> a, java.util.concurrent.Callable<Reply> b)
            throws Exception {
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<Reply> x = two.submit(a);
            Future<Reply> y = two.submit(b);
            return List.of(x.get().status(), y.get().status());
        } finally {
            two.shutdownNow();
        }
    }

    private void savedAt(UUID who, UUID shop, Instant at) {
        jdbc.update("INSERT INTO salon_saves (user_id, shop_id, saved_at) VALUES (?, ?, ?)", who, shop,
                Timestamp.from(at));
    }

    private void stoppedAt(UUID who, UUID shop, Instant at) {
        jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at, stopped_at, offers_stopped) "
                + "VALUES (?, ?, ?, ?, false)", who, shop, Timestamp.from(at), Timestamp.from(at));
    }

    /** A push due now. */
    private void waiting(UUID who, String type, UUID refId) {
        Timestamp now = Timestamp.from(CLOCK.instant());
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, ref_id, title, body, url, send_at, "
                + "status, attempts, next_try_at, created_at) VALUES (?, ?, 'PUSH', ?, ?, 'T', 'B', '/x', ?, 'PENDING', "
                + "0, ?, ?)", UUID.randomUUID(), who, type, refId, now, now, now);
    }

    private UUID completedVisit(UUID customer, Instant at) {
        return visitAt(salon, ravi, customer, at);
    }

    /** An online booking of this customer's, done, with a haircut at our salon. */
    private UUID visitAt(UUID shop, UUID barber, UUID customer, Instant at) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'COMPLETED', ?, ?, ?)", id, shop, barber,
                customer, String.format("MS%06d", BOOKINGS.incrementAndGet()), Timestamp.from(at),
                Timestamp.from(at.plus(Duration.ofMinutes(30))), customer, Timestamp.from(at), Timestamp.from(at));
        if (shop.equals(salon)) {
            jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                    + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 20000, false)", id, haircut);
        }
        return id;
    }

    private Object salonMessages(UUID who) {
        return field(ok(get("/salons/" + salon, who)), "salonMessages");
    }

    /** What the owner reads of the salon's one customer: the list, their page and the Dashboard's lines about them. */
    private List<Object> ownerSees() {
        CLOCK.advance(Duration.ofMinutes(6));   // the Dashboard is kept 5 minutes
        Object list = ok(get("/salon/customers", owner));
        List<?> items = (List<?>) field(list, "items");
        assertThat(items).hasSize(1);
        String page = "/salon/customers/" + field(items.get(0), "id");
        Object dashboard = ok(get("/salon/dashboard", owner));
        return java.util.Arrays.asList(list, ok(get(page + "/visits", owner)), ok(get(page + "/whatsapp", owner)),
                field(dashboard, "due"), field(dashboard, "customersOnClozest"), field(dashboard, "newOnClozest"));
    }

    /** Somebody whose account is older than every visit here. */
    private UUID customer() {
        UUID id = person();
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(400))),
                id);
        return id;
    }

    private String phone(UUID who) {
        return jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, who);
    }

    /** A walk-in who came for a haircut, with this number (null: none was typed). */
    private UUID walkInAt(UUID shop, UUID barber, String phone, Instant at) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, "
                        + "created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, 'COMPLETED', ?, ?, ?)", id, shop,
                barber, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), owner, Timestamp.from(at),
                Timestamp.from(at));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 20000, false)", id, haircut);
        if (phone != null) {
            jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, "
                    + "created_at) VALUES (?, ?, ?, false, ?, ?)", id, shop, phone, owner, Timestamp.from(at));
        }
        return id;
    }

    /** A walk-in's come-back reminder is due now. */
    private void walkInDue(UUID visit) {
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "SELECT a.id, a.shop_id, w.phone, a.ends_at, ? FROM appointments a JOIN walk_in_contacts w "
                + "ON w.appointment_id = a.id WHERE a.id = ?", Timestamp.from(CLOCK.instant()), visit);
    }

    /** Its come-back reminder is due now. */
    private void comeBackDue(UUID visit) {
        jdbc.update("INSERT INTO visit_follow_ups (appointment_id, customer_id, shop_id, completed_at, remind_at) "
                        + "SELECT id, customer_id, shop_id, ends_at, ? FROM appointments WHERE id = ? "
                        + "ON CONFLICT (appointment_id) DO UPDATE SET remind_at = EXCLUDED.remind_at",
                Timestamp.from(CLOCK.instant()), visit);
    }

    private List<UUID> otherSalons(int n) {
        List<UUID> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(otherSalon("Salon " + i));
        }
        return out;
    }

    /** Another live salon, with nothing set up. */
    private UUID otherSalon(String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, longitude, "
                + "status, ever_approved, type, version, created_at, updated_at) VALUES (?, ?, 'Owner', "
                + "'Shop 5, Main Road', 'Kondapur', 'Hyderabad', '500084', 17.466, 78.364, 'APPROVED', true, 'SALON', "
                + "0, now(), now())", id, name);
        return id;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
        return id;
    }

    private UUID barber() {
        UUID id = id(post("/salon/staff", Map.of("name", "Ravi"), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", List.of(haircut)), owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", "10:00", "end", "21:00"));
        }
        ok(put("/salon/staff/" + id + "/hours", Map.of("version", field(s.body(), "version"), "hours", hours), owner));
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
