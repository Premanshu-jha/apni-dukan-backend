package in.apnidukan.shops;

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
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A salon's level and brand, and its photos one by one: what the owner sends, what our team decides and what customers see,
 * end to end against real Postgres and Redis. "Now" is Tuesday 10 Nov 2026, 10:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonPhotosAndLevelIntegrationTest.Fakes.class})
class SalonPhotosAndLevelIntegrationTest {

    static final TestClock CLOCK = new TestClock(Instant.parse("2026-11-10T04:30:00Z"));
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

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
        TestContainers.register(registry, true);   // has kirana cases: kirana on
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID admin;
    UUID ownerPhoto;
    UUID front;
    List<UUID> inside;
    int phones;

    /** A new salon (a draft) with services, hours, its owner's photo, its front photo, a video and two inside photos. */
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
        admin = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        owner = person();
        salon = draft(owner, "Sharma Hair");
        ownerPhoto = file(salon, owner, "OWNER_PHOTO", "image/jpeg");
        front = photo();
        inside = List.of(photo(), photo());
        Reply r = put("/shops/me/photos", Map.of("version", version(), "ownerPhotoFileId", ownerPhoto, "shopPhotoFileId",
                front, "insidePhotoFileIds", inside, "fromCamera", List.of(front, inside.get(0))), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    // ---------- level and brand ----------

    @Test
    void anOrdinaryLevelIsTheSalonsAtOnceAndABrandsNeedsItsNamesAndWaits() {
        Reply r = edit(Map.of("level", "PREMIUM"));
        assertThat(field(r.body(), "level")).as(r.text()).isEqualTo("PREMIUM");
        assertThat(field(r.body(), "levelRequested")).isNull();

        Reply noNames = patch(Map.of("level", "BIG_BRAND"));
        assertThat(noNames.status()).isEqualTo(400);
        assertThat(noNames.text()).contains("brandName");
        Reply noBranch = patch(Map.of("level", "BIG_BRAND", "brandName", "Looks"));
        assertThat(noBranch.status()).isEqualTo(400);
        assertThat(noBranch.text()).contains("branchName");
        assertThat(patch(Map.of("level", "LUXURY")).status()).isEqualTo(400);

        Reply brand = edit(Map.of("level", "BIG_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        assertThat(field(brand.body(), "level")).isEqualTo("PREMIUM");   // what customers see stays
        assertThat(field(brand.body(), "levelRequested")).isEqualTo("BIG_BRAND");
        assertThat(field(brand.body(), "brandName")).isEqualTo("Looks");
        assertThat(field(brand.body(), "branchName")).isEqualTo("Kondapur");
        // Only the branch's name again: the rest stays
        Reply branch = edit(Map.of("branchName", "Kondapur Main Road"));
        assertThat(field(branch.body(), "levelRequested")).isEqualTo("BIG_BRAND");
        assertThat(field(branch.body(), "brandName")).isEqualTo("Looks");
        assertThat(field(branch.body(), "branchName")).isEqualTo("Kondapur Main Road");

        Reply back = edit(Map.of("level", "NEIGHBOURHOOD"));
        assertThat(field(back.body(), "level")).isEqualTo("NEIGHBOURHOOD");
        assertThat(field(back.body(), "levelRequested")).isNull();
        assertThat(field(back.body(), "brandName")).isNull();
    }

    @Test
    void aNewSalonSendsItsLevelWhenItRegistersAndAKiranaHasNone() {
        Map<String, Object> shop = new HashMap<>(Map.of("name", "Looks Kondapur", "ownerName", "Asha Rao", "addressLine",
                "Shop 4, Main Road", "area", "Kondapur", "city", "Hyderabad", "pincode", "500084", "latitude", 17.465,
                "longitude", 78.364));
        shop.putAll(Map.of("type", "SALON", "level", "CITY_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        Reply r = post("/shops", shop, person());
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        assertThat(field(r.body(), "level")).isNull();
        assertThat(field(r.body(), "levelRequested")).isEqualTo("CITY_BRAND");

        shop.put("type", "KIRANA");
        Reply kirana = post("/shops", shop, person());
        assertThat(kirana.status()).as(kirana.text()).isEqualTo(201);
        assertThat(field(kirana.body(), "levelRequested")).isNull();
        assertThat(field(kirana.body(), "brandName")).isNull();
        assertThat(jdbc.queryForObject("SELECT level_requested IS NULL AND brand_name IS NULL FROM shops WHERE id = "
                + "CAST(? AS uuid)", Boolean.class, field(kirana.body(), "id"))).isTrue();
        Reply none = put("/admin/shops/" + field(kirana.body(), "id") + "/level", Map.of("version", 0, "level",
                "PREMIUM"), admin);
        assertThat(field(none.body(), "code")).as(none.text()).isEqualTo("NOT_A_SALON");
    }

    @Test
    void onlyASuperAdminMakesBrandsLinksBranchesOrSetsABrandLevel() {
        UUID agent = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        Reply made = post("/admin/brands", Map.of("name", "Naturals"), agent);
        assertThat(made.status()).as(made.text()).isEqualTo(403);
        assertThat(field(made.body(), "code")).isEqualTo("SUPER_ADMIN_ONLY");
        UUID brand = id(post("/admin/brands", Map.of("name", "Naturals"), admin));
        Map<String, Object> linkBody = new HashMap<>();
        linkBody.put("version", version());
        linkBody.put("brandId", brand);
        assertThat(field(put("/admin/shops/" + salon + "/brand", linkBody, agent).body(), "code"))
                .isEqualTo("SUPER_ADMIN_ONLY");
        for (String level : List.of("BIG_BRAND", "CITY_BRAND")) {
            Reply set = put("/admin/shops/" + salon + "/level", Map.of("version", version(), "level", level), agent);
            assertThat(set.status()).as(set.text()).isEqualTo(403);
            assertThat(field(set.body(), "code")).isEqualTo("SUPER_ADMIN_ONLY");
        }
        assertThat(count("shops WHERE brand_id IS NOT NULL")).isZero();
        // A super admin may
        assertThat(link(brand).status()).isEqualTo(200);
    }

    @Test
    void aBrandIsApprovedOnlyOnceOurTeamLinkedItAndCustomersSeeOurTeamsNameForIt() {
        edit(Map.of("level", "BIG_BRAND", "brandName", "looks saloon", "branchName", "Kondapur"));
        waiting();
        Reply early = approve(true);
        assertThat(field(early.body(), "code")).as(early.text()).isEqualTo("BRAND_NOT_LINKED");

        // Our team makes the brand once, whatever its capitals and spaces
        Reply made = post("/admin/brands", Map.of("name", "Looks Salon"), admin);
        assertThat(made.status()).as(made.text()).isEqualTo(201);
        assertThat(field(made.body(), "branches")).isEqualTo(0);
        Reply twice = post("/admin/brands", Map.of("name", "  LOOKS   salon "), admin);
        assertThat(twice.status()).isEqualTo(409);
        assertThat(field(twice.body(), "code")).isEqualTo("BRAND_EXISTS");
        assertThat(field(field(twice.body(), "details"), "id")).isEqualTo(field(made.body(), "id"));
        assertThat((List<?>) get("/admin/brands?q=KS sal", admin).body()).extracting(b -> field(b, "name"))
                .containsExactly("Looks Salon");
        assertThat((List<?>) get("/admin/brands?q=%%", admin).body()).isEmpty();   // as typed, not a pattern
        assertThat(get("/admin/brands?q=a", admin).status()).isEqualTo(400);

        assertThat(link(UUID.randomUUID()).status()).isEqualTo(404);
        Reply linked = link(id(made));
        assertThat(linked.status()).as(linked.text()).isEqualTo(200);
        Object level = field(get("/admin/shops/" + salon, admin).body(), "level");
        assertThat(field(level, "now")).isNull();
        assertThat(field(level, "requested")).isEqualTo("BIG_BRAND");
        assertThat(field(level, "brandName")).isEqualTo("looks saloon");
        assertThat(field(field(level, "brand"), "name")).isEqualTo("Looks Salon");

        assertThat(approve(true).status()).isEqualTo(200);
        Map<?, ?> card = card();
        assertThat(card.get("level")).isEqualTo("BIG_BRAND");
        assertThat(card.get("brandName")).isEqualTo("Looks Salon");
        Object brand = field(page(), "brand");
        assertThat(field(brand, "name")).isEqualTo("Looks Salon");
        assertThat(field(brand, "branchName")).isEqualTo("Kondapur");
        assertThat(field(brand, "branches")).isEqualTo(1);

        // A second branch, its own salon: counted once it is live
        UUID second = live("Looks Madhapur", null);
        jdbc.update("UPDATE shops SET level = 'BIG_BRAND', brand_id = ? WHERE id = ?", id(made), second);
        assertThat(field(field(page(), "brand"), "branches")).isEqualTo(2);
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", second);
        assertThat(field(field(page(), "brand"), "branches")).isEqualTo(1);

        // Never a brand level without a brand
        assertThat(field(link(null).body(), "code")).isEqualTo("BRAND_NEEDED");
    }

    @Test
    void aBrandIsRefusedOrTakenOffWithoutAWordAboutLevels() {
        edit(Map.of("level", "BIG_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        waiting();
        long before = version();
        Reply refused = noBrand(before);
        assertThat(refused.status()).as(refused.text()).isEqualTo(200);
        Object level = field(get("/admin/shops/" + salon, admin).body(), "level");
        assertThat(field(level, "requested")).isNull();
        assertThat(field(level, "brandName")).isNull();
        String said = "Customers see Sharma Hair without a brand name. Not right? Write to us in the app.";
        assertThat(brandTold()).containsExactly(said);
        assertThat(field(noBrand(before).body(), "code")).isEqualTo("SHOP_CHANGED");
        assertThat(noBrand(version()).status()).as("nothing there: nothing happens").isEqualTo(200);
        assertThat(brandTold()).hasSize(1);

        edit(Map.of("level", "CITY_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        link(id(post("/admin/brands", Map.of("name", "Looks"), admin)));
        assertThat(level("CITY_BRAND").status()).isEqualTo(200);
        assertThat(noBrand(version()).status()).isEqualTo(200);
        assertThat(jdbc.queryForMap("SELECT level, level_requested, brand_id, brand_name FROM shops WHERE id = ?", salon).values())
                .containsOnlyNulls();
        assertThat(brandTold()).containsExactly(said, said);
    }

    private List<String> brandTold() {
        assertThat(told()).as("nothing about levels").isEmpty();
        return jdbc.queryForList("SELECT body FROM notification_jobs WHERE type = 'SHOP_BRAND_CHANGED' AND user_id = ? AND channel = 'PUSH'",
                String.class, owner);
    }

    private Reply noBrand(long version) {
        return post("/admin/shops/" + salon + "/no-brand", Map.of("version", version), admin);
    }

    @Test
    void theOwnerIsToldWhenOurTeamCorrectsTheLevelAndNotWhenItAgrees() {
        edit(Map.of("level", "BIG_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        waiting();
        Reply set = level("PREMIUM");
        assertThat(set.status()).as(set.text()).isEqualTo(200);
        Reply mine = get("/shops/me", owner);
        assertThat(field(mine.body(), "level")).isEqualTo("PREMIUM");
        assertThat(field(mine.body(), "levelRequested")).isNull();
        assertThat(told()).containsExactly(
                "We set the level of Sharma Hair to Premium (it was Big Brand). Questions? Write to us in the app.");
        // The same again: nothing changes, nobody is told twice
        long before = version();
        assertThat(level("PREMIUM").status()).isEqualTo(200);
        assertThat(version()).isEqualTo(before);
        assertThat(told()).hasSize(1);
        // A brand level needs its brand first
        assertThat(field(level("CITY_BRAND").body(), "code")).isEqualTo("BRAND_NOT_LINKED");

        // Agreeing with what he asked for is no correction
        edit(Map.of("level", "CITY_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        link(id(post("/admin/brands", Map.of("name", "Looks"), admin)));
        assertThat(level("CITY_BRAND").status()).isEqualTo(200);
        assertThat(told()).hasSize(1);
        assertThat(field(get("/shops/me", owner).body(), "level")).isEqualTo("CITY_BRAND");
        Reply stale = put("/admin/shops/" + salon + "/level", Map.of("version", before, "level", "PREMIUM"), admin);
        assertThat(field(stale.body(), "code")).isEqualTo("SHOP_CHANGED");
    }

    @Test
    void aLiveSalonThatAsksForABrandStaysLiveAsItWasUntilOurTeamDecidesOrItsOwnerTakesItBack() {
        edit(Map.of("level", "PREMIUM"));
        approvedFirst();
        Reply asked = edit(Map.of("level", "CITY_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        assertThat(field(asked.body(), "status")).isEqualTo("APPROVED");
        assertThat(field(asked.body(), "recheckSince")).isNotNull();
        assertThat(card().get("level")).isEqualTo("PREMIUM");
        assertThat(card().get("brandName")).isNull();
        // Taken back: nothing is left to look at
        Reply back = edit(Map.of("level", "PREMIUM"));
        assertThat(field(back.body(), "recheckSince")).as(back.text()).isNull();

        // Asked again: our team sets another level, and it doesn't wait any more
        edit(Map.of("level", "CITY_BRAND", "brandName", "Looks", "branchName", "Kondapur"));
        assertThat(level("NEIGHBOURHOOD").status()).isEqualTo(200);
        Reply mine = get("/shops/me", owner);
        assertThat(field(mine.body(), "recheckSince")).isNull();
        assertThat(card().get("level")).isEqualTo("NEIGHBOURHOOD");
    }

    // ---------- filter and count ----------

    @Test
    void customersFilterByLevelAndTheCountIsWhatTheListShows() {
        edit(Map.of("level", "PREMIUM", "category", "UNISEX_SALON"));
        approvedFirst();
        UUID near = live("Premium Men", "PREMIUM");
        jdbc.update("UPDATE shops SET category = 'MENS_SALON' WHERE id = ?", near);
        live("Corner Cuts", "NEIGHBOURHOOD");
        live("Says nothing", null);
        UUID shut = live("Premium Paused", "PREMIUM");
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", shut);

        for (Map.Entry<String, Integer> e : Map.of("", 4, "&level=PREMIUM", 2, "&level=PREMIUM,NEIGHBOURHOOD", 3,
                "&level=BIG_BRAND", 0, "&level=PREMIUM&category=MENS_SALON", 1, "&q=premium", 1,
                "&q=premium&level=NEIGHBOURHOOD", 0).entrySet()) {
            String at = "lat=17.465&lng=78.364" + e.getKey();
            Reply list = get("/salons?" + at, person());
            assertThat(list.status()).as(list.text()).isEqualTo(200);
            assertThat((List<?>) list.body()).as(e.getKey()).hasSize(e.getValue());
            Reply count = get("/salons/count?" + at, person());
            assertThat(field(count.body(), "count")).as(e.getKey() + count.text()).isEqualTo(e.getValue());
            assertThat(field(count.body(), "more")).isEqualTo(false);
        }
        assertThat(get("/salons/count?lat=17.465&lng=78.364&level=LUXURY", person()).status()).isEqualTo(400);
        assertThat(get("/salons/count?lat=51.5&lng=0.1", person()).status()).isEqualTo(400);
        assertThat(get("/salons/count?lat=17.465&lng=78.364", null).status()).isEqualTo(401);
    }

    @Test
    void theCountIsRightPastTheListsFirstPage() {
        for (int i = 0; i < 45; i++) {
            live("Salon " + i, i % 3 == 0 ? "PREMIUM" : "NEIGHBOURHOOD");
        }
        Reply all = get("/salons/count?lat=17.465&lng=78.364", person());
        assertThat(field(all.body(), "count")).as(all.text()).isEqualTo(45);
        assertThat(field(get("/salons/count?lat=17.465&lng=78.364&level=PREMIUM", person()).body(), "count")).isEqualTo(15);
        // The list, page after page, with the filter: the same 15, each once
        java.util.Set<Object> seen = new java.util.HashSet<>();
        String after = "";
        UUID customer = person();
        for (int page = 0; page < 10; page++) {
            List<?> cards = (List<?>) get("/salons?lat=17.465&lng=78.364&level=NEIGHBOURHOOD" + after, customer).body();
            if (cards.isEmpty()) {
                break;
            }
            for (Object c : cards) {
                assertThat(seen.add(field(c, "id"))).isTrue();
            }
            Object last = cards.get(cards.size() - 1);
            after = "&afterDistance=" + field(last, "distanceMetres") + "&afterId=" + field(last, "id");
        }
        assertThat(seen).hasSize(30);
    }

    // ---------- photos: the owner ----------

    @Test
    void theOwnerSeesEveryPhotoItsStateAndAHelperNeverSeesTheOwners() {
        Reply r = get("/shops/me/photos", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(photos(r)).extracting(p -> field(p, "kind")).containsExactly("OWNER", "FRONT", "INSIDE", "INSIDE");
        assertThat(photos(r)).extracting(p -> field(p, "id")).containsExactly(ownerPhoto.toString(), front.toString(),
                inside.get(0).toString(), inside.get(1).toString());
        assertThat(photos(r)).allSatisfy(p -> {
            assertThat(field(p, "state")).isEqualTo("CHECKING");
            assertThat((String) field(p, "url")).isNotBlank();
            assertThat(field(p, "fromCamera")).isNull();   // for our team only
        });
        assertThat(field(r.body(), "waiting")).isEqualTo(true);
        assertThat(field(r.body(), "sentBack")).isEqualTo(0);
        // Our team sees what the app said of its camera
        List<?> admins = (List<?>) field(get("/admin/shops/" + salon, admin).body(), "photos");
        assertThat(admins).extracting(p -> field(p, "fromCamera")).containsExactly(null, true, true, null);

        UUID barber = person();
        TestData.member(jdbc, salon, barber, "BARBER");
        Reply his = get("/shops/me/photos", barber);
        assertThat(photos(his)).as(his.text()).extracting(p -> field(p, "kind")).containsExactly("FRONT", "INSIDE", "INSIDE");
        assertThat(get("/shops/me/photos", null).status()).isEqualTo(401);
    }

    @Test
    void insidePhotosAreThisSalonsEachOnceNeverTheFrontOneAndAtMostThree() {
        List<UUID> three = List.of(photo(), photo(), photo());
        assertThat(insides(three).status()).isEqualTo(200);
        assertThat(ids(get("/shops/me/photos", owner), "INSIDE")).containsExactlyElementsOf(three.stream().map(UUID::toString)
                .toList());
        List<UUID> four = new java.util.ArrayList<>(three);
        four.add(photo());
        UUID other = person();
        UUID theirs = file(draft(other, "Other"), other, "SHOP_PHOTO", "image/jpeg");
        for (List<UUID> wrong : List.of(four, List.of(three.get(0), three.get(0)), List.of(three.get(0), front),
                List.of(three.get(0), theirs), List.of(three.get(0), ownerPhoto), List.of(three.get(0), UUID.randomUUID()))) {
            Reply r = insides(wrong);
            assertThat(r.status()).as(r.text()).isEqualTo(400);
            assertThat(r.text()).contains("insidePhotoFileIds");
        }
        assertThat(insides(four).text()).as("an older app is told how many").contains("at most 3");
        assertThat(ids(get("/shops/me/photos", owner), "INSIDE")).as("and nothing of it is saved").hasSize(3);
        // Another order, and fewer: as sent; an app that doesn't know them changes nothing
        assertThat(insides(List.of(three.get(2), three.get(0))).status()).isEqualTo(200);
        UUID newFront = photo();
        assertThat(put("/shops/me/photos", Map.of("version", version(), "shopPhotoFileId", newFront), owner).status())
                .isEqualTo(200);
        Reply now = get("/shops/me/photos", owner);
        assertThat(ids(now, "INSIDE")).containsExactly(three.get(2).toString(), three.get(0).toString());
        assertThat(ids(now, "FRONT")).containsExactly(newFront.toString());
        assertThat(count("shop_photos WHERE shop_id = '" + salon + "'")).isEqualTo(4);   // replaced ones nobody saw are gone
    }

    @Test
    void theNewAppNeedsAnInsidePhotoBeforeSubmitButNoLevelAndTodaysAppSubmitsAsBefore() {
        assertThat(insides(List.of()).status()).isEqualTo(200);
        edit(Map.of("category", "UNISEX_SALON"));
        Reply none = submit();
        assertThat(field(none.body(), "code")).as(none.text()).isEqualTo("PHOTOS_REQUIRED");
        assertThat(none.text()).contains("insidePhotoFileIds");
        assertThat(insides(List.of(inside.get(0))).status()).isEqualTo(200);
        // Its prices say its group now: no level is needed, and one an older app sends is kept
        assertThat(field(submit().body(), "status")).isEqualTo("PENDING_VISIT");
        jdbc.update("UPDATE shops SET status = 'DRAFT' WHERE id = ?", salon);
        assertThat(field(edit(Map.of("level", "NEIGHBOURHOOD")).body(), "level")).isEqualTo("NEIGHBOURHOOD");
        assertThat(field(submit().body(), "status")).isEqualTo("PENDING_VISIT");

        // An app from before: no kind, no level, no inside photos
        jdbc.update("UPDATE shops SET status = 'DRAFT', category = NULL, level = NULL WHERE id = ?", salon);
        assertThat(insides(List.of()).status()).isEqualTo(200);
        Reply old = submit();
        assertThat(field(old.body(), "status")).as(old.text()).isEqualTo("PENDING_VISIT");
    }

    @Test
    void aBrandIsAskedForByItsNamesAloneAndABlankNameSaysTheSalonIsOfNone() {
        Reply half = patch(Map.of("brandName", "Looks"));
        assertThat(half.status()).isEqualTo(400);
        assertThat(half.text()).contains("branchName");
        Reply asked = edit(Map.of("brandName", "Looks", "branchName", "Kondapur"));
        assertThat(field(asked.body(), "levelRequested")).isEqualTo("CITY_BRAND");   // as our team's page knows a brand
        assertThat(field(asked.body(), "brandName")).isEqualTo("Looks");
        assertThat(field(asked.body(), "level")).isNull();

        Reply none = edit(Map.of("brandName", ""));
        assertThat(field(none.body(), "levelRequested")).isNull();
        assertThat(field(none.body(), "brandName")).isNull();
        assertThat(field(none.body(), "branchName")).isNull();
        // An approved brand goes the same way
        UUID brand = UUID.randomUUID();
        jdbc.update("INSERT INTO brands (id, name, name_key, created_at) VALUES (?, 'Looks', 'looks', now())", brand);
        jdbc.update("UPDATE shops SET level = 'BIG_BRAND', brand_id = ?, brand_name = 'Looks', branch_name = 'Kondapur' "
                + "WHERE id = ?", brand, salon);
        assertThat(field(edit(Map.of("brandName", " ")).body(), "level")).isNull();
        assertThat(jdbc.queryForObject("SELECT brand_id FROM shops WHERE id = ?", UUID.class, salon)).isNull();
    }

    // ---------- photos: our team ----------

    @Test
    void ourTeamSendsPhotosBackOneByOneTheOwnerTakesOnlyThoseAgainAndTheRestAreFine() {
        waiting();
        Reply sent = post("/admin/shops/" + salon + "/reject", Map.of("version", version(), "photos", List.of(
                Map.of("photoId", front, "reasons", List.of("BOARD_NOT_VISIBLE", "TOO_DARK")),
                Map.of("photoId", inside.get(1), "reasons", List.of("SHOWS_A_FACE")))), admin);
        assertThat(sent.status()).as(sent.text()).isEqualTo(200);

        Reply now = get("/shops/me/photos", owner);
        assertThat(photos(now)).extracting(p -> field(p, "state")).containsExactly(
                "CHECKING", "SENT_BACK", "OK", "SENT_BACK");   // the owner's own is approved only with the salon
        assertThat(field(photos(now).get(1), "reasons")).isEqualTo(List.of("BOARD_NOT_VISIBLE", "TOO_DARK"));
        assertThat(field(now.body(), "sentBack")).isEqualTo(2);
        // An app from before reads the general reasons
        Reply mine = get("/shops/me", owner);
        assertThat(field(mine.body(), "status")).isEqualTo("DRAFT");
        assertThat(field(mine.body(), "statusReasonCodes")).isEqualTo(List.of("BOARD_NOT_VISIBLE", "SHOP_FRONT_PHOTO",
                "INSIDE_PHOTOS"));

        Reply still = submit();
        assertThat(field(still.body(), "code")).as(still.text()).isEqualTo("PHOTOS_REQUIRED");
        assertThat(field(field(still.body(), "details"), "photoIds")).isEqualTo(List.of(front.toString(),
                inside.get(1).toString()));
        UUID newFront = photo();
        UUID newInside = photo();
        assertThat(put("/shops/me/photos", Map.of("version", version(), "shopPhotoFileId", newFront, "insidePhotoFileIds",
                List.of(inside.get(0), newInside)), owner).status()).isEqualTo(200);
        assertThat(photos(get("/shops/me/photos", owner))).extracting(p -> field(p, "state")).containsExactly(
                "CHECKING", "CHECKING", "OK", "CHECKING");   // the one that was fine isn't asked for again
        assertThat(field(submit().body(), "status")).isEqualTo("PENDING_VISIT");
    }

    @Test
    void aMarkMustFitItsPhotoAndBeOneOfTheSalonsNow() {
        waiting();
        long v = version();
        for (Object wrong : List.of(
                Map.of("photoId", inside.get(0), "reasons", List.of("BOARD_NOT_VISIBLE")),
                Map.of("photoId", front, "reasons", List.of("OWNER_PHOTO_UNCLEAR")),
                Map.of("photoId", front, "reasons", List.of("UGLY")),
                Map.of("photoId", front, "reasons", List.of()),
                Map.of("photoId", photo(), "reasons", List.of("TOO_DARK")))) {
            Reply r = post("/admin/shops/" + salon + "/reject", Map.of("version", v, "photos", List.of(wrong)), admin);
            assertThat(r.status()).as(r.text()).isEqualTo(400);
        }
        assertThat(version()).isEqualTo(v);
        assertThat(count("shop_photos WHERE state <> 'CHECKING'")).isZero();
        // Nothing marked and no other reason: one is still needed
        assertThat(post("/admin/shops/" + salon + "/reject", Map.of("version", v, "photos", List.of()), admin).status())
                .isEqualTo(400);
    }

    @Test
    void theOwnersPhotoIsComparedOnceAndTheApprovalSaysSo() {
        waiting();
        Reply no = post("/admin/shops/" + salon + "/approve", Map.of("version", version()), admin);
        assertThat(no.status()).isEqualTo(409);
        assertThat(field(no.body(), "code")).isEqualTo("OWNER_NOT_CHECKED");
        assertThat(field(approve(false).body(), "code")).isEqualTo("OWNER_NOT_CHECKED");
        assertThat(approve(true).status()).isEqualTo(200);
        List<?> timeline = (List<?>) field(get("/admin/shops/" + salon, admin).body(), "timeline");
        assertThat(timeline).filteredOn(e -> "APPROVED".equals(field(e, "event"))).extracting(
                e -> field(e, "ownerChecked")).containsExactly(true);
        assertThat(photos(get("/shops/me/photos", owner))).extracting(p -> field(p, "state")).containsOnly("OK");

        // A new front photo: nobody is asked to compare the owner again
        assertThat(put("/shops/me/photos", Map.of("version", version(), "shopPhotoFileId", photo()), owner).status())
                .isEqualTo(200);
        Reply again = post("/admin/shops/" + salon + "/approve", Map.of("version", version()), admin);
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(count("shop_events WHERE event = 'APPROVED' AND owner_checked IS NULL")).isEqualTo(1);
    }

    @Test
    void customersGoOnSeeingTheApprovedPhotosUntilOurTeamSawTheNewOnes() {
        approvedFirst();
        assertThat((String) card().get("photoUrl")).contains(front.toString());
        assertThat(shownInside()).containsExactly(inside.get(0).toString(), inside.get(1).toString());

        UUID newFront = photo();
        UUID newInside = photo();
        Reply changed = put("/shops/me/photos", Map.of("version", version(), "shopPhotoFileId", newFront,
                "insidePhotoFileIds", List.of(inside.get(0), newInside)), owner);
        assertThat(field(changed.body(), "status")).as(changed.text()).isEqualTo("APPROVED");
        assertThat(field(changed.body(), "recheckSince")).isNotNull();
        assertThat((String) card().get("photoUrl")).contains(front.toString());
        assertThat((String) field(page(), "photoUrl")).contains(front.toString());
        assertThat(shownInside()).containsExactlyInAnyOrder(inside.get(0).toString(), inside.get(1).toString());

        // The front one is fine, the new inside one isn't: the old inside one stays up
        Reply fix = post("/admin/shops/" + salon + "/ask-to-fix", Map.of("version", version(), "photos", List.of(
                Map.of("photoId", newInside, "reasons", List.of("SHAKY")))), admin);
        assertThat(fix.status()).as(fix.text()).isEqualTo(200);
        assertThat((String) card().get("photoUrl")).contains(newFront.toString());
        assertThat(shownInside()).containsExactlyInAnyOrder(inside.get(0).toString(), inside.get(1).toString());
        Reply early = approve(true);
        assertThat(field(early.body(), "code")).as(early.text()).isEqualTo("PHOTOS_NOT_CHECKED");

        UUID better = photo();
        assertThat(insides(List.of(inside.get(0), better)).status()).isEqualTo(200);
        assertThat(approve(true).status()).isEqualTo(200);
        assertThat(shownInside()).containsExactly(inside.get(0).toString(), better.toString());
        assertThat(count("shop_photos WHERE NOT in_use")).isZero();
    }

    @Test
    void aLiveSalonTakesAPhotoAwayOrReordersWithoutACheckButKeepsOne() {
        UUID third = photo();
        assertThat(insides(List.of(inside.get(0), inside.get(1), third)).status()).isEqualTo(200);
        approvedFirst();
        Reply reordered = insides(List.of(third, inside.get(0), inside.get(1)));
        assertThat(field(reordered.body(), "recheckSince")).as(reordered.text()).isNull();
        assertThat(shownInside()).containsExactly(third.toString(), inside.get(0).toString(), inside.get(1).toString());
        assertThat(field(insides(List.of(third, inside.get(1))).body(), "recheckSince")).isNull();
        assertThat(shownInside()).containsExactly(third.toString(), inside.get(1).toString());
        assertThat(insides(List.of(third)).status()).isEqualTo(200);
        assertThat(shownInside()).containsExactly(third.toString());
        assertThat(insides(List.of()).status()).isEqualTo(400);
    }

    /** From when six were allowed: nothing is deleted, customers see three, and it gets no more. */
    @Test
    void aSalonWithSixKeepsThemReordersRetakesAndRemovesButAddsNoneUntilItIsBelowThree() {
        approvedFirst();
        List<UUID> six = new java.util.ArrayList<>(inside);
        for (int position = 3; position <= 6; position++) {
            UUID more = photo();
            jdbc.update("INSERT INTO shop_photos (shop_id, kind, file_id, position, state, in_use, shown, added_at) VALUES (?, 'INSIDE', ?, ?, "
                    + "'OK', true, true, now())", salon, more, position);
            six.add(more);
        }
        assertThat(ids(get("/shops/me/photos", owner), "INSIDE")).as("he sees all of his").hasSize(6);
        assertThat(shownInside()).as("the first three").containsExactlyElementsOf(texts(six.subList(0, 3)));

        assertThat(insides(six).status()).as("the same list again").isEqualTo(200);
        List<UUID> turned = new java.util.ArrayList<>(six);
        java.util.Collections.reverse(turned);
        assertThat(insides(turned).status()).isEqualTo(200);
        assertThat(shownInside()).containsExactlyElementsOf(texts(turned.subList(0, 3)));
        List<UUID> seven = new java.util.ArrayList<>(turned);
        seven.add(photo());
        assertThat(insides(seven).status()).as("no more").isEqualTo(400);

        // One taken again: the old one stays up until our team saw the new one
        List<UUID> retaken = new java.util.ArrayList<>(turned);
        retaken.set(0, photo());
        assertThat(insides(retaken).status()).isEqualTo(200);
        assertThat(shownInside()).containsExactlyElementsOf(texts(turned.subList(0, 3)));
        assertThat(approve(true).status()).isEqualTo(200);
        assertThat(shownInside()).containsExactlyElementsOf(texts(retaken.subList(0, 3)));

        assertThat(insides(retaken.subList(0, 4)).status()).as("fewer, though above three").isEqualTo(200);
        assertThat(insides(retaken.subList(0, 5)).status()).as("and not back").isEqualTo(400);
        assertThat(insides(retaken.subList(0, 2)).status()).isEqualTo(200);
        assertThat(insides(List.of(retaken.get(0), retaken.get(1), photo())).status()).as("below three: one more").isEqualTo(200);
    }

    private static List<String> texts(List<UUID> ids) {
        return ids.stream().map(UUID::toString).toList();
    }

    @Test
    void ofTwoDecisionsAtTheSameMomentOneCounts() throws Exception {
        waiting();
        long v = version();
        CompletableFuture<Reply> yes = CompletableFuture.supplyAsync(() -> post("/admin/shops/" + salon + "/approve",
                Map.of("version", v, "sameOwner", true), admin));
        CompletableFuture<Reply> no = CompletableFuture.supplyAsync(() -> post("/admin/shops/" + salon + "/reject",
                Map.of("version", v, "photos", List.of(Map.of("photoId", front, "reasons", List.of("TOO_DARK")))), admin));
        List<Integer> statuses = List.of(yes.get().status(), no.get().status());
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        boolean approved = yes.get().status() == 200;
        assertThat(jdbc.queryForObject("SELECT status FROM shops WHERE id = ?", String.class, salon))
                .isEqualTo(approved ? "APPROVED" : "DRAFT");
        assertThat(count("shop_photos WHERE state = 'SENT_BACK'")).isEqualTo(approved ? 0 : 1);
    }

    @Test
    void onlyOurTeamSetsALevelOrLinksABrandAndNotForItsOwnSalon() {
        for (Reply r : List.of(level("PREMIUM", owner), put("/admin/shops/" + salon + "/brand", Map.of("version",
                version()), owner), post("/admin/brands", Map.of("name", "Looks"), owner), get("/admin/brands?q=lo",
                owner))) {
            assertThat(r.status()).as(r.text()).isEqualTo(403);
        }
        TestData.member(jdbc, salon, admin, "HELPER");
        assertThat(field(level("PREMIUM", admin).body(), "code")).isEqualTo("OWN_SHOP");
    }

    // ---------- helpers ----------

    private UUID draft(UUID who, String name) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, who);
        jdbc.update("UPDATE shops SET name = ?, owner_name = 'Ravi Sharma' WHERE id = ?", name, id);
        TestData.setUpForVisit(jdbc, id, who);
        jdbc.update("UPDATE shops SET registration_doc_type = NULL, registration_doc_file_id = NULL, licence_check_status "
                + "= NULL, licence_check_due_at = NULL WHERE id = ?", id);
        jdbc.update("UPDATE shops SET shop_video_file_id = ? WHERE id = ?", file(id, who, "SHOP_VIDEO", "video/mp4"), id);
        return id;
    }

    /** Another live salon at the same place, written directly. */
    private UUID live(String name, String level) {
        UUID id = draft(person(), name);
        jdbc.update("UPDATE shops SET status = 'APPROVED', level = ? WHERE id = ?", level, id);
        return id;
    }

    private void waiting() {
        Reply r = submit();
        assertThat(field(r.body(), "status")).as(r.text()).isEqualTo("PENDING_VISIT");
    }

    private void approvedFirst() {
        waiting();
        Reply r = approve(true);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private Reply submit() {
        return post("/shops/me/submit", Map.of("version", version()), owner);
    }

    private Reply approve(boolean sameOwner) {
        return post("/admin/shops/" + salon + "/approve", Map.of("version", version(), "sameOwner", sameOwner), admin);
    }

    private Reply level(String level) {
        return level(level, admin);
    }

    private Reply level(String level, UUID who) {
        return put("/admin/shops/" + salon + "/level", Map.of("version", version(), "level", level), who);
    }

    private Reply link(UUID brand) {
        Map<String, Object> body = new HashMap<>();
        body.put("version", version());
        body.put("brandId", brand);
        return put("/admin/shops/" + salon + "/brand", body, admin);
    }

    private Reply insides(List<UUID> ids) {
        return put("/shops/me/photos", Map.of("version", version(), "insidePhotoFileIds", ids), owner);
    }

    private Reply patch(Map<String, Object> change) {
        Map<String, Object> body = new HashMap<>(change);
        body.put("version", version());
        return call(HttpMethod.PATCH, "/shops/me", body, owner);
    }

    private Reply edit(Map<String, Object> change) {
        Reply r = patch(change);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r;
    }

    private Map<?, ?> card() {
        Reply list = get("/salons?lat=17.465&lng=78.364", person());
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        return ((List<?>) list.body()).stream().map(x -> (Map<?, ?>) x).filter(x -> salon.toString().equals(x.get("id")))
                .findFirst().orElseThrow();
    }

    private Object page() {
        Reply r = get("/salons/" + salon, person());
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    /** The ids of the inside photos on the salon's page (the test files' storage keys hold them). */
    private List<String> shownInside() {
        return ((List<?>) field(page(), "insidePhotoUrls")).stream()
                .map(u -> ((String) u).replaceFirst(".*test/([0-9a-f-]{36}).*", "$1")).toList();
    }

    private List<String> told() {
        return jdbc.queryForList("SELECT body FROM notification_jobs WHERE type = 'SHOP_LEVEL_CHANGED' AND user_id = ?",
                String.class, owner);
    }

    private static List<?> photos(Reply r) {
        return (List<?>) field(r.body(), "photos");
    }

    private static List<String> ids(Reply r, String kind) {
        return photos(r).stream().filter(p -> kind.equals(field(p, "kind"))).map(p -> (String) field(p, "id")).toList();
    }

    private UUID photo() {
        return file(salon, owner, "SHOP_PHOTO", "image/jpeg");
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
    }

    private UUID file(UUID shop, UUID by, String purpose, String contentType) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, "
                        + "uploaded_by, created_at) VALUES (?, ?, ?, ?, ?, 10, ?, ?, now())",
                id, shop, purpose, "test/" + id, contentType, id.toString().replace("-", "") + "0".repeat(32), by);
        return id;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
        return id;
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
        return call(HttpMethod.GET, path, null, who);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        if (path.startsWith("/shops/me") && method != HttpMethod.GET) {
            TestData.unlockEditing(jdbc, redis);   // the code before editing a verified shop: tested in AdminIT
        }
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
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
