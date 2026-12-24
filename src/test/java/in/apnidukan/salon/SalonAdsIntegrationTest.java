package in.apnidukan.salon;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.SalonCardCleanupJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.RecordingPushes;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A salon's ad for new people near it (V293), end to end against real Postgres and Redis: made by its owner, shown in turn,
 * who gets it and who doesn't, what was seen, hidden and reported, the owner's totals, and what ends it. Every test begins
 * at noon in India, on a day of its own (what is near a point is kept a minute). New Look, a men's salon in its free month
 * (Pro), is 500 m from where Asha looks; the others are put further away one by one.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, RecordingPushes.class, SalonAdsIntegrationTest.Fakes.class})
class SalonAdsIntegrationTest {

    static final Instant FIRST_DAY = Instant.parse("2027-01-06T06:30:00Z");
    static final TestClock CLOCK = new TestClock(FIRST_DAY);
    static final double LAT = 17.465;
    static final double LNG = 78.364;
    static final String HERE = "lat=" + LAT + "&lng=" + LNG;
    /** The policy that names ads: everybody here agreed to it, unless a test says otherwise. */
    static final String ADS_VERSION = "2026-12-28";
    static int days;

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
        registry.add("app.policy.ads-version", () -> ADS_VERSION);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired SalonCardCleanupJob cleanup;
    @Autowired in.apnidukan.salon.service.CardReports reports;
    @Autowired in.apnidukan.common.security.RateLimiter limits;
    @Autowired List<AccountDeletionListener> deletions;
    @Autowired PlatformTransactionManager transactions;

    RestClient http;
    Instant now;
    int phones;
    int bookings;
    UUID salon;
    UUID owner;
    UUID asha;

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
        now = FIRST_DAY.plus(Duration.ofDays(400L * days++));
        CLOCK.set(now);
        phones = 0;
        bookings = 0;
        salon = open("New Look", 500);
        owner = ownerOf(salon);
        asha = person();
    }

    // ---------- the owner ----------

    @Test
    void heMakesItAndPeopleNearbySeeIt() {
        Object none = mine(owner);
        assertThat(field(none, "state")).isEqualTo("NONE");
        assertThat(field(none, "canChoose")).isEqualTo(true);
        assertThat(field(none, "fewPeople")).isEqualTo(true);
        assertThat(home(asha)).isNull();

        UUID photo = photo(salon);
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "photoFileId", photo.toString(), "showPhone", true, "link",
                "@newlook")));
        Object made = mine(owner);
        assertThat(field(made, "state")).isEqualTo("ON");
        assertThat(field(made, "tryAnother")).isEqualTo(false);
        later();
        Object ad = home(asha);
        Object s = field(ad, "salon");
        assertThat(field(s, "name")).isEqualTo("New Look");
        assertThat(field(s, "distanceKm")).isEqualTo(0.5);
        assertThat(field(field(s, "load"), "nextFree")).isNotNull();
        assertThat(field(ad, "salonKind")).isEqualTo("MEN");
        assertThat(field(ad, "design")).isEqualTo(20);
        assertThat(field(ad, "line")).isEqualTo("NEW_HERE");
        assertThat(field(ad, "prices")).isEqualTo(List.of());
        assertThat(field(ad, "photoUrl").toString()).startsWith("http");
        assertThat(field(ad, "seen")).isEqualTo(false);
        assertThat(field(ok(get("/featured?" + HERE, asha)), "more")).as("no other").isEqualTo(false);

        Object opened = ok(get("/featured/" + field(ad, "id") + "?" + HERE, asha));
        assertThat(field(opened, "available")).isEqualTo(true);
        assertThat(field(opened, "phone")).isEqualTo(phone(owner));
        assertThat(field(opened, "link").toString()).contains("instagram.com/newlook/");
        assertThat(field(field(field(opened, "ad"), "salon"), "distanceKm")).isEqualTo(0.5);
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).as("on his page too").isEqualTo(phone(owner));
    }

    @Test
    void whatDoesntFitIsRefused() {
        refused(map("design", 1, "line", "CHAIR"), "design");
        refused(map("design", 20, "line", "CHAIR"), "line");
        refused(map("design", 20), "line");
        refused(map("design", 21), "services");
        UUID haircut = service(salon, "Haircut");
        UUID others = service(open("Glow", 700), "Haircut");
        refused(map("design", 21, "services", List.of(others)), "services");
        refused(map("design", 21, "services", List.of(haircut, haircut)), "services");
        assertThat(save(owner, map("design", 21, "services", List.of(haircut, others, UUID.randomUUID(), UUID.randomUUID())))
                .status()).isEqualTo(400);
        assertThat(field(save(owner, map("design", 20, "words", "Haircut only 99")).body(), "code"))
                .isEqualTo("CARD_WORDS_PRICE");
        // The two other cards never take it
        assertThat(put("/salon/cards/NEXT_VISIT", map("design", 20, "line", "NEW_HERE"), owner).status()).isEqualTo(400);
        assertThat(count("salon_cards")).isZero();
        assertThat(save(asha, ready()).status()).isIn(403, 404);
    }

    @Test
    void thePricesAreAlwaysThoseOfTheSalonsOwnList() {
        UUID haircut = service(salon, "Haircut");
        UUID beard = add(salon, "Beard trim", 10_000);
        UUID colour = add(salon, "Hair colour", 80_000);
        jdbc.update("UPDATE salon_services SET price_is_from = true WHERE id = ?", colour);
        ok(save(owner, map("design", 21, "services", List.of(colour, haircut))));
        assertThat(field(field(mine(owner), "card"), "services")).isEqualTo(List.of(colour.toString(), haircut.toString()));
        later();
        assertThat(prices(home(asha))).containsExactly("Hair colour from 80000", "Haircut 20000");

        String day = LocalDate.ofInstant(now, java.time.ZoneId.of("Asia/Kolkata")).toString();
        assertThat(field(home(asha), "pricesOn")).as("for a shared picture").isEqualTo(day);
        assertThat(field(ok(get("/salon/cards", owner)), "pricesOn")).isEqualTo(day);

        // Changed on his list: at once. In an offer that is really lower: both prices, and the lowest before it
        jdbc.update("UPDATE salon_services SET price_paise = 25000, version = version + 1 WHERE id = ?", haircut);
        UUID offer = UUID.randomUUID();
        LocalDate today = LocalDate.ofInstant(now, java.time.ZoneId.of("Asia/Kolkata"));
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, created_by, "
                + "created_at, prices_fixed_at) VALUES (?, ?, 20, true, ?, ?, 0, ?, ?, ?)", offer, salon, today, today.plusDays(2),
                owner, Timestamp.from(now), Timestamp.from(now));
        jdbc.update("INSERT INTO salon_offer_prices (offer_id, service_id, list_price_paise, offer_price_paise, price_is_from, "
                + "lowest_price_paise, lowest_is_from, full_30_days) VALUES (?, ?, 25000, 18000, false, 20000, false, true)",
                offer, haircut);
        Object ad = home(asha);
        assertThat(prices(ad)).containsExactly("Hair colour from 80000", "Haircut 25000");
        Object price = field(field(((List<?>) field(ad, "prices")).get(1), "offer"), "price");
        assertThat(field(price, "offerPricePaise")).isEqualTo(18_000);
        assertThat(field(price, "lowestPricePaise")).isEqualTo(20_000);
        assertThat(field(price, "lower")).isEqualTo(true);

        // Off his list: off the ad. When none of them is left, his first ones; never one he doesn't have
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", colour);
        assertThat(prices(home(asha))).containsExactly("Haircut 25000");
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", haircut);
        assertThat(prices(home(asha))).containsExactly("Beard trim 10000");
        assertThat(field(field(mine(owner), "card"), "services")).isEqualTo(List.of(beard.toString()));
    }

    @Test
    void onlyOnProAndInTheFreeMonthAndAgainByItself() {
        ok(save(owner, ready()));
        later();
        String id = field(home(asha), "id").toString();
        plan(salon, "GROW");
        later();
        assertThat(home(asha)).isNull();
        assertThat(field(ok(get("/featured/" + id, asha)), "available")).as("at once").isEqualTo(false);
        assertThat(field(mine(owner), "state")).isEqualTo("PLAN");
        assertThat(field(mine(owner), "canChoose")).isEqualTo(false);
        assertThat(field(ok(get("/salon/cards", owner)), "canChoose")).as("the other two").isEqualTo(true);
        assertThat(field(save(owner, map("design", 20, "line", "BOOK_FIRST")).body(), "code")).isEqualTo("PLAN_FEATURE");
        assertThat(field(turn(true).body(), "code")).isEqualTo("PLAN_FEATURE");
        plan(salon, "PRO");
        later();
        assertThat(field(home(asha), "id")).isEqualTo(id);
        assertThat(ok(turn(false))).isNotNull();
        assertThat(home(asha)).as("stopped: at once, though what is near is kept a minute").isNull();
        assertThat(field(mine(owner), "state")).isEqualTo("OFF");
        ok(turn(true));
        assertThat(field(home(asha), "id")).isEqualTo(id);
    }

    @Test
    void aSalonNobodyCouldBookHasNoAdAndHisPageSaysWhy() {
        ok(save(owner, ready()));
        later();
        String id = field(home(asha), "id").toString();
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())", salon,
                Timestamp.from(CLOCK.instant().plus(Duration.ofHours(3))), owner);
        assertThat(home(asha)).as("at once").isNull();
        assertThat(field(mine(owner), "state")).isEqualTo("PAUSED");
        assertThat(field(ok(get("/featured/" + id, asha)), "available")).as("its page says it is paused").isEqualTo(true);
        CLOCK.advance(Duration.ofHours(4));
        assertThat(home(asha)).as("again by itself").isNotNull();
        jdbc.update("UPDATE salon_staff SET active = false WHERE shop_id = ?", salon);
        assertThat(home(asha)).isNull();
        assertThat(field(mine(owner), "state")).isEqualTo("NOT_BOOKABLE");
        jdbc.update("UPDATE salon_staff SET active = true WHERE shop_id = ?", salon);
        assertThat(field(mine(owner), "state")).isEqualTo("ON");
        // No free time for a week: passed over on Home, still among all of them
        UUID barber = jdbc.queryForObject("SELECT id FROM salon_staff WHERE shop_id = ?", UUID.class, salon);
        Instant from = CLOCK.instant().minus(Duration.ofDays(1));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, starts_at, ends_at, status, created_by, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'BLOCK', 'LEAVE', ?, ?, 'BLOCKED', ?, now(), now())",
                UUID.randomUUID(), salon, barber, Timestamp.from(from), Timestamp.from(from.plus(Duration.ofDays(12))), owner);
        assertThat(ok(get("/featured?" + HERE, asha))).isEqualTo(map("ad", null, "more", true));
        assertThat(all(asha)).containsExactly("New Look");
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(all(asha)).isEmpty();
        assertThat(field(ok(get("/featured/" + id, asha)), "available")).isEqualTo(false);
    }

    @Test
    void madeWithAiIsSaidWhereverTheAdIs() {
        UUID photo = photo(salon);
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "photoFileId", photo.toString(), "madeWithAi", true)));
        later();
        Object ad = home(asha);
        String path = "/featured/" + field(ad, "id");
        assertThat(field(ad, "madeWithAi")).isEqualTo(true);
        assertThat(field(((List<?>) field(ok(get("/featured/all?" + HERE, asha)), "ads")).get(0), "madeWithAi")).isEqualTo(true);
        Object opened = ok(get(path, asha));
        assertThat(field(field(opened, "ad"), "madeWithAi")).isEqualTo(true);
    }

    @Test
    void hisNumberIsntInTheAdWhileHeDoesntShowIt() {
        ok(save(owner, ready()));
        later();
        Object opened = ok(get("/featured/" + field(home(asha), "id"), asha));
        assertThat(field(opened, "available")).isEqualTo(true);
        assertThat(field(opened, "phone")).isNull();
    }

    @Test
    void aPhotoTakenOutOfViewIsntInTheAdEither() {
        UUID photo = photo(salon);
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "photoFileId", photo.toString())));
        later();
        Object ad = home(asha);
        String path = "/featured/" + field(ad, "id");
        assertThat(field(ad, "photoUrl")).isNotNull();
        // Our check took the photo out of view: nor is it in the ad
        jdbc.update("UPDATE shop_photos SET shown = false, state = 'CHECKING' WHERE file_id = ?", photo);
        assertThat(field(home(asha), "photoUrl")).isNull();
        assertThat(field(field(ok(get(path, asha)), "ad"), "photoUrl")).isNull();
    }

    @Test
    void whatNobodyDoesHasNoPriceOnTheAd() {
        UUID bridal = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, "
                + "return_after_days, version, created_at, updated_at) VALUES (?, ?, 'Bridal make-up', 30, 900000, false, true, 9, 0, 0, "
                + "now(), now())", bridal, salon);
        assertThat(((List<?>) field(ok(get("/salon/cards", owner)), "prices")).stream().map(p -> field(p, "name")))
                .containsExactly("Haircut");
        refused(map("design", 21, "services", List.of(bridal)), "services");
        ok(save(owner, map("design", 21, "services", List.of(service(salon, "Haircut")))));
        later();
        String path = "/featured/" + field(home(asha), "id");
        jdbc.update("UPDATE salon_staff SET active = false WHERE shop_id = ?", salon);
        Object opened = ok(get(path, asha));
        assertThat(field(opened, "available")).as("no price to show").isEqualTo(false);
        assertThat(field(opened, "ad")).isNull();
    }

    @Test
    void aTestSalonsAdIsForTestAccountsAndAFormerOwnersForNobody() {
        ok(save(owner, ready()));
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", owner);
        UUID reviewer = person();
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", reviewer);
        later();
        assertThat(home(asha)).isNull();
        assertThat(all(asha)).isEmpty();
        assertThat(home(reviewer)).isNotNull();
        UUID glow = open("Glow", 700);
        ok(save(ownerOf(glow), ready()));
        later();
        assertThat(name(home(asha))).isEqualTo("Glow");
        jdbc.update("UPDATE shop_members SET user_id = ? WHERE shop_id = ? AND role = 'OWNER'", person(), glow);
        later();
        assertThat(home(asha)).isNull();
        assertThat(card).isNotNull();
    }

    @Test
    void sixtyHomesAMinute() {
        for (int i = 0; i < 60; i++) {
            ok(get("/featured?" + HERE, asha));
        }
        assertThat(get("/featured?" + HERE, asha).status()).isEqualTo(429);
        assertThat(get("/featured/all?" + HERE, asha).status()).as("counted apart").isEqualTo(200);
    }

    // ---------- who gets which ----------

    @Test
    void neverOneThatIsHersAlready() {
        List<UUID> salons = new ArrayList<>();
        for (String name : List.of("Booked", "Cancelled", "Saved", "Stopped", "Hidden", "Works there", "New to her")) {
            UUID id = open(name, 600 + 10 * salons.size());
            ok(save(ownerOf(id), ready()));
            salons.add(id);
        }
        booking(asha, salons.get(0), now.minus(Duration.ofDays(300)), "COMPLETED");
        booking(asha, salons.get(1), now.minus(Duration.ofDays(3)), "CANCELLED_BY_CUSTOMER");
        ok(put("/me/saved-salons/" + salons.get(2), null, asha));
        jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at, stopped_at) VALUES (?, ?, now(), now())", asha,
                salons.get(3));
        ok(put("/featured/hidden/" + salons.get(4), null, asha));
        TestData.member(jdbc, salons.get(5), asha, "HELPER");
        later();
        assertThat(all(asha)).containsExactly("New to her");
        assertThat(name(home(asha))).isEqualTo("New to her");
        assertThat(all(person())).as("somebody else").hasSize(7);
        // Undo, and taking it off her saved list, bring them back
        assertThat(field(ok(delete("/featured/hidden/" + salons.get(4), asha)), "hidden")).isEqualTo(false);
        ok(delete("/me/saved-salons/" + salons.get(2), asha));
        assertThat(all(asha)).containsExactlyInAnyOrder("New to her", "Hidden", "Saved");
        assertThat(put("/featured/hidden/" + UUID.randomUUID(), null, asha).status()).isEqualTo(404);
    }

    @Test
    void withinTwoKilometresWithTheListsFiltersAndNotTheFirstTwoOfTheList() {
        ok(save(owner, ready()));
        UUID second = open("Second", 600);
        ok(save(ownerOf(second), ready()));
        UUID parlour = open("Parlour", 1_990);
        ok(save(ownerOf(parlour), ready()));
        jdbc.update("UPDATE shops SET category = 'BEAUTY_PARLOUR' WHERE id = ?", parlour);
        UUID far = open("Far", 2_020);
        ok(save(ownerOf(far), ready()));
        later();
        for (int i = 0; i < 5; i++) {
            assertThat(name(home(person()))).as("the first two are in the list right below").isEqualTo("Parlour");
        }
        assertThat(all(asha)).containsExactlyInAnyOrder("New Look", "Second", "Parlour");
        assertThat(name(field(ok(get("/featured?" + HERE + "&category=MENS_SALON", asha)), "ad"))).as("no other of that kind")
                .isIn("New Look", "Second");
        assertThat(name(field(ok(get("/featured?" + HERE + "&category=BEAUTY_PARLOUR", asha)), "ad"))).isEqualTo("Parlour");
        assertThat(field(ok(get("/featured?" + HERE + "&category=SPA_WELLNESS", asha)), "ad")).isNull();
        assertThat(get("/featured?lat=51.5&lng=0.1", asha).status()).isEqualTo(400);
        assertThat(get("/featured?" + HERE, null).status()).isEqualTo(401);
    }

    @Test
    void theSalonListNeverChangesWithAnAdOrAPlan() {
        UUID second = open("Second", 600);
        UUID third = open("Third", 700);
        List<Object> before = list();
        assertThat(before).containsExactly(salon.toString(), second.toString(), third.toString());
        ok(save(ownerOf(third), ready()));
        plan(salon, null);
        later();
        assertThat(list()).isEqualTo(before);
        assertThat(name(home(asha))).isEqualTo("Third");
    }

    /** Until then she was told that we don't use her data for advertising. */
    @Test
    void noAdsForWhoHasntAgreedToThePolicyThatNamesThem() {
        ok(save(owner, ready()));
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        UUID ben = person();
        jdbc.update("DELETE FROM policy_consents WHERE user_id = ?", ben);
        agrees(ben, "CUSTOMER", "2026-12-23");
        agrees(ben, "PARTNER", ADS_VERSION);
        later();
        assertThat(home(asha)).isNotNull();
        assertThat(ok(get("/featured?" + HERE, ben))).isEqualTo(map("ad", null, "more", false));
        assertThat(all(ben)).isEmpty();
        assertThat(did(ben, card, "SHOWN")).isEqualTo(204);
        assertThat(count("salon_ad_seen")).as("nothing is kept").isZero();
        agrees(ben, "CUSTOMER", "2027-03-01");
        assertThat(home(ben)).as("a later one names them too").isNotNull();
        did(ben, card, "SHOWN");
        assertThat(count("salon_ad_seen")).isEqualTo(1);
    }

    @Test
    void salonsFullForAWeekArePassedOverHoweverManyThereAre() {
        ok(save(owner, ready()));
        for (int i = 0; i < 17; i++) {
            UUID full = open("Full " + i, 600 + i);
            ok(save(ownerOf(full), ready()));
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, starts_at, ends_at, status, created_by, "
                    + "created_at, updated_at) SELECT gen_random_uuid(), shop_id, id, 'BLOCK', 'LEAVE', ?, ?, 'BLOCKED', ?, now(), "
                    + "now() FROM salon_staff WHERE shop_id = ?", Timestamp.from(now.minus(Duration.ofDays(1))),
                    Timestamp.from(now.plus(Duration.ofDays(20))), ownerOf(full), full);
        }
        later();
        for (int i = 0; i < 5; i++) {   // each in another turn
            assertThat(name(home(person()))).isEqualTo("New Look");
        }
    }

    /** A made-up place lists every ad of a city: the numbers can't be collected that way. */
    @Test
    void theNumbersOfAHundredSalonsADay() {
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "showPhone", true)));
        later();
        String path = "/featured/" + field(home(asha), "id");
        assertThat(field(ok(get(path, asha)), "phone")).isEqualTo(phone(owner));
        for (int i = 0; i < 99; i++) {
            assertThat(limits.tryAddDistinct("owner-numbers:" + asha, "salon " + i, 100, Duration.ofDays(1))).isTrue();
        }
        assertThat(field(ok(get(path, asha)), "phone")).as("one she has already").isEqualTo(phone(owner));
        UUID ben = person();
        for (int i = 0; i < 100; i++) {
            limits.tryAddDistinct("owner-numbers:" + ben, "salon " + i, 100, Duration.ofDays(1));
        }
        Object opened = ok(get(path, ben));
        assertThat(field(opened, "available")).isEqualTo(true);
        assertThat(field(opened, "phone")).isNull();
        Object page = ok(get("/salons/" + salon, ben));
        assertThat(field(page, "name")).isEqualTo("New Look");
        assertThat(field(page, "phone")).as("counted together with the salons' pages").isNull();
        assertThat(field(ok(get("/salons/" + salon, person())), "phone")).isEqualTo(phone(owner));
    }

    // ---------- turns ----------

    @Test
    void salonsTakeTurnsDayByDayWhicheverServerAnswers() throws Exception {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            names.add("Salon " + i);
            ok(save(ownerOf(open("Salon " + i, 800 + i)), ready()));
        }
        open("Next door", 550);   // with New Look the first two of the list, neither with an ad
        later();
        List<String> shown = new ArrayList<>();
        for (int day = 0; day < 8; day++) {
            Object ad = home(asha);
            shown.add(name(ad));
            // Two phones at the same moment, and again later that day: one showing, and the ad stays
            assertThat(both(() -> seen(asha, ad, "SHOWN"), () -> seen(asha, ad, "SHOWN"))).containsExactly(204, 204);
            CLOCK.advance(Duration.ofHours(5));
            assertThat(name(home(asha))).isEqualTo(name(ad));
            seen(asha, ad, "OPENED");
            CLOCK.advance(Duration.ofHours(19));
        }
        assertThat(shown.subList(0, 4)).containsExactlyInAnyOrderElementsOf(names);
        assertThat(shown.subList(4, 8)).as("then the one seen longest ago").isEqualTo(shown.subList(0, 4));
        assertThat(count("salon_ad_seen")).as("one row a salon").isEqualTo(4);
        assertThat(count("salon_ad_seen WHERE seen_before_at = shown_at - interval '4 days'")).isEqualTo(4);
    }

    @Test
    void changingAnAdNeverJumpsTheQueue() {
        ok(save(owner, ready()));
        UUID other = open("Other", 600);
        ok(save(ownerOf(other), ready()));
        later();
        Object first = home(asha);
        seen(asha, first, "SHOWN");
        UUID his = "New Look".equals(name(first)) ? owner : ownerOf(other);
        CLOCK.advance(Duration.ofDays(1));
        String next = name(home(asha));
        assertThat(next).isNotEqualTo(name(first));
        ok(save(his, map("design", 20, "line", "BOOK_FIRST")));
        later();
        assertThat(name(home(asha))).isEqualTo(next);
        // The one she had open: not his any more
        Object old = ok(get("/featured/" + field(first, "id"), asha));
        assertThat(field(old, "available")).isEqualTo(false);
        assertThat(field(old, "ad")).isNull();
        assertThat(field(field(old, "salon"), "name")).isEqualTo(name(first));
        assertThat(get("/featured/" + UUID.randomUUID(), asha).status()).isEqualTo(404);
    }

    @Test
    void everyAdIsInTheListOnceThoughTheyAreSeenWhilePaging() {
        Set<String> names = new HashSet<>();
        for (int i = 0; i < 45; i++) {
            names.add("Salon " + i);
            ok(save(ownerOf(open("Salon " + i, 700 + i)), ready()));
        }
        later();
        // Three seen before today
        List<?> early = (List<?>) field(ok(get("/featured/all?" + HERE, asha)), "ads");
        List<String> old = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            seen(asha, early.get(i), "SHOWN");
            old.add(0, name(early.get(i)));
            CLOCK.advance(Duration.ofDays(1));
        }
        // The third page comes after midnight in India (18:30 UTC)
        CLOCK.set(CLOCK.instant().truncatedTo(java.time.temporal.ChronoUnit.DAYS).plus(Duration.ofSeconds(18 * 3600 + 29 * 60 + 15)));
        List<String> read = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String next = "";
        boolean more = true;
        while (more) {
            Object page = ok(get("/featured/all?" + HERE + next, asha));
            List<?> ads = (List<?>) field(page, "ads");
            sizes.add(ads.size());
            ads.forEach(a -> {
                read.add(name(a));
                assertThat(field(a, "seen")).as(name(a)).isEqualTo(old.contains(name(a)));
            });
            CLOCK.advance(Duration.ofSeconds(30));
            post("/featured/seen", Map.of("cards", ads.stream().map(a -> Map.of("id", field(a, "id"), "what", "SHOWN")).toList()),
                    asha);
            more = Boolean.TRUE.equals(field(page, "more"));
            next = "&after=" + field(field(ads.get(ads.size() - 1), "salon"), "id") + "&asOf=" + field(page, "asOf");
        }
        assertThat(sizes).containsExactly(20, 20, 5);
        assertThat(read).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(names);
        assertThat(read.subList(42, 45)).as("those seen before, the last one first").isEqualTo(old);
        assertThat(get("/featured/all?" + HERE + "&asOf=" + CLOCK.instant(), asha).status()).isEqualTo(400);
        assertThat(get("/featured/all?" + HERE + "&after=" + salon + "&asOf=" + CLOCK.instant().minus(Duration.ofDays(2)), asha)
                .status()).isEqualTo(400);
    }

    // ---------- what the owner is told ----------

    @Test
    void theOwnerSeesRoundedTotalsAndWhenToTryAnother() {
        ok(save(owner, ready()));
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        assertThat(totals()).as("nobody yet: not said").containsExactly("few", "few", "few", "few", "few");
        // 99 people saw it; 12 of them opened it, 6 tapped the link
        List<UUID> people = IntStream.range(0, 99).mapToObj(i -> person()).toList();
        for (int i = 0; i < 99; i++) {
            assertThat(did(people.get(i), card, i < 6 ? "LINK" : i < 12 ? "OPENED" : "SHOWN")).isEqualTo(204);
        }
        assertThat(totalsNow()).as("not today's").containsExactly("few", "few", "few", "few", "few");
        assertThat(totals()).containsExactly("90", "10", "5", "few", "few");
        // Three of the twelve open it again today: he sees no change, neither now nor tomorrow
        for (int i = 6; i < 9; i++) {
            did(people.get(i), card, "OPENED");
        }
        assertThat(totalsNow()).containsExactly("90", "10", "5", "few", "few");
        assertThat(field(mine(owner), "fewPeople")).isEqualTo(true);
        assertThat(field(mine(owner), "tryAnother")).isEqualTo(false);
        // His own people don't count, and can't be counted
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(did(helper, card, "SHOWN")).isEqualTo(204);
        assertThat(count("salon_ad_seen")).isEqualTo(99);
        did(asha, card, "SHOWN");
        assertThat(totals()).containsExactly("100", "10", "5", "few", "few");
        assertThat(field(mine(owner), "fewPeople")).isEqualTo(false);
        assertThat(field(mine(owner), "tryAnother")).isEqualTo(true);
        // Then booked: after seeing it, not cancelled
        for (int i = 0; i < 5; i++) {
            booking(people.get(i), salon, CLOCK.instant(), i == 4 ? "CANCELLED_BY_SALON" : "CONFIRMED");
        }
        booking(people.get(5), salon, now.minus(Duration.ofDays(2)), "COMPLETED");
        assertThat(totals()).containsExactly("100", "10", "5", "few", "few");
        assertThat(field(mine(owner), "tryAnother")).as("4 of 100").isEqualTo(true);
        ok(save(owner, map("design", 21, "services", List.of(service(salon, "Haircut")))));
        assertThat(field(mine(owner), "tryAnother")).as("nobody saw this one yet").isEqualTo(false);
        assertThat(field(mine(owner), "fewPeople")).isEqualTo(false);
        ok(save(owner, ready()));
        assertThat(field(mine(owner), "tryAnother")).isEqualTo(true);
        // The one the salon cancelled: she came late to it and was added as a walk-in, so she came
        assertThat(totalsNow().get(4)).isEqualTo("few");
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, created_at, "
                + "updated_at, late_booking_id) SELECT gen_random_uuid(), shop_id, staff_id, 'WALK_IN', starts_at, ends_at, 'COMPLETED', "
                + "created_by, created_at, updated_at, id FROM appointments WHERE customer_id = ?", people.get(4));
        assertThat(totalsNow().get(4)).isEqualTo("5");
        jdbc.update("DELETE FROM appointments WHERE late_booking_id IS NOT NULL");
        booking(people.get(6), salon, CLOCK.instant(), "CONFIRMED");
        assertThat(totals()).containsExactly("100", "10", "5", "few", "5");
        assertThat(field(mine(owner), "tryAnother")).isEqualTo(false);
        // Somebody of another salon is no new customer
        UUID glow = open("Glow", 700);
        TestData.member(jdbc, glow, people.get(50), "HELPER");
        assertThat(totals()).containsExactly("90", "10", "5", "few", "5");
        jdbc.update("DELETE FROM shop_members WHERE shop_id = ? AND role = 'HELPER'", glow);
        // Another design: its hundred begin anew; other words on the same one don't
        ok(save(owner, map("design", 20, "line", "BOOK_FIRST")));
        assertThat(totals()).containsExactly("100", "10", "5", "few", "5");
        CLOCK.advance(Duration.ofDays(31));
        assertThat(totals()).containsExactly("few", "few", "few", "few", "few");
        assertThat(field(mine(owner), "fewPeople")).isEqualTo(true);
    }

    @Test
    void whatIsntAnAdOnNowIsntCounted() {
        UUID photo = photo(salon);
        ok(put("/salon/cards/NEXT_VISIT", map("design", 1, "line", "CHAIR", "photoFileId", photo.toString()), owner));
        UUID reminder = jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        ok(save(owner, ready()));
        UUID ad = jdbc.queryForObject("SELECT id FROM salon_cards WHERE kind = 'NEW_PEOPLE'", UUID.class);
        did(asha, reminder, "SHOWN");
        did(asha, UUID.randomUUID(), "SHOWN");
        assertThat(count("salon_ad_seen")).isZero();
        assertThat(get("/featured/" + reminder, asha).status()).as("no ad").isEqualTo(404);
        ok(save(owner, map("design", 20, "line", "BOOK_FIRST")));
        did(asha, ad, "SHOWN");
        assertThat(count("salon_ad_seen")).as("changed while she looked").isEqualTo(1);
        CLOCK.advance(Duration.ofHours(2));
        did(person(), ad, "SHOWN");
        assertThat(count("salon_ad_seen")).isEqualTo(1);
        assertThat(did(asha, ad, "NOTHING")).isEqualTo(400);
    }

    // ---------- something wrong ----------

    @Test
    void aReportedAdComesToOurTeamAndIsTakenOffAtOnce() {
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "link", "@newlook")));
        later();
        Object ad = home(asha);
        String path = "/featured/" + field(ad, "id");
        ok(post(path + "/report", map("reason", "NOT_AS_SHOWN", "message", "It has another name"), asha));
        ok(post(path + "/report", map("reason", "NOT_AS_SHOWN", "message", "It has another name"), asha));
        assertThat(count("ticket_messages")).as("two taps").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT body FROM ticket_messages", String.class)).isEqualTo("About the ad from New Look: "
                + "The price or the salon isn't as shown.\nIt has another name");
        assertThat(field(ok(get(path, asha)), "reported")).isEqualTo(true);
        assertThat(count("salon_ad_seen")).as("a report is no showing").isZero();

        UUID support = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", support);
        List<?> reported = (List<?>) ok(get("/admin/salon-cards/reported", support));
        assertThat(reported).hasSize(1);
        assertThat(field(reported.get(0), "kind")).isEqualTo("NEW_PEOPLE");
        assertThat(field(reported.get(0), "reports")).isEqualTo(1);
        assertThat((List<?>) ok(get("/admin/salon-cards?shopId=" + salon, support))).hasSize(1);
        ok(post("/admin/salon-cards/" + field(ad, "id") + "/take-off", Map.of("reason", "LINK"), support));
        assertThat(home(asha)).as("within the minute too").isNull();
        assertThat(field(ok(get(path, asha)), "available")).isEqualTo(false);
        assertThat(field(mine(owner), "state")).isEqualTo("TAKEN_OFF");
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'SALON_CARD_OFF'", String.class))
                .startsWith("Your card for new people nearby doesn't go out any more");
        ok(post("/admin/salon-cards/" + field(ad, "id") + "/put-back", null, support));
        ok(turn(true));
        assertThat(home(asha)).isNotNull();
        // She tells us again, with the reason she meant: one row still
        CLOCK.advance(Duration.ofMinutes(2));
        ok(post(path + "/report", map("reason", "NOT_RIGHT"), asha));
        assertThat(count("salon_card_sends WHERE report_reason = 'NOT_RIGHT'")).isEqualTo(1);
        assertThat(home(asha)).isNull();
    }

    /** The rules of his other cards (SalonOwnCardsIntegrationTest), for the ad. */
    @Test
    void anAdThatIsntRightToShowGoesForWhoSaidSoThenForEverybody() {
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "link", "@newlook")));
        later();
        String id = field(home(asha), "id").toString();
        ok(post("/featured/" + id + "/report", map("reason", "NOT_RIGHT"), asha));
        assertThat(home(asha)).isNull();
        assertThat(all(asha)).isEmpty();
        assertThat(field(ok(get("/featured/" + id, asha)), "available")).isEqualTo(false);
        UUID ben = person();
        assertThat(home(ben)).isNotNull();
        for (int i = 0; i < 2; i++) {
            ok(post("/featured/" + id + "/report", map("reason", "NOT_RIGHT"), person()));
        }
        reports.hide();
        assertThat(field(mine(owner), "state")).as("three new accounts").isEqualTo("ON");
        jdbc.update("UPDATE users SET created_at = ?", Timestamp.from(now.minus(Duration.ofDays(8))));
        reports.hide();
        assertThat(home(ben)).as("within the kept minute too").isNull();
        assertThat(field(ok(get("/featured/" + id, ben)), "available")).isEqualTo(false);
        assertThat(field(mine(owner), "state")).isEqualTo("HIDDEN");
        did(ben, UUID.fromString(id), "SHOWN");
        assertThat(count("salon_ad_seen")).isZero();
    }

    /** She came as a walk-in: his messages reach her, and his ad would too. */
    @Test
    void whatSheToldUsOfInAMessageIsNotHerAdEither() {
        ok(put("/salon/cards/NEXT_VISIT", map("design", 1, "line", "CHAIR", "photoFileId", photo(salon).toString(), "link",
                "@newlook"), owner));
        ok(save(owner, map("design", 20, "line", "NEW_HERE", "link", "@newlook")));
        later();
        String path = "/featured/" + field(home(asha), "id");
        UUID send = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at) SELECT ?, id, ?, shop_id, kind, ? "
                + "FROM salon_cards WHERE kind = 'NEXT_VISIT'", send, asha, Timestamp.from(CLOCK.instant()));
        ok(post("/me/cards/" + send + "/report", map("reason", "NOT_RIGHT"), asha));
        assertThat(home(person())).as("others").isNotNull();
        assertThat(home(asha)).isNull();
        assertThat(all(asha)).isEmpty();
        Object opened = ok(get(path, asha));
        assertThat(field(opened, "available")).isEqualTo(false);
        assertThat(field(opened, "reported")).as("not of this one").isEqualTo(false);
    }

    // ---------- what ends it ----------

    @Test
    void aClosedSalonsAndADeletedPersonsRowsGo() {
        ok(save(owner, ready()));
        UUID other = open("Other", 600);
        ok(save(ownerOf(other), ready()));
        UUID ben = person();
        for (UUID who : List.of(asha, ben)) {
            for (UUID card : jdbc.queryForList("SELECT id FROM salon_cards", UUID.class)) {
                did(who, card, "SHOWN");
            }
            ok(put("/featured/hidden/" + other, null, who));
        }
        new TransactionTemplate(transactions).executeWithoutResult(
                t -> deletions.forEach(l -> l.accountDeleted(asha, CLOCK.instant())));
        assertThat(count("salon_ad_seen WHERE user_id = '" + asha + "'")).isZero();
        assertThat(count("salon_ad_hides WHERE user_id = '" + asha + "'")).isZero();
        assertThat(count("salon_ad_seen")).isEqualTo(2);

        assertThat(cleanup.runOnce()).isZero();
        TestData.unlockEditing(jdbc, redis);
        ok(post("/shops/me/close", Map.of("version", jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class,
                other)), ownerOf(other)));
        later();
        assertThat(all(person())).containsExactly("New Look");
        cleanup.runOnce();
        assertThat(jdbc.queryForList("SELECT shop_id FROM salon_ad_seen", UUID.class)).containsExactly(salon);
        assertThat(count("salon_ad_hides")).isZero();
        CLOCK.advance(Duration.ofDays(89));
        cleanup.runOnce();
        assertThat(count("salon_ad_seen")).isEqualTo(1);
        CLOCK.advance(Duration.ofDays(2));
        cleanup.runOnce();
        assertThat(count("salon_ad_seen")).isZero();
    }

    // ---------- helpers ----------

    private static Map<String, Object> ready() {
        return map("design", 20, "line", "NEW_HERE");
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private Reply save(UUID who, Map<String, Object> body) {
        return put("/salon/cards/NEW_PEOPLE", body, who);
    }

    private Reply turn(boolean on) {
        return put("/salon/cards/NEW_PEOPLE/on", Map.of("on", on), owner);
    }

    private void refused(Map<String, Object> body, String detail) {
        Reply r = save(owner, body);
        assertThat(r.status()).as(body + " " + r.text()).isEqualTo(400);
        assertThat(((Map<?, ?>) field(r.body(), "details")).containsKey(detail)).as(r.text()).isTrue();
    }

    private Object mine(UUID who) {
        return ((List<?>) field(ok(get("/salon/cards", who)), "cards")).stream()
                .filter(c -> "NEW_PEOPLE".equals(field(c, "kind"))).findFirst().orElseThrow();
    }

    /** The five totals: "few" or the number. */
    private List<String> totals() {
        CLOCK.advance(Duration.ofDays(1));   // counted up to the last midnight
        return totalsNow();
    }

    private List<String> totalsNow() {
        Object t = field(mine(owner), "last30Days");
        return java.util.stream.Stream.of("shownTo", "opened", "openedLink", "tappedCall", "booked").map(n -> field(t, n))
                .map(n -> Boolean.TRUE.equals(field(n, "fewerThan5")) ? "few" : field(n, "count").toString()).toList();
    }

    /** What is near a point is kept a minute. */
    private static void later() {
        CLOCK.advance(Duration.ofSeconds(61));
    }

    private Object home(UUID who) {
        return field(ok(get("/featured?" + HERE, who)), "ad");
    }

    /** The names on the first page of all of them. */
    private List<String> all(UUID who) {
        return ((List<?>) field(ok(get("/featured/all?" + HERE, who)), "ads")).stream()
                .map(SalonAdsIntegrationTest::name).toList();
    }

    private static String name(Object ad) {
        return field(field(ad, "salon"), "name").toString();
    }

    private static List<String> prices(Object ad) {
        return ((List<?>) field(ad, "prices")).stream().map(p -> field(p, "name")
                + (Boolean.TRUE.equals(field(p, "priceIsFrom")) ? " from " : " ") + field(p, "pricePaise")).toList();
    }

    private List<Object> list() {
        return ((List<?>) ok(get("/salons?" + HERE, asha))).stream().map(s -> field(s, "id")).toList();
    }

    private Reply seen(UUID who, Object ad, String what) {
        return post("/featured/seen", Map.of("cards", List.of(Map.of("id", field(ad, "id"), "what", what))), who);
    }

    private int did(UUID who, UUID card, String what) {
        return post("/featured/seen", Map.of("cards", List.of(Map.of("id", card, "what", what))), who).status();
    }

    /** A live men's salon on Pro so many metres north of here, with a haircut and somebody who does it all day. */
    private UUID open(String name, int metres) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, person());
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = ?, category = 'MENS_SALON', "
                + "latitude = ?, longitude = ? WHERE id = ?", name, LAT + metres / 111_195.0, LNG, id);
        plan(id, "PRO");
        UUID barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) VALUES (?, ?, 'Ravi', "
                + "true, 0, now(), now())", barber, id);
        for (int day = 1; day <= 7; day++) {
            jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) VALUES (?, ?, ?, 0, "
                    + "1440, now())", UUID.randomUUID(), id, day);
            jdbc.update("INSERT INTO staff_hours (id, staff_id, weekday, start_min, end_min) VALUES (?, ?, ?, 0, 1440)",
                    UUID.randomUUID(), barber, day);
        }
        add(id, "Haircut", 20_000);
        return id;
    }

    /** One more service, that everybody there does. */
    private UUID add(UUID shop, String name, long paise) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, "
                + "return_after_days, version, created_at, updated_at) VALUES (?, ?, ?, 30, ?, false, true, (SELECT count(*) FROM "
                + "salon_services WHERE shop_id = ?), 0, 0, now(), now())", id, shop, name, paise, shop);
        jdbc.update("INSERT INTO staff_services (id, shop_id, staff_id, service_id) SELECT gen_random_uuid(), shop_id, id, ? "
                + "FROM salon_staff WHERE shop_id = ?", id, shop);
        return id;
    }

    private UUID service(UUID shop, String name) {
        return jdbc.queryForObject("SELECT id FROM salon_services WHERE shop_id = ? AND name = ?", UUID.class, shop, name);
    }

    private void plan(UUID shop, String plan) {
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", shop);
        if (plan != null) {
            jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now())", shop, plan);
        }
    }

    private UUID photo(UUID shop) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, "
                + "created_at) VALUES (?, ?, 'SHOP_PHOTO', ?, 'image/jpeg', 10, ?, ?, now())", id, shop, "test/" + id + ".jpg",
                id.toString().replace("-", "") + "0".repeat(32), ownerOf(shop));
        jdbc.update("INSERT INTO shop_photos (shop_id, kind, file_id, position, state, in_use, shown, added_at) VALUES (?, "
                + "'INSIDE', ?, 0, 'OK', true, true, now())", shop, id);
        return id;
    }

    private void booking(UUID who, UUID shop, Instant made, String status) {
        UUID barber = jdbc.queryForObject("SELECT id FROM salon_staff WHERE shop_id = ?", UUID.class, shop);
        Instant at = made.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(40L * ++bookings));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, "
                        + "ends_at, status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, ?, "
                        + "?, ?, ?)", UUID.randomUUID(), shop, barber, who, String.format("AD%06d", bookings), Timestamp.from(at),
                Timestamp.from(at.plus(Duration.ofMinutes(30))), status, who, Timestamp.from(made), Timestamp.from(made));
    }

    private UUID ownerOf(UUID shop) {
        return jdbc.queryForObject("SELECT user_id FROM shop_members WHERE shop_id = ? AND role = 'OWNER'", UUID.class, shop);
    }

    /** New: signed up today. */
    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "94" + String.format("%08d", ++phones));
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(now == null ? FIRST_DAY : now), id);
        agrees(id, "CUSTOMER", ADS_VERSION);
        return id;
    }

    private void agrees(UUID who, String side, String version) {
        jdbc.update("INSERT INTO policy_consents (user_id, side, version, adult, accepted_at) VALUES (?, ?, ?, true, now())", who,
                side, version);
    }

    private String phone(UUID who) {
        return jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, who);
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private static Object ok(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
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

    private String token(UUID who) {
        boolean admin = !"NONE".equals(jdbc.queryForObject("SELECT admin_role FROM users WHERE id = ?", String.class, who));
        return jwt.issue(new AuthPrincipal(who, null, null, admin), sessions.currentGeneration(who)).token();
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
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> {
            int status = res.getStatusCode().value();
            String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
            return new Reply(status, text.isBlank() ? Map.of() : JSON.readValue(text, Object.class), text);
        });
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private record Reply(int status, Object body, String text) {
    }
}
