package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.PriceGroupJob;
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
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A salon's price group end to end against real Postgres and Redis: what the owner reads before sending the salon, the 7 days
 * after its approval, the 30 days after that, salons that were live before there were groups, what our team may do and what only
 * the owner's yes does. "Now" starts on Monday 28 Dec 2026, 10:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, PriceGroupIntegrationTest.Fakes.class})
class PriceGroupIntegrationTest {

    private static final Instant START = Instant.parse("2026-12-28T04:30:00Z");
    static final TestClock CLOCK = new TestClock(START);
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
        TestContainers.register(registry);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired PriceGroupJob job;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID admin;
    int phones;

    /** A men's salon waiting for its approval, with a haircut for ₹150 (TestData.setUpForVisit). */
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
        CLOCK.set(START);
        phones = 0;
        admin = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Asha' WHERE id = ?", admin);
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        TestData.setUpForVisit(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT', category = 'MENS_SALON' WHERE id = ?", salon);
    }

    // ---------- before and after the approval ----------

    @Test
    void theOwnerReadsTheGroupAndWhyBeforeTheSalonIsLive() {
        Object mine = mine();
        assertThat(field(mine, "now")).isEqualTo("POCKET");
        assertThat(field(mine, "live")).isEqualTo(false);
        assertThat(field(mine, "correctsUntil")).isNull();
        assertThat(field(mine, "missing")).isEqualTo(List.of("Beard trim", "Facial"));
        Object counted = ((List<?>) field(mine, "counted")).get(0);
        assertThat(field(counted, "serviceName")).isEqualTo("Haircut");
        assertThat(field(counted, "pricePaise")).isEqualTo(15_000);
        assertThat(field(counted, "group")).isEqualTo("POCKET");
        assertThat(field(counted, "ranges")).isEqualTo(Map.of("midFromPaise", 20_000, "higherFromPaise", 50_000));
        assertThat(count("salon_price_groups")).isZero();   // nothing is kept before it is live

        // Too few common services: none, and what to add; a bridal specialist is told something else
        jdbc.update("UPDATE salon_services SET name = 'Bridal make-up', icon = 'BRIDAL' WHERE shop_id = ?", salon);
        assertThat(field(mine(), "now")).isNull();
        assertThat(field(mine(), "bridalOnly")).isEqualTo(true);
        assertThat(field(mine(), "missing")).isEqualTo(List.of("Haircut", "Beard trim", "Facial"));
        jdbc.update("UPDATE salon_services SET name = 'Head massage', icon = NULL WHERE shop_id = ?", salon);
        assertThat(field(mine(), "bridalOnly")).isEqualTo(false);
    }

    @Test
    void sevenDaysAtOnceThenOnlyAfterThirtyAndTheListFollows() {
        approve();
        assertThat(field(mine(), "live")).isEqualTo(true);
        assertThat(field(mine(), "correctsUntil")).isEqualTo("2027-01-04T04:30:00Z");
        assertThat(listed()).isEqualTo("POCKET");

        CLOCK.advance(Duration.ofDays(7).minusSeconds(1));
        price(haircut(), 30_000);
        assertThat(field(mine(), "now")).isEqualTo("MID");   // still in the 7 days: at once
        assertThat(listed()).isEqualTo("MID");

        CLOCK.advance(Duration.ofSeconds(1));
        price(haircut(), 60_000);   // 4 January, 10:00
        assertThat(field(mine(), "correctsUntil")).isNull();
        assertThat(field(mine(), "now")).isEqualTo("MID");
        assertThat(field(mine(), "next")).isEqualTo(Map.of("group", "HIGHER", "on", "2027-02-03"));
        assertThat(listed()).isEqualTo("MID");

        CLOCK.advance(Duration.ofDays(20));
        price(haircut(), 70_000);   // the same group: the days go on
        assertThat(field(field(mine(), "next"), "on")).isEqualTo("2027-02-03");

        CLOCK.set(Instant.parse("2027-02-03T04:29:59Z"));
        assertThat(job.runOnce()).isZero();
        assertThat(listed()).isEqualTo("MID");
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(field(mine(), "now")).isEqualTo("HIGHER");
        assertThat(field(mine(), "next")).isNull();
        assertThat(listed()).isEqualTo("HIGHER");
        assertThat(job.runOnce()).isZero();
        assertThat(jdbc.queryForList("SELECT kind FROM salon_price_group_events ORDER BY id", String.class))
                .containsExactly("FIRST", "FOLLOWED", "MOVED");
        // Once, that day, with why
        assertThat(job.runAll()).isZero();
        assertThat(told("SALON_PRICE_GROUP_MOVED")).containsExactly("Your price group changed|Customers now see " + name() + " as ₹₹₹ "
                + "Higher-priced, because your new prices have stood for 30 days.");
        assertThat(sendAt()).isEqualTo(CLOCK.instant());
    }

    @Test
    void pricesPutBackBeforeThatDayKeepTheGroup() {
        approve();
        CLOCK.advance(Duration.ofDays(10));
        price(haircut(), 60_000);
        assertThat(field(mine(), "next")).isNotNull();
        CLOCK.advance(Duration.ofDays(29));
        price(haircut(), 15_000);
        assertThat(field(mine(), "next")).isNull();
        CLOCK.advance(Duration.ofDays(5));
        assertThat(job.runOnce() + job.runAll()).isZero();
        assertThat(field(mine(), "now")).isEqualTo("POCKET");
    }

    @Test
    void aPriceSavedByAServerOfBeforeIsFoundAtNightAndItsDaysCountFromThePriceHistory() {
        approve();
        CLOCK.advance(Duration.ofDays(8));
        Instant looked = CLOCK.instant();
        CLOCK.advance(Duration.ofDays(2));
        price(haircut(), 60_000);
        // As if nobody had told the price group of it: only the services' history knows
        jdbc.update("UPDATE salon_price_groups SET moving = false, next_group = NULL, next_since = NULL, checked_at = ?",
                java.sql.Timestamp.from(looked));
        CLOCK.advance(Duration.ofDays(5));
        assertThat(field(mine(), "next")).isNull();
        assertThat(job.runAll()).isZero();
        assertThat(field(mine(), "next")).isEqualTo(Map.of("group", "HIGHER", "on", "2027-02-06"));   // 7 January and 30 days
    }

    @Test
    void anotherKindOfSalonAndOtherRangesAlsoWaitThirtyDaysFromNow() {
        approve();
        CLOCK.advance(Duration.ofDays(40));
        jdbc.update("INSERT INTO price_group_ranges (city_id, service, mid_from_paise, higher_from_paise) SELECT id, 'MENS_HAIRCUT', "
                + "10000, 40000 FROM list_cities WHERE kind = 'CITY' AND name = 'Hyderabad'");
        assertThat(field(field(((List<?>) field(mine(), "counted")).get(0), "ranges"), "midFromPaise")).isEqualTo(10_000);
        assertThat(job.runAll()).isZero();
        assertThat(field(mine(), "next")).isEqualTo(Map.of("group", "MID", "on", "2027-03-08"));   // 6 February and 30 days
        jdbc.update("DELETE FROM price_group_ranges WHERE city_id IS NOT NULL");
        assertThat(job.runAll()).isZero();
        assertThat(field(mine(), "next")).isNull();

        // A parlour has no men's haircut to count: no group, in 30 days
        Reply r = patch("/shops/me", Map.of("version", version(), "category", "BEAUTY_PARLOUR"), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        Map<String, Object> toNone = new HashMap<>();
        toNone.put("group", null);
        toNone.put("on", "2027-03-08");
        assertThat(field(mine(), "next")).isEqualTo(toNone);
        assertThat(field(mine(), "now")).isEqualTo("POCKET");
        assertThat(told("SALON_PRICE_GROUP_MOVED")).isEmpty();

        // Found at 2 in the night: he reads it from 9
        CLOCK.set(Instant.parse("2027-03-08T20:40:00Z"));
        assertThat(job.runAll()).isEqualTo(1);
        assertThat(told("SALON_PRICE_GROUP_MOVED")).singleElement().asString().startsWith("Your salon has no price group now|");
        assertThat(sendAt()).isEqualTo("2027-03-09T03:30:00Z");
    }

    /** Nikhil's S9: he reads the day, and why; the group stays until then; a fixed price ends it. */
    @Test
    void aPriceThatBecomesAFromPriceTakesTheGroupInThirtyDays() {
        approve();
        CLOCK.advance(Duration.ofDays(40));
        from(haircut(), true);
        Object his = mine();
        Map<String, Object> toNone = new HashMap<>();
        toNone.put("group", null);
        toNone.put("on", "2027-03-08");
        assertThat(field(his, "now")).isEqualTo("POCKET");
        assertThat(field(his, "next")).isEqualTo(toNone);
        assertThat((List<?>) field(his, "counted")).noneMatch(c -> haircut().toString().equals(field(c, "serviceId")));
        Object left = ((List<?>) field(his, "fromPrices")).get(0);
        assertThat(field(left, "serviceName")).isEqualTo("Haircut");
        assertThat(field(his, "missing")).asString().doesNotContain("Haircut");
        assertThat(listed()).isEqualTo("POCKET");
        from(haircut(), false);
        assertThat(field(mine(), "next")).as("fixed again").isNull();
        assertThat((List<?>) field(mine(), "fromPrices")).isEmpty();

        from(haircut(), true);
        CLOCK.advance(Duration.ofDays(31));
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(listed()).isNull();
        assertThat(told("SALON_PRICE_GROUP_MOVED")).containsExactly("Your salon has no price group now|Prices with “from” don't count for it. "
                + "Give Haircut one fixed price, and customers can find you by price too. They still find you under All.");
        from(haircut(), false);
        assertThat(listed()).as("back at once").isEqualTo("POCKET");
    }

    private void from(UUID service, boolean from) {
        Long version = jdbc.queryForObject("SELECT version FROM salon_services WHERE id = ?", Long.class, service);
        Reply r = patch("/salon/services/" + service, Map.of("version", version, "priceIsFrom", from), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    @Test
    void movedByOurRangesTheOwnerIsToldThatAndNotHisPrices() {
        approve();
        CLOCK.advance(Duration.ofDays(40));
        jdbc.update("INSERT INTO price_group_ranges (city_id, service, mid_from_paise, higher_from_paise) SELECT id, 'MENS_HAIRCUT', "
                + "10000, 40000 FROM list_cities WHERE kind = 'CITY' AND name = 'Hyderabad'");
        try {
            assertThat(job.runAll()).isZero();
            CLOCK.advance(Duration.ofDays(30));
            assertThat(job.runOnce()).isEqualTo(1);
            assertThat(told("SALON_PRICE_GROUP_MOVED")).containsExactly("Your price group changed|Customers now see " + name() + " as ₹₹ "
                    + "Mid-range. 30 days ago your kind of salon changed, or the price ranges we compare with.");
        } finally {
            jdbc.update("DELETE FROM price_group_ranges WHERE city_id IS NOT NULL");
        }
    }

    @Test
    void twoServersMoveItOnceAndTellHimOnce() throws Exception {
        approve();
        CLOCK.advance(Duration.ofDays(8));
        price(haircut(), 60_000);
        CLOCK.advance(Duration.ofDays(30));
        CompletableFuture<Integer> a = CompletableFuture.supplyAsync(job::runOnce);
        CompletableFuture<Integer> b = CompletableFuture.supplyAsync(job::runOnce);
        assertThat(a.get() + b.get()).isEqualTo(1);
        assertThat(told("SALON_PRICE_GROUP_MOVED")).hasSize(1);
    }

    @Test
    void aSalonThatWasLiveWithALevelGetsItsSevenDaysFromTheFirstRoundAndTheCardOnce() {
        jdbc.update("UPDATE shops SET status = 'APPROVED', level = 'PREMIUM' WHERE id = ?", salon);
        assertThat(field(mine(), "levelsGone")).isEqualTo(false);
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(field(mine(), "levelsGone")).isEqualTo(true);
        assertThat(field(mine(), "correctsUntil")).isEqualTo("2027-01-04T04:30:00Z");
        price(haircut(), 60_000);
        assertThat(field(mine(), "now")).isEqualTo("HIGHER");   // at once
        assertThat(field(mine(), "levelsGone")).isEqualTo(true);
        assertThat(post("/salon/price-group/levels-gone-seen", null, owner).status()).isEqualTo(204);
        assertThat(field(mine(), "levelsGone")).isEqualTo(false);
        assertThat(job.runOnce()).isZero();
        assertThat(field(mine(), "levelsGone")).isEqualTo(false);
    }

    @Test
    void twoServicesSavedAtTheSameMomentCountTogether() throws Exception {
        approve();
        UUID beard = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, "
                + "version, created_at, updated_at) VALUES (?, ?, 'Beard trim', 15, 10000, false, true, 1, 0, now(), now())", beard,
                salon);
        UUID cut = haircut();
        for (int i = 0; i < 12; i++) {
            long dear = i % 2 == 0 ? 60_000 + i : 5_000 + i;   // both over their highest range, then both below their lowest
            CompletableFuture<Void> a = CompletableFuture.runAsync(() -> price(cut, dear));
            CompletableFuture<Void> b = CompletableFuture.runAsync(() -> price(beard, dear));
            CompletableFuture.allOf(a, b).get();
            String expected = i % 2 == 0 ? "HIGHER" : "POCKET";
            assertThat(jdbc.queryForObject("SELECT price_group FROM salon_price_groups WHERE shop_id = ?", Integer.class, salon))
                    .as("round " + i).isEqualTo("HIGHER".equals(expected) ? 3 : 1);
            assertThat(listed()).isEqualTo(expected);
        }
    }

    // ---------- our team ----------

    @Test
    void ourTeamAsksAboutAPriceAndOnlyTheOwnersYesChangesIt() {
        approve();
        price(haircut(), 200_000);
        assertThat(suggest(haircut(), 200_000).status()).isEqualTo(400);
        assertThat(field(suggest(UUID.randomUUID(), 20_000).body(), "code")).isEqualTo("SERVICE_NOT_FOUND");
        Reply asked = suggest(haircut(), 20_000);
        assertThat(asked.status()).as(asked.text()).isEqualTo(200);
        assertThat(priceOf(haircut())).isEqualTo(200_000);   // nothing changed
        assertThat(told("SALON_PRICE_ASKED")).containsExactly("Is this price right?|We think Haircut ₹2,000 is typed wrong. Change it to ₹200? "
                + "Open the app to answer. It changes only with your yes.");

        Object question = ((List<?>) field(mine(), "suggestions")).get(0);
        assertThat(field(question, "serviceName")).isEqualTo("Haircut");
        assertThat(field(question, "pricePaise")).isEqualTo(200_000);
        assertThat(field(question, "suggestedPaise")).isEqualTo(20_000);
        String id = (String) field(question, "id");
        // Another salon's owner can't answer it
        UUID stranger = person();
        TestData.salon(jdbc, UUID.randomUUID(), stranger);
        assertThat(field(answer(id, true, stranger).body(), "code")).isEqualTo("SUGGESTION_NOT_FOUND");

        assertThat(answer(id, false, owner).status()).isEqualTo(200);
        assertThat(priceOf(haircut())).isEqualTo(200_000);
        assertThat(field(answer(id, true, owner).body(), "code")).isEqualTo("SUGGESTION_OVER");
        assertThat(priceOf(haircut())).isEqualTo(200_000);

        // Asked again; the newest question counts
        suggest(haircut(), 25_000);
        String old = (String) field(((List<?>) field(mine(), "suggestions")).get(0), "id");
        suggest(haircut(), 20_000);
        assertThat(field(answer(old, true, owner).body(), "code")).isEqualTo("SUGGESTION_OVER");
        List<?> open = (List<?>) field(mine(), "suggestions");
        assertThat(open).hasSize(1);
        Reply yes = answer((String) field(open.get(0), "id"), true, owner);
        assertThat(yes.status()).as(yes.text()).isEqualTo(200);
        assertThat(field(yes.body(), "now")).isEqualTo("MID");   // in the 7 days: at once
        assertThat(field(yes.body(), "suggestions")).isEqualTo(List.of());
        assertThat(priceOf(haircut())).isEqualTo(20_000);
        // The price history says the owner did it, as if he had typed it
        assertThat(jdbc.queryForObject("SELECT r.user_id FROM salon_services_aud a JOIN revinfo r ON r.rev = a.rev "
                + "WHERE a.price_paise = 20000", UUID.class)).isEqualTo(owner);

        // The owner changes the price himself meanwhile: nothing left to answer
        suggest(haircut(), 30_000);
        String late = (String) field(((List<?>) field(mine(), "suggestions")).get(0), "id");
        price(haircut(), 21_000);
        assertThat(field(mine(), "suggestions")).isEqualTo(List.of());
        assertThat(field(answer(late, true, owner).body(), "code")).isEqualTo("SUGGESTION_OVER");
        assertThat(priceOf(haircut())).isEqualTo(21_000);
        List<?> all = (List<?>) field(get("/admin/price-groups/" + salon, admin).body(), "suggestions");
        assertThat(all).extracting(s -> field(s, "answer")).containsExactlyInAnyOrder("OVER", "YES", "REPLACED", "NO");
        assertThat(all).allSatisfy(s -> assertThat(field(s, "byName")).isEqualTo("Asha"));
    }

    @Test
    void theOwnerTellsUsAndAPersonOfOurTeamSaysItIsRightOrCorrectsIt() {
        approve();
        assertThat(put("/salon/price-group/note", Map.of("words", "x"), owner).status()).isEqualTo(400);
        assertThat(put("/salon/price-group/note", Map.of("words", "We are not that cheap"), owner).status()).isEqualTo(200);
        Reply told = put("/salon/price-group/note", Map.of("words", "We are mid-range"), owner);   // the new words count
        assertThat(field(field(told.body(), "note"), "words")).isEqualTo("We are mid-range");
        Object waiting = get("/admin/price-groups/notes", admin).body();
        assertThat(field(waiting, "total")).isEqualTo(1);
        Object note = ((List<?>) field(waiting, "notes")).get(0);
        assertThat(field(note, "words")).isEqualTo("We are mid-range");
        assertThat(field(field(note, "priceGroup"), "now")).isEqualTo("POCKET");

        String right = "/admin/price-groups/notes/" + field(note, "id") + "/right";
        assertThat(post(right, Map.of("reason", "A haircut for ₹150 is pocket-friendly here"), admin).status()).isEqualTo(204);
        assertThat(field(post(right, Map.of("reason", "Again"), admin).body(), "code")).isEqualTo("NOTE_OVER");
        assertThat(field(field(mine(), "note"), "answer")).isEqualTo("RIGHT");
        assertThat(told("SALON_PRICE_SETTLED")).containsExactly("We looked at your price group|It stays as it is. See why in the app.");
        assertThat(field(field(mine(), "note"), "reason")).isEqualTo("A haircut for ₹150 is pocket-friendly here");

        // Told once more, and corrected this time: with a name, a reason and a date, and it stays
        CLOCK.advance(Duration.ofMinutes(1));
        put("/salon/price-group/note", Map.of("words", "Look at our work"), owner);
        assertThat(put("/admin/price-groups/" + salon, Map.of("group", "MID"), admin).status()).isEqualTo(400);   // no reason
        Reply set = put("/admin/price-groups/" + salon, Map.of("group", "MID", "reason", "Checked with the owner"), admin);
        assertThat(set.status()).as(set.text()).isEqualTo(200);
        Object line = ((List<?>) field(set.body(), "history")).get(0);
        assertThat(field(line, "kind")).isEqualTo("CORRECTED");
        assertThat(field(line, "byName")).isEqualTo("Asha");
        assertThat(field(line, "reason")).isEqualTo("Checked with the owner");
        assertThat(field(line, "at")).isEqualTo("2026-12-28T04:31:00Z");
        assertThat(field(get("/admin/price-groups/notes", admin).body(), "total")).isEqualTo(0);
        assertThat(field(field(mine(), "note"), "answer")).isEqualTo("CORRECTED");
        assertThat(told("SALON_PRICE_SETTLED")).hasSize(2).last().isEqualTo("We looked at your price group|Our team changed it. See it in the app.");
        assertThat(field(mine(), "now")).isEqualTo("MID");
        assertThat(listed()).isEqualTo("MID");
        assertThat(job.runAll()).isZero();
        price(haircut(), 16_000);   // still what it was corrected against
        assertThat(listed()).isEqualTo("MID");
        assertThat(priceOf(haircut())).isEqualTo(16_000);   // and never a price of his
    }

    /** Nikhil's N4: super admins too. */
    @Test
    void aSuperAdminDecidesNothingAboutTheSalonHeOwns() {
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", owner);
        UUID note = UUID.randomUUID();
        String base = "/admin/price-groups/";
        for (Reply r : List.of(put(base + salon, Map.of("group", "MID", "reason", "Because I say so"), owner),
                post(base + salon + "/price-suggestions", Map.of("serviceId", haircut(), "pricePaise", 200), owner))) {
            assertThat(r.status()).as(r.text()).isEqualTo(403);
            assertThat(field(r.body(), "code")).isEqualTo("OWN_SHOP");
        }
        assertThat(field(post(base + "notes/" + note + "/right", Map.of("reason", "It is right"), owner).body(), "code")).isEqualTo("NOTE_NOT_FOUND");
        assertThat(get(base + salon, owner).status()).as("reading goes on").isEqualTo(200);
    }

    @Test
    void aFieldAgentAsksAboutAnyPriceOfTheSalonHeChecks() throws Exception {
        UUID head = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, version, "
                + "created_at, updated_at) VALUES (?, ?, 'Head massage', 20, 900000, true, true, 5, 0, now(), now())", head, salon);
        UUID agent = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT', name = 'Kiran' WHERE id = ?", agent);
        String prices = "/admin/price-groups/" + salon + "/prices";
        assertThat(get(prices, agent).status()).as("somebody else's").isEqualTo(404);
        assertThat(post(prices + "/" + head + "/ask", Map.of("pricePaise", 90_000), agent).status()).isEqualTo(404);
        assertThat(get(prices, owner).status()).isEqualTo(403);
        jdbc.update("UPDATE shops SET assigned_admin_id = ?, assigned_at = now() WHERE id = ?", agent, salon);

        List<?> all = (List<?>) field(get(prices, agent).body(), "prices");
        assertThat(all).extracting(p -> field(p, "name")).containsExactly("Haircut", "Head massage");
        assertThat(field(all.get(1), "asked")).isNull();
        assertThat(field(post(prices + "/" + UUID.randomUUID() + "/ask", Map.of("pricePaise", 90_000), agent).body(), "code"))
                .isEqualTo("SERVICE_NOT_FOUND");
        assertThat(post(prices + "/" + head + "/ask", Map.of("pricePaise", 900_000), agent).status()).isEqualTo(400);

        // Two taps ask once
        CompletableFuture<Reply> a = CompletableFuture.supplyAsync(() -> post(prices + "/" + head + "/ask", Map.of("pricePaise", 90_000), agent));
        Reply b = post(prices + "/" + head + "/ask", Map.of("pricePaise", 90_000), agent);
        assertThat(a.get().status()).as(a.get().text()).isEqualTo(200);
        assertThat(b.status()).as(b.text()).isEqualTo(200);
        assertThat(count("salon_price_suggestions")).isEqualTo(1);
        assertThat(told("SALON_PRICE_ASKED")).containsExactly("Is this price right?|We think Head massage ₹9,000 is typed wrong. Change it to "
                + "₹900? Open the app to answer. It changes only with your yes.");
        Object asked = field(((List<?>) field(b.body(), "prices")).get(1), "asked");
        assertThat(field(asked, "suggestedPaise")).isEqualTo(90_000);
        assertThat(field(asked, "byName")).isEqualTo("Kiran");

        answer((String) field(asked, "id"), false, owner);
        Object after = ((List<?>) field(get(prices, admin).body(), "prices")).get(1);
        assertThat(field(after, "asked")).isNull();
        assertThat(field(after, "lastAnswer")).isEqualTo("NO");

        // Never about the salon somebody works in
        TestData.member(jdbc, salon, agent, "HELPER");
        assertThat(field(post(prices + "/" + head + "/ask", Map.of("pricePaise", 80_000), agent).body(), "code")).isEqualTo("OWN_SHOP");
    }

    @Test
    void whoMayDoWhat() {
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(field(get("/salon/price-group", helper).body(), "code")).isEqualTo("OWNER_ONLY");
        assertThat(field(get("/salon/price-group", person()).body(), "code")).isEqualTo("NO_SHOP");
        assertThat(get("/admin/price-groups/" + salon, owner).status()).isEqualTo(403);
        UUID agent = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        for (Reply r : List.of(get("/admin/price-groups/" + salon, agent), get("/admin/price-groups/notes", agent),
                put("/admin/price-groups/" + salon, Map.of("group", "MID", "reason", "Because"), agent),
                post("/admin/price-groups/" + salon + "/price-suggestions", Map.of("serviceId", haircut(), "pricePaise", 200),
                        agent))) {
            assertThat(r.status()).isEqualTo(403);
            assertThat(field(r.body(), "code")).isEqualTo("SUPER_ADMIN_ONLY");
        }
        assertThat(field(get("/admin/price-groups/" + UUID.randomUUID(), admin).body(), "code")).isEqualTo("SALON_NOT_FOUND");
    }

    // ---------- helpers ----------

    /** What the owner was told of this type, the first first: "title|body". */
    private List<String> told(String type) {
        return jdbc.queryForList("SELECT title || '|' || body FROM notification_jobs WHERE user_id = ? AND type = ? AND channel = 'PUSH' "
                + "ORDER BY created_at", String.class, owner, type);
    }

    private Instant sendAt() {
        return jdbc.queryForObject("SELECT send_at FROM notification_jobs WHERE type = 'SALON_PRICE_GROUP_MOVED' AND channel = 'PUSH'",
                java.time.OffsetDateTime.class).toInstant();
    }

    private String name() {
        return jdbc.queryForObject("SELECT name FROM shops WHERE id = ?", String.class, salon);
    }

    private void approve() {
        Reply r = post("/admin/shops/" + salon + "/approve", Map.of("version", version(), "sameOwner", true), admin);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private Object mine() {
        Reply r = get("/salon/price-group", owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    /** The salon's group in the customers' list. */
    private String listed() {
        Reply r = get("/salons/list?lat=17.466&lng=78.365", admin);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (String) field(((List<?>) field(r.body(), "salons")).get(0), "priceGroup");
    }

    private UUID haircut() {
        return jdbc.queryForObject("SELECT id FROM salon_services WHERE shop_id = ? AND name = 'Haircut'", UUID.class, salon);
    }

    private long priceOf(UUID service) {
        Long paise = jdbc.queryForObject("SELECT price_paise FROM salon_services WHERE id = ?", Long.class, service);
        return paise == null ? -1 : paise;
    }

    private void price(UUID service, long paise) {
        Long version = jdbc.queryForObject("SELECT version FROM salon_services WHERE id = ?", Long.class, service);
        Reply r = patch("/salon/services/" + service, Map.of("version", version, "pricePaise", paise), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private Reply suggest(UUID service, long paise) {
        return post("/admin/price-groups/" + salon + "/price-suggestions", Map.of("serviceId", service, "pricePaise", paise), admin);
    }

    private Reply answer(String suggestion, boolean yes, UUID who) {
        return post("/salon/price-suggestions/" + suggestion + "/answer", Map.of("yes", yes), who);
    }

    private long version() {
        Long v = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
        return v == null ? -1 : v;
    }

    private int count(String table) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "94" + String.format("%08d", ++phones));
        return id;
    }

    private String token(UUID who) {
        boolean onTeam = !"NONE".equals(jdbc.queryForObject("SELECT admin_role FROM users WHERE id = ?", String.class, who));
        return jwt.issue(new AuthPrincipal(who, null, null, onTeam), sessions.currentGeneration(who)).token();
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

    private Reply patch(String path, Object body, UUID who) {
        return call(HttpMethod.PATCH, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        if (path.startsWith("/shops/me")) {
            TestData.unlockEditing(jdbc, redis);
        }
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> h.setBearerAuth(token(who)));
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> {
            int status = res.getStatusCode().value();
            String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
            return new Reply(status, text.isBlank() ? Map.of() : JSON.readValue(text, Object.class), text);
        });
    }

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private record Reply(int status, Object body, String text) {
    }
}
