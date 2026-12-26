package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.shops.service.CityListCheckJob;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Every salon of the city (GET /salons/list) against real Postgres and Redis: the same finds as the list with a search has today,
 * a whole city page by page, its border, few or no salons, salons that change while somebody scrolls, searches from a tab, the
 * limits, and salon_list following every change.
 *
 * The customer is at 17.466, 78.365, in Hyderabad (pincode 500084); a higher latitude is further away. 506002 is Warangal's.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, CityListIntegrationTest.Fakes.class})
class CityListIntegrationTest {

    static final TestClock CLOCK = new TestClock(Instant.parse("2026-12-28T04:30:00Z"));   // a Monday, 10:00 in India
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();
    private static final String HERE = "?lat=17.466&lng=78.365";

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
    @Autowired CityListCheckJob check;
    @Autowired PlatformTransactionManager transactions;

    RestClient http;
    String base;
    UUID customer;
    int phones;

    @BeforeEach
    void setUp() {
        base = "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1";
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .build();
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        phones = 0;
        customer = person();
        aMinuteLater();   // what the test before left in memory about the city is over
    }

    // ---------- the same finds as today ----------

    @Test
    void aSearchFindsTheSameSalonsInTheSameOrderAsTodaysList() {
        String[] names = {"Raju Hair Salon", "Glow Studio", "Style Point", "Raju's Salon", "Ravi Hair Salon", "100% Style",
                "A_B Cuts", "राजू हेयर सैलून", "రాజు సెలూన్", "ராஜு சலூன்", "ರಾಜು ಸಲೂನ್", "राजू सलून", "Lakme Salon", "A\\B Salon"};
        String[][] services = {{"Haircut", "HAIRCUT"}, {"Face clean-up", "FACIAL"}, {"Eyebrow Threading/Shaping", "THREADING"},
                {"Mehendi", null}, {"Hair Spa", "HAIR_SPA"}, {"Body Massage", "MASSAGE"}, {"Shampoo", null}, {"फेशियल", null},
                {"Beard trim", "BEARD"}, {"హెయిర్ కట్", null}};
        for (int i = 0; i < 42; i++) {   // all within 2 km, where today's list finds by a service too
            UUID id = salon(names[i % names.length], lat(i * 40 + 50));
            service(id, services[i % services.length][0], true, services[i % services.length][1], i % 7 != 0);
            service(id, services[(i * 3 + 1) % services.length][0], i % 5 != 0, services[(i * 3 + 1) % services.length][1], true);
        }
        for (String q : List.of("haircut", "facial", "facal", "threding", "rajoo", "raju", "raju hair salon", "salon raju",
                "rajoo saloon", "mehndi", "head massage", "massage", "hair", "ha", "shave", "0%", "a_b", "a\\b", "%%", "xyzzy",
                "lakme salon", "राजू", "राजु", "हेयर सैलून", "రాజు", "ராஜு", "ರಾಜು", "फेशियल", "face", "acia", "spa", "కట్", "salon",
                "raju haircut", "haircut facial", "facial haircut spa", "face clean", "threding shaping")) {
            customer = person();   // 30 searches a minute each
            List<String> today = pagesToday(q);
            List<String> now = all("&q=" + enc(q));
            assertThat(now).as(q).containsExactlyElementsOf(today);
        }
    }

    @Test
    void theCardsAreTodaysWithTheNewFieldsAndWithoutTheOldLevels() {
        UUID raju = salon("Raju Hair Salon", lat(200));
        service(raju, "Haircut", true, "HAIRCUT", true);
        group(raju, 2);
        UUID brand = UUID.randomUUID();
        jdbc.update("INSERT INTO brands (id, name, name_key, created_at) VALUES (?, 'Looks', 'looks', now())", brand);
        for (UUID id : List.of(raju, salon("Looks Two", lat(300)))) {
            jdbc.update("UPDATE shops SET level = 'BIG_BRAND', brand_id = ? WHERE id = ?", brand, id);
        }
        UUID asked = salon("Not yet a brand", lat(400));
        jdbc.update("UPDATE shops SET level_requested = 'BIG_BRAND', brand_id = ? WHERE id = ?", brand, asked);

        List<?> cards = salons(list(""));
        Map<?, ?> card = (Map<?, ?>) cards.get(0);
        Map<?, ?> old = (Map<?, ?>) ((List<?>) get("/salons" + HERE).body()).get(0);
        for (String same : List.of("id", "name", "area", "distanceKm", "serviceCount", "rating",
                "openNow", "closedToday", "category")) {
            assertThat(card.get(same)).as(same).isEqualTo(old.get(same));
        }
        assertThat(((Number) card.get("distanceMetres")).doubleValue()).isCloseTo(((Number) old.get("distanceMetres"))
                .doubleValue(), org.assertj.core.data.Offset.offset(0.001));
        assertThat(card.get("priceGroup")).isEqualTo("MID");
        assertThat(card.get("brand")).isEqualTo(Map.of("name", "Looks", "branches", 2));
        assertThat(card.containsKey("photoSmallUrl")).isTrue();
        assertThat(card.get("knownFor")).isEqualTo(List.of());
        assertThat(card.containsKey("level")).isFalse();
        assertThat(card.containsKey("farInCity")).isFalse();
        assertThat(field(cards.get(2), "brand")).isNull();
    }

    @Test
    void theTwoPricesAndWhetherTheOfferStillHasAFreeTimeToday() {
        UUID id = salon("Glow Studio", lat(100));
        kind(id, "BEAUTY_PARLOUR");
        for (String name : List.of("Manicure", "Facial", "Eyebrow threading", "Waxing", "Pedicure")) {
            service(id, name, true, null, true);
        }
        jdbc.update("UPDATE salon_services SET sort_order = CASE name WHEN 'Manicure' THEN 0 WHEN 'Waxing' THEN 1 WHEN 'Pedicure' "
                + "THEN 2 WHEN 'Facial' THEN 8 ELSE 9 END WHERE shop_id = ?", id);
        assertThat(prices(list(""))).containsExactly("Eyebrow threading", "Facial");   // a parlour's most common, not the first typed
        assertThat(prices(list("&q=waxing"))).containsExactly("Waxing", "Eyebrow threading");
        assertThat(prices(list("&q=glow"))).containsExactly("Eyebrow threading", "Facial");
        assertThat(field(salons(list("")).get(0), "offerFreeToday")).isNull();

        // Its barber works 10:00 to 20:00 today; it is 10:01
        UUID offer = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, from_min, to_min, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-28', '2026-12-29', 840, 1020, 0, ?, now())",
                offer, id, customer);
        jdbc.update("INSERT INTO salon_offer_prices (offer_id, service_id, list_price_paise, offer_price_paise, price_is_from, "
                + "lowest_price_paise, lowest_is_from, full_30_days) SELECT ?, v.id, 15000, 12000, false, 15000, false, true "
                + "FROM salon_services v WHERE v.shop_id = ?", offer, id);
        jdbc.update("UPDATE salon_offers SET prices_fixed_at = now() WHERE id = ?", offer);
        CLOCK.set(Instant.parse("2026-12-28T06:30:00Z"));
        assertThat(field(salons(list("")).get(0), "offerFreeToday")).isEqualTo(true);
        CLOCK.set(Instant.parse("2026-12-28T11:20:00Z"));   // 16:50: nothing of 30 minutes starts before 17:00 any more
        assertThat(field(salons(list("")).get(0), "offerFreeToday")).isEqualTo(false);
    }

    private static List<String> prices(Object page) {
        return ((List<?>) field(salons(page).get(0), "prices")).stream().map(p -> (String) field(p, "name")).toList();
    }

    // ---------- the whole city ----------

    @Test
    void theWholeCityPageByPageEachSalonOnceNearestFirstAlsoFiftyInOneBuilding() {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            expected.add(salon("Near " + i, lat(100 + i * 90)).toString());
        }
        List<String> building = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            building.add(salon("Mall " + i, lat(5_000)).toString());
        }
        expected.addAll(building.stream().sorted().toList());   // the same distance: by id, as Postgres orders uuids
        for (int i = 0; i < 20; i++) {
            expected.add(salonIn("Far " + i, lat(20_000 + i * 300), "78.365", i % 2 == 0 ? "500003" : "500087").toString());
        }
        assertThat(all("")).containsExactlyElementsOf(expected);
        assertThat(field(list(""), "scope")).isEqualTo("CITY");
        assertThat(field(list(""), "city")).isEqualTo("Hyderabad");
        // Exactly a full page: no empty one after it
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE name NOT LIKE 'Near%' AND name NOT LIKE 'Far %'");
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE name LIKE 'Far 1_'");
        Object page = list("");
        assertThat(salons(page)).hasSize(30);
        assertThat(field(page, "next")).isNull();
    }

    @Test
    void theBorderTwoKilometresAcrossItAndASmallTownBesideABigCityToItsLastPage() {
        UUID mine = salon("Mine", lat(1_950));
        UUID across = salonIn("Across, near", lat(1_900), "78.365", "506002");
        salonIn("Across, too far", lat(2_100), "78.365", "506002");
        UUID far = salon("Mine, far", lat(9_000));
        assertThat(ids(list(""))).containsExactly(across.toString(), mine.toString(), far.toString());
        assertThat(count("")).isEqualTo(3);

        // From the other side: the town's own to the last, and never the big city's beyond 2 km
        String there = "?lat=17.97&lng=79.6";
        List<String> town = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            town.add(salonIn("Town " + i, new BigDecimal("17.9701").add(new BigDecimal("0.0005").multiply(BigDecimal.valueOf(i)))
                    .toPlainString(), "79.6", "506002").toString());
        }
        UUID stranger = salonIn("Hyderabad's, next door", "17.9700", "79.6", "500003");
        List<String> all = walk("/salons/list" + there, "");
        assertThat(all.get(0)).isEqualTo(stranger.toString());
        assertThat(all.subList(1, 41)).containsExactlyElementsOf(town);
        assertThat(all).hasSize(43).doesNotHaveDuplicates();   // and Warangal's two of above, 130 km away
        assertThat(field(get("/salons/list" + there).body(), "city")).isEqualTo("Warangal");
    }

    @Test
    void aPincodeNobodyKnowsTakesTheNearestKnownOnesCity() {
        UUID odd = salonIn("Odd pincode", lat(4_000), "78.365", "999999");
        assertThat(ids(list(""))).containsExactly(odd.toString());
    }

    @Test
    void aCityWithNoSalonGivesTheNearestOnesAndSoDoesAPointInNoCity() {
        Object empty = list("");
        assertThat(salons(empty)).isEmpty();
        assertThat(field(empty, "scope")).isEqualTo("NEAREST_NO_SALON_IN_CITY");
        assertThat(field(empty, "cityTotal")).isEqualTo(0);
        assertThat(field(empty, "tabs")).isEqualTo(List.of());

        List<String> warangal = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            warangal.add(salonIn("Warangal " + i, new BigDecimal("17.90").add(new BigDecimal("0.001")
                    .multiply(BigDecimal.valueOf(i))).toPlainString(), "79.59", "506002").toString());
        }
        aMinuteLater();
        assertThat(all("")).containsExactlyInAnyOrderElementsOf(warangal);
        assertThat(field(list(""), "city")).isEqualTo("Hyderabad");
        assertThat(all("&q=warangal")).hasSize(35);

        Object sea = get("/salons/list?lat=15&lng=70").body();
        assertThat(field(sea, "scope")).isEqualTo("NEAREST_CITY_UNKNOWN");
        assertThat(field(sea, "city")).isNull();
        assertThat(field(sea, "cityTotal")).isNull();
        assertThat(salons(sea)).hasSize(30);

        // One opens in Hyderabad: its city from then on, though a page of before still finishes everywhere
        String next = (String) field(list(""), "next");
        UUID first = salon("First here", lat(7_000));
        aMinuteLater();
        Object page = list("");
        assertThat(ids(page)).containsExactly(first.toString());
        assertThat(field(page, "scope")).isEqualTo("CITY");
        assertThat(field(page, "cityTotal")).isEqualTo(1);
        assertThat(salons(list("&cursor=" + next))).hasSize(5);
        // And pauses: seen at once, not a minute later
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())", first,
                java.sql.Timestamp.from(CLOCK.instant().plusSeconds(3_600)), customer);
        assertThat(field(list(""), "scope")).isEqualTo("NEAREST_NO_SALON_IN_CITY");
    }

    @Test
    void tabsFromTenSalonsInTwoGroupsAndOnlyThoseWithASalon() {
        for (int i = 0; i < 9; i++) {
            group(salon("Salon " + i, lat(100 + i * 500)), i < 5 ? 1 : 3);
        }
        Object nine = list("");
        assertThat(field(nine, "tabs")).isEqualTo(List.of());
        assertThat(field(nine, "cityTotal")).isEqualTo(9);
        UUID tenth = salon("Without a group", lat(9_000));
        aMinuteLater();
        Object ten = list("");
        assertThat(field(ten, "tabs")).isEqualTo(List.of("POCKET", "HIGHER"));
        assertThat(field(ten, "cityTotal")).isNull();
        // One without a group: in All, in no tab
        assertThat(ids(ten)).contains(tenth.toString());
        assertThat(ids(list("&group=POCKET"))).hasSize(5);
        assertThat(field(list("&group=POCKET"), "shownGroup")).isEqualTo("POCKET");
        assertThat(ids(list("&group=HIGHER"))).hasSize(4).doesNotContain(tenth.toString());
        assertThat(salons(list("&group=MID"))).isEmpty();
        // All of one group: no tabs
        jdbc.update("UPDATE salon_price_groups SET price_group = 1");
        aMinuteLater();
        assertThat(field(list(""), "tabs")).isEqualTo(List.of());
    }

    // ---------- while somebody scrolls ----------

    @Test
    void salonsThatChangeBetweenTwoPagesAreNeverShownTwiceAndTheOthersNeverMissed() {
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            all.add(salon("Salon " + i, lat(100 + i * 200)));
            group(all.get(i), 1);
        }
        Object first = list("");
        List<String> seen = new ArrayList<>(ids(first));
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", all.get(29));   // the one the cursor stands on
        jdbc.update("UPDATE shops SET status = 'CLOSED' WHERE id = ?", all.get(35));
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())",
                all.get(40), java.sql.Timestamp.from(CLOCK.instant().plusSeconds(3_600)), customer);
        jdbc.update("UPDATE shops SET latitude = ? WHERE id = ?", new BigDecimal(lat(50)), all.get(45));   // moved, now before
        jdbc.update("UPDATE shops SET name = 'New name' WHERE id = ?", all.get(50));
        group(all.get(51), 3);
        salon("Opened behind them", lat(150));
        UUID ahead = salon("Opened ahead", lat(12_950));

        String next = (String) field(first, "next");
        while (next != null) {
            Object page = list("&cursor=" + next);
            assertThat(field(page, "tabs")).isNull();   // the first page's only
            seen.addAll(ids(page));
            next = (String) field(page, "next");
        }
        List<String> expected = new ArrayList<>(all.stream().map(UUID::toString).toList());
        List.of(35, 40, 45).forEach(i -> expected.remove(all.get(i).toString()));
        expected.add(ahead.toString());
        assertThat(seen).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
    }

    // ---------- a search from a tab ----------

    @Test
    void aNameFromATabStaysMovesOrGoesToAll() {
        UUID here = salon("Raju Hair Salon", lat(100));
        group(here, 1);
        UUID glow = salon("Glow Studio", lat(200));
        group(glow, 3);
        UUID none = salon("Kiran Cuts", lat(300));

        Object stays = list("&group=POCKET&q=raju");
        moved(stays, "POCKET", null, "NAME", here);
        moved(list("&group=POCKET&q=glow"), "HIGHER", Map.of("where", "GROUP", "group", "HIGHER"), "NAME", glow);
        moved(list("&group=POCKET&q=kiran"), null, IN_ALL, "NAME", none);   // only without a group: All
        moved(list("&q=glow"), null, null, "NAME", glow);   // in All it stays in All
        Object nowhere = list("&group=POCKET&q=nobody");
        assertThat(salons(nowhere)).isEmpty();
        assertThat(field(nowhere, "shownGroup")).isEqualTo("POCKET");
        assertThat(field(nowhere, "foundIn")).isNull();
        assertThat(field(nowhere, "matchedBy")).isNull();

        // Also in another group: a name goes to All though the tab has one
        UUID other = salon("Raju Royal", lat(400));
        group(other, 3);
        moved(list("&group=POCKET&q=raju"), null, IN_ALL, "NAME", here, other);
    }

    @Test
    void aServiceStaysInTheTabWhileAnythingIsThereAndKeepsTheFilters() {
        UUID cheap = salon("Glow Studio", lat(100));
        group(cheap, 1);
        kind(cheap, "BEAUTY_PARLOUR");
        service(cheap, "Facial", true, "FACIAL", true);
        UUID dear = salon("Style Point", lat(9_000));   // far beyond 2 km: the whole city
        group(dear, 3);
        kind(dear, "UNISEX_SALON");
        service(dear, "Gold Facial", true, "FACIAL", true);
        service(dear, "Keratin", true, null, true);

        moved(list("&group=POCKET&q=facial"), "POCKET", null, "SERVICE", cheap);
        moved(list("&q=facial"), null, null, "SERVICE", cheap, dear);
        moved(list("&group=MID&q=facial"), null, IN_ALL, "SERVICE", cheap, dear);
        moved(list("&group=POCKET&q=keratin"), "HIGHER", Map.of("where", "GROUP", "group", "HIGHER"), "SERVICE", dear);
        moved(list("&q=keratin"), null, null, "SERVICE", dear);
        // The filter counts for a service
        Object filtered = list("&q=facial&category=UNISEX_SALON");
        moved(filtered, null, null, "SERVICE", dear);
        assertThat(field(filtered, "filtersIgnored")).isEqualTo(false);
        // ... and not for a name
        Object name = list("&q=glow&category=UNISEX_SALON");
        moved(name, null, null, "NAME", cheap);
        assertThat(field(name, "filtersIgnored")).isEqualTo(true);
        // As the app says, whatever the words look like
        assertThat(field(list("&q=facial&qKind=NAME&category=UNISEX_SALON"), "filtersIgnored")).isEqualTo(true);
        assertThat(ids(list("&q=facial&qKind=NAME&category=UNISEX_SALON"))).hasSize(2);
        assertThat(salons(list("&q=glow&qKind=SERVICE&category=UNISEX_SALON"))).isEmpty();
    }

    /** 67 names, 2 of them in the tab he tapped: he sees those two, not a search that jumps away again. */
    @Test
    void aTabTappedDuringASearchIsObeyed() {
        for (int i = 0; i < 65; i++) {
            group(salon("Lakme " + i, lat(100 + i * 100)), 1);
        }
        UUID near = salon("Lakme Royal", lat(3_050));
        group(near, 3);
        UUID far = salon("Lakme Grand", lat(9_000));
        group(far, 3);
        service(far, "Keratin", true, null, true);

        moved(list("&group=HIGHER&q=lakme&stayInGroup=true"), "HIGHER", null, "NAME", near, far);
        moved(list("&group=HIGHER&q=lakme&qKind=NAME&stayInGroup=true"), "HIGHER", null, "NAME", near, far);
        assertThat(field(list("&group=HIGHER&q=lakme&stayInGroup=true"), "next")).isNull();
        assertThat(field(list("&group=HIGHER&q=lakme&stayInGroup=true"), "allCount")).isNull();
        assertThat(count("&group=HIGHER&q=lakme&stayInGroup=true")).isEqualTo(2);
        // The big tab, page after page, with nothing of the other one
        assertThat(all("&group=POCKET&q=lakme&stayInGroup=true")).hasSize(65).doesNotHaveDuplicates()
                .doesNotContain(near.toString(), far.toString());
        // A name leaves the filters out, as ever
        assertThat(field(list("&group=HIGHER&q=lakme&category=SPA_WELLNESS&stayInGroup=true"), "filtersIgnored")).isEqualTo(true);

        // None there: said, with how many there are in all; for a service too
        Object none = list("&group=MID&q=lakme&stayInGroup=true");
        assertThat(salons(none)).isEmpty();
        assertThat(field(none, "shownGroup")).isEqualTo("MID");
        assertThat(field(none, "foundIn")).isNull();
        assertThat(field(none, "allCount")).isEqualTo(67);
        Object service = list("&group=POCKET&q=keratin&stayInGroup=true");
        assertThat(salons(service)).isEmpty();
        assertThat(field(service, "foundIn")).isNull();
        assertThat(field(service, "allCount")).isEqualTo(1);

        // Without it nothing changed, nor does it do anything without a tab or a search
        Object before = list("&group=HIGHER&q=lakme");
        assertThat(field(before, "foundIn")).isEqualTo(IN_ALL);
        assertThat(salons(before)).hasSize(30);
        assertThat(field(before, "allCount")).isNull();
        assertThat(ids(list("&q=lakme&stayInGroup=true"))).isEqualTo(ids(list("&q=lakme")));
        assertThat(ids(list("&group=HIGHER&stayInGroup=true"))).isEqualTo(ids(list("&group=HIGHER")));
    }

    @Test
    void aSearchThatMovedGoesOnInItsNewTabOnTheNextPages() {
        for (int i = 0; i < 35; i++) {
            group(salon("Lakme " + i, lat(100 + i * 300)), 3);
        }
        group(salon("Raju", lat(50)), 1);
        Object first = list("&group=POCKET&q=lakme&category=SPA_WELLNESS");   // the filter is left out on both pages
        assertThat(field(first, "shownGroup")).isEqualTo("HIGHER");
        assertThat(salons(first)).hasSize(30);
        Object second = list("&group=POCKET&q=lakme&category=SPA_WELLNESS&cursor=" + field(first, "next"));
        assertThat(salons(second)).hasSize(5);
        assertThat(field(second, "shownGroup")).isEqualTo("HIGHER");
        assertThat(field(second, "filtersIgnored")).isEqualTo(true);
        assertThat(field(second, "next")).isNull();
    }

    @Test
    void filtersForTheKindAndForWomenStaffAndHowManyThereAreInAll() {
        UUID parlour = salon("Glow Studio", lat(100));
        kind(parlour, "BEAUTY_PARLOUR");
        group(parlour, 1);
        UUID mens = salon("Raju", lat(200));
        kind(mens, "MENS_SALON");
        group(mens, 3);
        service(parlour, "Facial", true, null, true);
        UUID someone = jdbc.queryForObject("SELECT user_id FROM shop_members WHERE shop_id = ?", UUID.class, parlour);
        jdbc.update("INSERT INTO salon_pages (shop_id, updated_by, updated_at) VALUES (?, ?, now())", parlour, someone);
        jdbc.update("INSERT INTO salon_women_staff (staff_id, shop_id, said_yes_at, told_by) SELECT id, shop_id, now(), ? FROM salon_staff "
                + "WHERE shop_id = ?", someone, parlour);

        assertThat(ids(list("&category=MENS_SALON"))).containsExactly(mens.toString());
        assertThat(ids(list("&category=MENS_SALON&category=BEAUTY_PARLOUR"))).hasSize(2);
        assertThat(ids(list("&womenStaff=true"))).containsExactly(parlour.toString());
        Object none = list("&womenStaff=true&group=HIGHER");
        assertThat(salons(none)).isEmpty();
        assertThat(field(none, "allCount")).isEqualTo(1);
        assertThat(field(list("&womenStaff=true"), "allCount")).isNull();
        assertThat(count("&womenStaff=true")).isEqualTo(1);
        assertThat(count("&group=HIGHER")).isEqualTo(1);
        // The salon changes otherwise: what was said of its staff stays
        jdbc.update("UPDATE shops SET name = 'Glow Two' WHERE id = ?", parlour);
        assertThat(ids(list("&womenStaff=true"))).containsExactly(parlour.toString());
    }

    @Test
    void theCountStopsAtAHundred() {
        for (int i = 0; i < 101; i++) {
            salon("Salon " + i, lat(100 + i * 10));
        }
        Reply r = get("/salons/list/count" + HERE);
        assertThat(field(r.body(), "count")).isEqualTo(100);
        assertThat(field(r.body(), "more")).isEqualTo(true);
    }

    @Test
    void aTestSalonIsOnlyForTestAccounts() {
        UUID id = salon("Play review", lat(100));
        jdbc.update("UPDATE users SET test_account = true WHERE id = (SELECT user_id FROM shop_members WHERE shop_id = ?)", id);
        assertThat(field(list(""), "cityTotal")).isEqualTo(0);
        assertThat(salons(list(""))).isEmpty();
        jdbc.update("UPDATE users SET test_account = true WHERE id = ?", customer);
        assertThat(ids(list(""))).containsExactly(id.toString());
    }

    // ---------- limits and what is refused ----------

    @Test
    void sixtyPagesAMinuteAndAHundredADayThenRetryAfter() {
        for (int i = 0; i < 60; i++) {
            assertThat(get("/salons/list" + HERE).status()).isEqualTo(200);
        }
        Reply over = get("/salons/list" + HERE);
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(Long.parseLong(over.retryAfter())).isBetween(1L, 60L);
        assertThat(get("/salons" + HERE).status()).isEqualTo(200);   // the older app's address has no such limit

        customer = person();
        redis.opsForValue().set("rl:salon-list-day:" + customer, "99", Duration.ofHours(5));
        assertThat(get("/salons/list" + HERE).status()).isEqualTo(200);
        Reply day = get("/salons/list" + HERE);
        assertThat(day.status()).isEqualTo(429);
        assertThat(Long.parseLong(day.retryAfter())).isGreaterThan(3_600);
    }

    @Test
    void thirtyNewSearchesAMinuteButTheirNextPagesArentCountedAsSearches() {
        for (int i = 0; i < 35; i++) {
            salon("Lakme " + i, lat(100 + i * 10));
        }
        String next = (String) field(list("&q=lakme"), "next");
        for (int i = 0; i < 29; i++) {
            assertThat(get("/salons/list" + HERE + "&q=lakme").status()).isEqualTo(200);
        }
        assertThat(get("/salons/list" + HERE + "&q=lakme").status()).isEqualTo(429);
        assertThat(get("/salons/list" + HERE + "&q=lakme&cursor=" + next).status()).isEqualTo(200);
    }

    @Test
    void whatIsRefused() {
        refused("?lat=51.5&lng=0.1", "lat");
        refused(HERE + "&q=r", "q");
        refused(HERE + "&cursor=1C0-abc", "cursor");
        assertThat(get("/salons/list" + HERE + "&group=PREMIUM").status()).isEqualTo(400);
        assertThat(get("/salons/list?lat=17").status()).isEqualTo(400);
    }

    private void refused(String query, String field) {
        Reply r = get("/salons/list" + query);
        assertThat(r.status()).as(query).isEqualTo(400);
        assertThat(field(r.body(), "code")).isEqualTo("VALIDATION_FAILED");
        assertThat(((Map<?, ?>) field(r.body(), "details")).containsKey(field)).as(r.text()).isTrue();
    }

    @Test
    void aSlowDatabaseEndsTheListAfterASecondNotFive() throws Exception {
        salon("Raju", lat(100));
        list("");   // the city's facts are in memory now
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<?> holding = other.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(t -> {
                jdbc.execute("LOCK TABLE salon_list IN ACCESS EXCLUSIVE MODE");
                locked.countDown();
                try {
                    done.await(20, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            locked.await();
            long start = System.nanoTime();
            Reply slow = get("/salons/list" + HERE);
            assertThat(slow.status()).as(slow.text()).isEqualTo(503);
            assertThat(field(slow.body(), "code")).isEqualTo("SERVICE_BUSY");
            assertThat(slow.retryAfter()).isNotNull();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(3_500));
            done.countDown();
            holding.get();
        } finally {
            done.countDown();
            other.shutdownNow();
        }
        assertThat(salons(list(""))).hasSize(1);
    }

    // ---------- salon_list follows every change ----------

    @Test
    void theListFollowsEveryChangeAndTheNightlyCompareFindsNothing() {
        UUID id = salon("Raju", lat(100));
        UUID facial = service(id, "Facial", true, "FACIAL", true);
        assertThat(all("&q=facial")).hasSize(1);
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", facial);
        assertThat(all("&q=facial")).isEmpty();
        jdbc.update("UPDATE salon_services SET active = true, name = 'Clean-up', icon = NULL WHERE id = ?", facial);
        assertThat(all("&q=clean-up")).hasSize(1);
        jdbc.update("DELETE FROM staff_hours");   // nobody can be booked for it
        assertThat(all("&q=clean-up")).isEmpty();
        jdbc.update("UPDATE shops SET name = 'Kiran' WHERE id = ?", id);
        assertThat(all("&q=raju")).isEmpty();
        assertThat(all("&q=kiran")).hasSize(1);
        jdbc.update("UPDATE shops SET pincode = '506002', latitude = 17.97, longitude = 79.6 WHERE id = ?", id);
        assertThat(field(list(""), "scope")).isEqualTo("NEAREST_NO_SALON_IN_CITY");
        assertThat(jdbc.queryForObject("SELECT c.name FROM salon_list l JOIN list_cities c ON c.id = l.city_id", String.class))
                .isEqualTo("Warangal");
        for (String gone : List.of("SUSPENDED", "DRAFT", "CLOSED")) {
            jdbc.update("UPDATE shops SET status = ? WHERE id = ?", gone, id);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM salon_list", Integer.class)).as(gone).isZero();
            jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", id);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM salon_list", Integer.class)).isEqualTo(1);
        }
        assertThat(check.runOnce()).isZero();

        // Wrong rows put in by hand: found and put right
        UUID other = salon("Glow", lat(200));
        jdbc.update("UPDATE salon_list SET words = 'x' WHERE shop_id = ?", id);
        jdbc.update("DELETE FROM salon_list WHERE shop_id = ?", other);
        UUID ghost = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_list (shop_id, location, words, icons) SELECT ?, location, words, icons FROM salon_list "
                + "LIMIT 1", ghost);
        assertThat(check.runOnce()).isEqualTo(3);
        assertThat(check.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM salon_list", Integer.class)).isEqualTo(2);
    }

    /** Siddharth's N3. */
    @Test
    void wordsNoSalonUsesAnyMoreGoAtNight() {
        UUID id = salon("Zarafshan Zenith", lat(100));
        salon("Zenith Two", lat(200));
        jdbc.update("UPDATE shops SET name = 'Kiran' WHERE id = ?", id);
        assertThat(check.forgetWords()).isPositive();
        assertThat(jdbc.queryForList("SELECT DISTINCT word FROM salon_list_words", String.class)).contains("kiran", "zenith", "two")
                .doesNotContain("zarafshan");
        assertThat(check.forgetWords()).isZero();
        assertThat(all("&q=zenit")).as("near spellings still work").hasSize(1);
    }

    @Test
    void twoKindsOfChangeToTheSameSalonsAtOnceLeaveNoWrongRowAndNoDeadlock() throws Exception {
        List<UUID> all = new ArrayList<>();
        Map<UUID, UUID> services = new HashMap<>();
        for (int i = 0; i < 6; i++) {
            UUID id = salon("Salon " + i, lat(100 + i * 100));
            all.add(id);
            services.put(id, service(id, "Service", true, null, true));
            group(id, 1);
        }
        ExecutorService threads = Executors.newFixedThreadPool(6);
        List<Future<?>> running = new ArrayList<>();
        for (int t = 0; t < 6; t++) {
            int me = t;
            running.add(threads.submit(() -> {
                TransactionTemplate tx = new TransactionTemplate(transactions);
                for (int i = 0; i < 60; i++) {
                    UUID id = all.get((i * 5 + me) % 6);
                    int n = i;
                    tx.executeWithoutResult(s -> {
                        switch (me % 3) {
                            case 0 -> {
                                jdbc.update("UPDATE shops SET name = ? WHERE id = ?", "Name " + me + " " + n, id);
                                jdbc.update("UPDATE salon_services SET name = ? WHERE id = ?", "S " + n, services.get(id));
                            }
                            case 1 -> jdbc.update("UPDATE salon_services SET name = ? WHERE id = ?", "Other " + n, services.get(id));
                            default -> group(id, 1 + n % 3);
                        }
                    });
                }
            }));
        }
        for (Future<?> f : running) {
            f.get();   // a deadlock would throw here
        }
        threads.shutdown();
        assertThat(check.runOnce()).isZero();
    }

    @Test
    void aRowThatCantBeMadeUndoesTheChangeWithIt() {
        UUID id = salon("Raju", lat(100));
        jdbc.execute("ALTER TABLE salon_list ADD CONSTRAINT ck_for_this_test CHECK (words NOT LIKE '%forbidden%')");
        try {
            assertThatThrownBy(() -> jdbc.update("UPDATE shops SET name = 'Forbidden' WHERE id = ?", id))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE salon_list DROP CONSTRAINT ck_for_this_test");
        }
        assertThat(jdbc.queryForObject("SELECT name FROM shops WHERE id = ?", String.class, id)).isEqualTo("Raju");
        assertThat(check.runOnce()).isZero();
    }

    // ---------- helpers ----------

    private static final Map<String, Object> IN_ALL = inAll();

    private static Map<String, Object> inAll() {
        Map<String, Object> out = new HashMap<>();
        out.put("where", "ALL");
        out.put("group", null);
        return out;
    }

    private static void moved(Object page, String shown, Object foundIn, String matchedBy, UUID... salons) {
        assertThat(field(page, "shownGroup")).isEqualTo(shown);
        assertThat(field(page, "foundIn")).isEqualTo(foundIn);
        assertThat(field(page, "matchedBy")).isEqualTo(matchedBy);
        assertThat(ids(page)).containsExactlyElementsOf(java.util.Arrays.stream(salons).map(UUID::toString).toList());
    }

    /** What the server keeps for a minute about a city is over. */
    private static void aMinuteLater() {
        CLOCK.advance(Duration.ofSeconds(61));
    }

    /** The latitude so many metres north of the customer. */
    private static String lat(int metres) {
        return BigDecimal.valueOf(17.466 + metres / 111_195.0).setScale(6, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "95" + String.format("%08d", ++phones));
        return id;
    }

    /** A live salon with one working barber, at this latitude. */
    private UUID salon(String name, String latitude) {
        return salonIn(name, latitude, "78.365", "500084");
    }

    private UUID salonIn(String name, String latitude, String longitude, String pincode) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, person());
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = ?, latitude = ?, longitude = ?, pincode = ? WHERE id = ?",
                name, new BigDecimal(latitude), new BigDecimal(longitude), pincode, id);
        UUID barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Barber', true, 0, now(), now())", barber, id);
        jdbc.update("INSERT INTO staff_hours (id, staff_id, weekday, start_min, end_min) VALUES (?, ?, 1, 600, 1200)",
                UUID.randomUUID(), barber);
        return id;
    }

    private UUID service(UUID shop, String name, boolean active, String icon, boolean done) {
        UUID id = UUID.randomUUID();
        // The same service twice in a salon can't be active
        boolean on = active && jdbc.queryForObject("SELECT count(*) FROM salon_services WHERE shop_id = ? AND active "
                + "AND lower(name) = lower(?)", Integer.class, shop, name) == 0;
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, "
                + "version, created_at, updated_at, icon) VALUES (?, ?, ?, 30, 15000, false, ?, 0, 0, now(), now(), ?)", id, shop,
                name, on, icon);
        if (done) {
            jdbc.update("INSERT INTO staff_services (id, shop_id, staff_id, service_id) SELECT ?, ?, id, ? FROM salon_staff "
                    + "WHERE shop_id = ?", UUID.randomUUID(), shop, id, shop);
        }
        return id;
    }

    private void kind(UUID shop, String category) {
        jdbc.update("UPDATE shops SET category = ? WHERE id = ?", category, shop);
    }

    private void group(UUID shop, int number) {
        jdbc.update("INSERT INTO salon_price_groups (shop_id, price_group, follows_until, checked_at) VALUES (?, ?, now(), now()) "
                + "ON CONFLICT (shop_id) DO UPDATE SET price_group = EXCLUDED.price_group", shop, number);
    }

    private Object list(String more) {
        Reply r = get("/salons/list" + HERE + more);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private int count(String more) {
        Reply r = get("/salons/list/count" + HERE + more);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (Integer) field(r.body(), "count");
    }

    private List<String> walk(String path, String more) {
        List<String> out = new ArrayList<>();
        String next = "";
        while (next != null) {
            Reply r = get(path + more + (next.isEmpty() ? "" : "&cursor=" + next));
            assertThat(r.status()).as(r.text()).isEqualTo(200);
            out.addAll(ids(r.body()));
            next = (String) field(r.body(), "next");
        }
        return out;
    }

    /** Every page of the list, one after the other. */
    private List<String> all(String more) {
        return walk("/salons/list" + HERE, more);
    }

    /** Every page of the list as older apps read it. */
    private List<String> pagesToday(String q) {
        List<String> out = new ArrayList<>();
        Object last = null;
        do {
            String after = last == null ? "" : "&afterDistance=" + field(last, "distanceMetres") + "&afterId=" + field(last, "id");
            List<?> page = (List<?>) get("/salons" + HERE + "&q=" + enc(q) + after).body();
            page.forEach(c -> out.add((String) field(c, "id")));
            last = page.size() < 30 ? null : page.get(29);
        } while (last != null);
        return out;
    }

    private static String enc(String q) {
        return URLEncoder.encode(q, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static List<?> salons(Object page) {
        return (List<?>) field(page, "salons");
    }

    private static List<String> ids(Object page) {
        return salons(page).stream().map(x -> (String) field(x, "id")).toList();
    }

    private String token(UUID who) {
        return jwt.issue(new AuthPrincipal(who, null, null, false), sessions.currentGeneration(who)).token();
    }

    private Reply get(String path) {
        return http.get().uri(URI.create(base + path)).headers(h -> h.setBearerAuth(token(customer)))
                .exchange((rq, res) -> {
                    int status = res.getStatusCode().value();
                    String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
                    return new Reply(status, text.isBlank() ? Map.of() : JSON.readValue(text, Object.class), text,
                            res.getHeaders().getFirst("Retry-After"));
                });
    }

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private record Reply(int status, Object body, String text, String retryAfter) {
    }
}
