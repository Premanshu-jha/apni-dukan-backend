package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.OfferMessageJob;
import in.apnidukan.salon.service.OfferPricesJob;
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
 * An offer's prices fixed in rupees when it is published, and the lowest price of the 30 days before it (V282), end to
 * end against real Postgres: the history is written by the app itself, the clock moved by the test.
 *
 * "Now" is Thursday 10 Dec 2026, 10:00 in India, so the 30 days began on 10 November at midnight. The salon is open
 * every day 10:00-21:00; Raju does its services. Haircut costs ₹200 and Beard trim ₹100 since 1 September.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, OfferPricesIntegrationTest.Fakes.class})
class OfferPricesIntegrationTest {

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
    @Autowired OfferPricesJob job;
    @Autowired OfferMessageJob offerMessages;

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

    // ---------- the lowest price ----------

    @Test
    void theSevenSampleCases() {
        // 1. ₹100 since September, raised to ₹150 on 1 December
        CLOCK.set(SEPTEMBER);
        UUID raised = add("Raised", 10000);
        UUID off = add("Off", 8000);
        UUID old = add("Again", 8000);
        UUID typo = add("Typo", 15000);
        UUID from = add("From", 20000);
        UUID offered = add("Offered", 20000);
        // 2. Switched off at ₹80 before the 30 days, on again at ₹120 inside them
        CLOCK.set(at("2026-11-01T10:00"));
        edit(off, Map.of("active", false));
        // 3. Switched off at ₹80 inside the 30 days, added again under the same name at ₹120
        CLOCK.set(at("2026-11-20T10:00"));
        edit(old, Map.of("active", false));
        // 7. An earlier offer: ₹200 less 10% for one day
        assertThat(publish(offer(10, List.of(offered), "2026-11-21", "2026-11-21", "10:00", "12:00")).status())
                .isEqualTo(201);
        CLOCK.set(at("2026-12-01T10:00"));
        edit(raised, Map.of("pricePaise", 15000));
        // 4. ₹15 typed for ₹150, corrected a minute later
        edit(typo, Map.of("pricePaise", 1500));
        CLOCK.advance(Duration.ofMinutes(1));
        edit(typo, Map.of("pricePaise", 15000));
        // 5. Fixed ₹200 changed to "from ₹150"
        edit(from, Map.of("pricePaise", 15000, "priceIsFrom", true));
        CLOCK.set(at("2026-12-05T10:00"));
        edit(off, Map.of("active", true, "pricePaise", 12000));
        UUID again = add("AGAIN", 12000);
        // 6. A service only 5 days old, and one with no time before the offer at all
        UUID fresh = add("New", 9000);
        CLOCK.set(NOW);
        UUID none = add("None", 9000);

        Object services = field(preview(offer(20, List.of(), "2026-12-11", "2026-12-12", null, null)), "services");
        assertLowest(services, raised, 10000, "LAST_30_DAYS", "2026-12-01");
        assertLowest(services, off, 12000, "LAST_30_DAYS", "2026-12-10");   // not a new service
        assertLowest(services, again, 8000, "LAST_30_DAYS", "2026-11-20");
        assertLowest(services, typo, 1500, "LAST_30_DAYS", "2026-12-01");
        assertLowest(services, from, 15000, "LAST_30_DAYS", "2026-12-10");
        assertThat(field(priceOf(services, from), "lowestPriceIsFrom")).isEqualTo(true);
        assertLowest(services, fresh, 9000, "BEFORE_OFFER", "2026-12-10");
        assertLowest(services, offered, 18000, "LAST_30_DAYS", "2026-11-21");
        assertThat(field(priceOf(services, none), "lowestPricePaise")).isNull();
        assertThat(field(priceOf(services, none), "lowestPeriod")).isNull();
        assertThat(field(priceOf(services, none), "lower")).isEqualTo(false);
        assertThat(field(byService(services, none), "lowestOn")).isNull();
        // ₹150 less 20% is ₹120: more than the ₹100 of November
        assertThat(field(priceOf(services, raised), "lower")).isEqualTo(false);
    }

    @Test
    void onlyPricesSinceTheSalonWentLiveCount() {
        // Its first approval, as the history has it: 1 December; the ₹50 before it was a draft
        jdbc.update("INSERT INTO revinfo (rev, revtstmp) VALUES (-1, ?)", at("2026-12-01T10:00").toEpochMilli());
        jdbc.update("INSERT INTO shops_aud (id, rev, revtype, status, updated_at) VALUES (?, -1, 1, 'APPROVED', ?)",
                salon, Timestamp.from(at("2026-12-01T10:00")));
        CLOCK.set(SEPTEMBER);
        UUID draft = add("Draft", 5000);
        CLOCK.set(at("2026-11-30T10:00"));
        edit(draft, Map.of("pricePaise", 10000));
        CLOCK.set(NOW);
        Object services = field(preview(offer(20, List.of(draft), "2026-12-11", "2026-12-11", null, null)), "services");
        assertLowest(services, draft, 10000, "BEFORE_OFFER", "2026-12-10");
        assertThat(field(priceOf(services, draft), "lower")).isEqualTo(true);
    }

    @Test
    void theThirtyDaysBeginAtMidnightInIndia() {
        CLOCK.set(SEPTEMBER);
        UUID before = add("Before", 5000);
        UUID after = add("After", 5000);
        CLOCK.set(at("2026-11-10T00:00"));
        edit(before, Map.of("pricePaise", 10000));   // ₹50 until exactly the midnight they begin
        CLOCK.set(at("2026-11-10T00:01"));
        edit(after, Map.of("pricePaise", 10000));
        for (String now : List.of("2026-12-10T00:01", "2026-12-10T23:59")) {   // the 9th and the 10th in UTC
            CLOCK.set(at(now));
            Object services = field(preview(offer(20, List.of(before, after), "2026-12-11", "2026-12-11", null, null)),
                    "services");
            assertLowest(services, before, 10000, "LAST_30_DAYS", "2026-12-10");
            assertLowest(services, after, 5000, "LAST_30_DAYS", "2026-11-10");
        }
        CLOCK.set(at("2026-12-11T00:00"));   // a day later neither counts
        Object services = field(preview(offer(20, List.of(before, after), "2026-12-11", "2026-12-11", null, null)),
                "services");
        assertLowest(services, after, 10000, "LAST_30_DAYS", "2026-12-10");
    }

    @Test
    void anOfferEndedEarlyCountsAndTheSameOfferAgainIsNoCutAndTellsNobody() {
        UUID customer = person();
        completedVisit(customer);
        CLOCK.set(at("2026-12-03T10:00"));
        Reply first = publish(offer(20, List.of(haircut), "2026-12-04", "2026-12-08", null, null));
        assertThat(field(first.body(), "notified")).isEqualTo(0);
        assertThat(offerMessages.runOnce()).isEqualTo(1);
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(post("/salon/offers/" + offerId(first) + "/end", Map.of(), owner).status()).isEqualTo(200);
        CLOCK.set(NOW);

        Map<String, Object> again = offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null);
        Object preview = preview(again);
        assertLowest(field(preview, "services"), haircut, 16000, "LAST_30_DAYS", "2026-12-03");
        assertThat(field(preview, "lowerServices")).isEqualTo(0);
        assertThat(field(preview, "percentShown")).isNull();
        assertThat(field(preview, "customers")).isEqualTo(0);   // no message goes
        Reply second = publish(again);
        assertThat(second.status()).as(second.text()).isEqualTo(201);
        assertThat(field(second.body(), "notified")).isEqualTo(0);
        assertThat(field(field(second.body(), "offer"), "lower")).isEqualTo(false);
        assertThat(offerMessages.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE ref_id = '" + offerId(second) + "'")).isZero();

        // They still pay it, but nothing calls it an offer: no earlier price, no percentage
        Object badge = field(card(), "offer");
        assertThat(field(badge, "lower")).isEqualTo(false);
        assertThat(field(badge, "service")).isNull();
        assertThat(field(badge, "percentShown")).isNull();
        Reply booked = book(customer, at("2026-12-11T11:00"), haircut);
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        assertThat(field(booked.body(), "totalPricePaise")).isEqualTo(16000);
        assertThat(field(booked.body(), "totalLowestPricePaise")).isNull();
    }

    // ---------- fixed prices ----------

    @Test
    void offerPricesAreRoundedDownAndStayWhenTheListPriceChanges() {
        CLOCK.set(SEPTEMBER);
        UUID odd = add("Odd", 10100);
        CLOCK.set(NOW);
        skills(List.of(haircut, beard, odd));
        Map<String, Object> all = offer(20, List.of(), "2026-12-11", "2026-12-12", null, null);
        assertThat(field(preview(all), "percentShown")).isEqualTo(20);
        Reply published = publish(all);
        assertThat(published.status()).as(published.text()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT offer_price_paise FROM salon_offer_prices WHERE service_id = ?",
                Long.class, odd)).isEqualTo(8000L);   // ₹80.80: ₹81 would be only 19.8% off
        UUID customer = person();
        assertThat(field(service(customer, odd), "offerPricePaise")).isEqualTo(8000);

        // Raised: the offer price stays, and so does the lowest before it
        edit(haircut, Map.of("pricePaise", 30000));
        Map<?, ?> cut = service(customer, haircut);
        assertThat(cut.get("pricePaise")).isEqualTo(30000);
        assertThat(cut.get("offerPricePaise")).isEqualTo(16000);
        assertThat(field(cut.get("offerPrice"), "lowestPricePaise")).isEqualTo(20000);
        assertThat(field(cut.get("offerPrice"), "offerId")).isEqualTo(offerId(published).toString());
        // Lowered below the offer price: its own price is charged, with no offer on it
        edit(beard, Map.of("pricePaise", 7000));
        assertThat(service(customer, beard).get("offerPricePaise")).isNull();
        assertThat(service(customer, beard).get("offerPrice")).isNull();
        Object slot = firstStart(customer, "2026-12-11", haircut, beard);
        assertThat(field(slot, "pricePaise")).isEqualTo(16000 + 7000);
        assertThat(field(slot, "listPricePaise")).isEqualTo(30000 + 7000);
        assertThat(field(slot, "lowestTotalPaise")).isEqualTo(20000 + 7000);

        // Added after it was published: not in it, "all services" or not
        UUID later = add("Later", 5000);
        skills(List.of(haircut, beard, odd, later));
        assertThat(service(customer, later).get("offerPricePaise")).isNull();
        Object shown = ((List<?>) field(get("/salons/" + salon, customer).body(), "offers")).get(0);
        assertThat(field(shown, "allServices")).isEqualTo(false);
        assertThat((List<?>) field(shown, "serviceIds")).asString().contains(haircut.toString())
                .doesNotContain(later.toString());
        // ... so an offer of its own at the same time isn't in the way
        assertThat(publish(offer(10, List.of(later), "2026-12-11", "2026-12-11", null, null)).status()).isEqualTo(201);
        assertThat(field(publish(offer(10, List.of(haircut), "2026-12-11", "2026-12-11", null, null)).body(), "code"))
                .isEqualTo("OFFER_OVERLAPS");
    }

    @Test
    void everyAnswerCarriesThePricesAndWhatOlderAppsReadStaysAsItWas() {
        UUID customer = person();
        completedVisit(customer);
        // The beard trim was ₹85 at the end of November: 20% off its ₹100 is only 6% below that
        CLOCK.set(at("2026-11-25T10:00"));
        edit(beard, Map.of("pricePaise", 8500));
        CLOCK.set(at("2026-11-26T10:00"));
        edit(beard, Map.of("pricePaise", 10000));
        CLOCK.set(NOW);
        Map<String, Object> body = offer(20, List.of(), "2026-12-11", "2026-12-11", "10:00", "12:00");
        Object preview = preview(body);
        assertThat(field(preview, "percentShown")).isNull();
        assertThat(field(preview, "lowerServices")).isEqualTo(2);
        assertThat(field(preview, "customers")).as("no number below 5").isEqualTo(0);
        Reply published = publish(body);
        String offer = offerId(published).toString();
        assertThat((List<?>) field(field(published.body(), "offer"), "prices")).hasSize(2);
        assertThat(field(field(published.body(), "offer"), "lower")).isEqualTo(true);

        // The message: both named, each with its own two prices
        assertThat(offerMessages.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT title || ' / ' || body FROM notification_jobs WHERE type = "
                + "'BOOKING_OFFER' AND channel = 'PUSH'", String.class)).isEqualTo("New offer at Sharma Hair / "
                + "Haircut ₹160. Lowest in the 30 days before this offer: ₹200. Beard trim ₹80. Lowest in the 30 days "
                + "before this offer: ₹85. Offer: 11 Dec, 10 AM to 12 PM. See all prices in the app.");

        // The card
        Object badge = field(card(), "offer");
        assertThat(field(badge, "percentOff")).isEqualTo(20);
        assertThat(field(badge, "startsOn")).isEqualTo("2026-12-11");
        assertThat(field(badge, "endsOn")).isEqualTo("2026-12-11");
        assertThat(field(badge, "id")).isEqualTo(offer);
        assertThat(field(badge, "from")).isEqualTo("10:00");
        assertThat(field(badge, "until")).isEqualTo("12:00");
        assertThat(field(badge, "percentShown")).isNull();
        assertThat(field(field(badge, "service"), "name")).isEqualTo("Haircut");
        assertThat(field(field(field(badge, "service"), "price"), "lowestPricePaise")).isEqualTo(20000);
        assertThat(field(badge, "moreServices")).isEqualTo(1);

        // The page
        Object shown = ((List<?>) field(get("/salons/" + salon, customer).body(), "offers")).get(0);
        assertThat(field(shown, "allServices")).isEqualTo(true);
        assertThat((List<?>) field(shown, "serviceIds")).isEmpty();
        assertThat(field(byService(field(shown, "prices"), beard), "lowestPricePaise")).isEqualTo(8500);

        // The free times: only inside its hours
        Object slots = slots(customer, "2026-12-11", haircut, beard);
        assertThat((List<?>) field(slots, "offerPrices")).hasSize(2);
        Object inside = start(slots, "10:00");
        assertThat(field(inside, "pricePaise")).isEqualTo(24000);
        assertThat(field(inside, "listPricePaise")).isEqualTo(30000);
        assertThat(field(inside, "lowestTotalPaise")).isEqualTo(28500);
        assertThat(field(inside, "offerIds")).isEqualTo(List.of(offer));
        Object outside = start(slots, "12:00");
        assertThat(field(outside, "pricePaise")).isEqualTo(30000);
        assertThat(field(outside, "listPricePaise")).isNull();
        assertThat(field(outside, "lowestTotalPaise")).isNull();
        assertThat((List<?>) field(outside, "offerIds")).isEmpty();

        // The booking, as made and as read later, also once the offer is over
        Reply booked = book(customer, at("2026-12-11T10:00"), haircut, beard);
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        assertThat(post("/salon/offers/" + offer + "/end", Map.of(), owner).status()).isEqualTo(200);
        for (Object b : List.of(booked.body(), get("/bookings/" + id(booked), customer).body())) {
            assertThat(field(b, "totalPricePaise")).isEqualTo(24000);
            assertThat(field(b, "totalListPricePaise")).isEqualTo(30000);
            assertThat(field(b, "totalLowestPricePaise")).isEqualTo(28500);
            Map<?, ?> line = byService(field(b, "services"), beard);
            assertThat(line.get("listPricePaise")).isEqualTo(10000);
            assertThat(field(line.get("offerPrice"), "lowestPricePaise")).isEqualTo(8500);
            assertThat(field(line.get("offerPrice"), "lowestPeriod")).isEqualTo("LAST_30_DAYS");
        }
        // The owner's list: an ended offer without its prices
        Object listed = field(((List<?>) get("/salon/offers", owner).body()).get(0), "offer");
        assertThat((List<?>) field(listed, "prices")).isEmpty();
        assertThat(field(listed, "lower")).isEqualTo(true);
        // Moved to the next day, where there is no offer: the prices without it
        Reply moved = post("/bookings/" + id(booked) + "/reschedule", Map.of("startAt",
                at("2026-12-12T10:00").toString()), customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(field(moved.body(), "totalPricePaise")).isEqualTo(30000);
        assertThat(field(moved.body(), "totalLowestPricePaise")).isNull();
        assertThat(field(byService(field(moved.body(), "services"), beard), "offerPrice")).isNull();
    }

    @Test
    void aMessageNamesOnlyWhatIsReallyLower() {
        completedVisit(person());
        CLOCK.set(at("2026-12-01T10:00"));
        edit(beard, Map.of("pricePaise", 8000));
        CLOCK.set(at("2026-12-02T10:00"));
        edit(beard, Map.of("pricePaise", 10000));
        CLOCK.set(NOW);
        Reply published = publish(offer(20, List.of(), "2026-12-11", "2026-12-12", null, null));
        assertThat(field(published.body(), "notified")).isEqualTo(0);
        assertThat(offerMessages.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'BOOKING_OFFER' AND channel = "
                + "'PUSH'", String.class)).isEqualTo("Haircut ₹160. Lowest in the 30 days before this offer: ₹200. "
                + "Offer: 11 Dec – 12 Dec. See all prices in the app.");
    }

    @Test
    void aListPriceLoweredWhileItRunsLeavesThePriceAloneAndTakesThePercentageAwayEverywhere() {
        UUID customer = person();
        assertThat(publish(offer(20, List.of(), "2026-12-11", "2026-12-12", null, null)).status()).isEqualTo(201);
        assertThat(field(offerShown(customer), "percentShown")).isEqualTo(20);
        assertThat(field(field(card(), "offer"), "percentShown")).isEqualTo(20);

        edit(haircut, Map.of("pricePaise", 17000));
        Object cut = service(customer, haircut).get("offerPrice");
        assertThat(field(cut, "offerPricePaise")).isEqualTo(16000);
        assertThat(field(cut, "lowestPricePaise")).isEqualTo(20000);
        assertThat(field(cut, "lower")).isEqualTo(false);
        assertThat(field(firstStart(customer, "2026-12-11", haircut), "lowestTotalPaise")).isNull();
        assertThat(field(firstStart(customer, "2026-12-11", haircut, beard), "lowestTotalPaise"))
                .isEqualTo(16000 + 10000);
        assertThat(field(field(field(card(), "offer"), "service"), "name")).isEqualTo("Beard trim");
        assertThat(field(field(card(), "offer"), "moreServices")).isEqualTo(0);
        Reply booked = book(customer, at("2026-12-11T10:00"), haircut);
        assertThat(field(booked.body(), "totalPricePaise")).as(booked.text()).isEqualTo(16000);
        assertThat(field(booked.body(), "totalLowestPricePaise")).isNull();
        assertNoPercentAnywhere(customer);

        // Back at ₹200, and the beard trim down to its offer price: it isn't cut any more
        edit(haircut, Map.of("pricePaise", 20000));
        assertThat(field(offerShown(customer), "percentShown")).isEqualTo(20);
        edit(beard, Map.of("pricePaise", 8000));
        assertThat(field(offerShown(customer), "allServices")).isEqualTo(true);
        assertNoPercentAnywhere(customer);
        // The owner's own list: in the salon's order with names, only what is still cheaper
        Object mine = field(((List<?>) get("/salon/offers", owner).body()).get(0), "offer");
        assertThat((List<?>) field(mine, "prices")).hasSize(1);
        assertThat(field(((List<?>) field(mine, "prices")).get(0), "name")).isEqualTo("Haircut");
    }

    private void assertNoPercentAnywhere(UUID customer) {
        assertThat(field(offerShown(customer), "percentShown")).isNull();
        assertThat(field(field(card(), "offer"), "percentShown")).isNull();
        for (String path : List.of("/salon/offers", "/salon/offers/current")) {
            Object offer = field(((List<?>) get(path, owner).body()).get(0), "offer");
            assertThat(field(offer, "percentShown")).as(path).isNull();
            assertThat(field(offer, "lower")).as(path).isEqualTo(true);
        }
    }

    /** The salon's first offer as its page shows it. */
    private Object offerShown(UUID customer) {
        return ((List<?>) field(get("/salons/" + salon, customer).body(), "offers")).get(0);
    }

    @Test
    void theCardTakesTheSoonestOfferThatIsReallyLower() {
        // ₹80 for a beard trim at the start of December: the same again is no cut
        CLOCK.set(at("2026-12-01T10:00"));
        Reply once = publish(offer(20, List.of(beard), "2026-12-02", "2026-12-02", null, null));
        assertThat(once.status()).as(once.text()).isEqualTo(201);
        CLOCK.set(NOW);
        UUID repeat = offerId(publish(offer(20, List.of(beard), "2026-12-11", "2026-12-11", null, null)));
        assertThat(field(field(card(), "offer"), "id")).as("the only one").isEqualTo(repeat.toString());
        assertThat(field(field(card(), "offer"), "lower")).isEqualTo(false);
        UUID real = offerId(publish(offer(20, List.of(haircut), "2026-12-13", "2026-12-14", null, null)));
        Object badge = field(card(), "offer");
        assertThat(field(badge, "id")).isEqualTo(real.toString());
        assertThat(field(badge, "startsOn")).isEqualTo("2026-12-13");
        assertThat(field(badge, "lower")).isEqualTo(true);
        assertThat((List<?>) field(get("/salons/" + salon, person()).body(), "offers")).hasSize(2);   // the page has both
    }

    @Test
    void aServiceNobodyThereDoesIsNeitherToldNorCounted() {
        completedVisit(person());
        CLOCK.set(SEPTEMBER);
        UUID colour = add("Hair colour", 100000);
        CLOCK.set(NOW);
        Object alone = preview(offer(20, List.of(colour), "2026-12-11", "2026-12-12", null, null));
        assertThat(field(alone, "lowerServices")).isEqualTo(0);
        assertThat(field(alone, "customers")).isEqualTo(0);
        assertThat(field(alone, "percentShown")).isNull();
        Map<String, Object> all = offer(20, List.of(), "2026-12-11", "2026-12-12", null, null);
        Object preview = preview(all);
        assertThat(field(byService(field(preview, "services"), colour), "bookable")).isEqualTo(false);
        assertThat(field(byService(field(preview, "services"), haircut), "bookable")).isEqualTo(true);
        assertThat(field(preview, "lowerServices")).isEqualTo(2);
        Reply published = publish(all);
        assertThat(published.status()).as(published.text()).isEqualTo(201);
        assertThat(offerMessages.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'BOOKING_OFFER' AND channel = "
                + "'PUSH'", String.class)).contains("Haircut").contains("Beard trim").doesNotContain("colour")
                .doesNotContain("more service");
        // Nor in what is said of it: a colour at ₹800 before it would take "20%" away, but nobody can book one;
        // the same while it runs and once it has ended
        jdbc.update("UPDATE salon_offer_prices SET lowest_price_paise = 80000 WHERE service_id = ?", colour);
        jdbc.update("UPDATE salon_offers SET notified = notified");   // the setups in memory read it again
        for (String path : List.of("/salon/offers/current", "/salon/offers")) {
            assertThat(field(field(((List<?>) get(path, owner).body()).get(0), "offer"), "percentShown")).as(path)
                    .isEqualTo(20);
        }
        Reply ended = post("/salon/offers/" + offerId(published) + "/end", Map.of(), owner);
        assertThat(field(field(ended.body(), "offer"), "percentShown")).as(ended.text()).isEqualTo(20);
        assertThat(field(field(((List<?>) get("/salon/offers", owner).body()).get(0), "offer"), "percentShown"))
                .isEqualTo(20);
    }

    @Test
    void aServiceUnderOneRupeeDoesntStopTheOffer() {
        UUID half = add("Half a rupee", 50);
        Reply published = publish(offer(20, List.of(), "2026-12-11", "2026-12-12", null, null));
        assertThat(published.status()).as(published.text()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT offer_price_paise FROM salon_offer_prices WHERE service_id = ?",
                Long.class, half)).isEqualTo(50L);
    }

    /** Neha's S4: the amount is the same, and yet it isn't the price she saw. */
    @Test
    void aFixedPriceDoesntBecomeAnOpenOneBetweenLookingAndBooking() {
        UUID customer = person();
        Map<String, Object> body = new HashMap<>(Map.of("salonId", salon.toString(), "serviceIds", List.of(haircut), "startAt",
                at("2026-12-11T11:00").toString(), "expectedPricePaise", 20000, "expectedPriceIsFrom", false));
        jdbc.update("UPDATE salon_services SET price_is_from = true, version = version + 1 WHERE id = ?", haircut);
        Reply refused = call(HttpMethod.POST, "/bookings", body, customer, UUID.randomUUID());
        assertThat(refused.status()).as(refused.text()).isEqualTo(409);
        assertThat(field(refused.body(), "code")).isEqualTo("PRICE_CHANGED");
        assertThat(field(refused.body(), "details")).isEqualTo(Map.of("pricePaise", 20000, "priceIsFrom", true));
        assertThat(count("appointments")).isZero();
        body.put("expectedPriceIsFrom", true);   // she saw it now
        assertThat(call(HttpMethod.POST, "/bookings", body, customer, UUID.randomUUID()).status()).isEqualTo(201);
        body.remove("expectedPriceIsFrom");      // an app of before says nothing of it
        body.put("startAt", at("2026-12-11T15:00").toString());
        assertThat(call(HttpMethod.POST, "/bookings", body, customer, UUID.randomUUID()).status()).isEqualTo(201);
    }

    @Test
    void aMoveIsRefusedWhenThePriceShownHasChanged() {
        UUID customer = person();
        UUID offer = offerId(publish(offer(20, List.of(haircut), "2026-12-12", "2026-12-12", null, null)));
        UUID booking = id(book(customer, at("2026-12-11T11:00"), haircut));
        assertThat(field(start(slots(customer, "2026-12-12", haircut), "11:00"), "pricePaise")).isEqualTo(16000);
        assertThat(post("/salon/offers/" + offer + "/end", Map.of(), owner).status()).isEqualTo(200);
        Map<String, Object> move = new HashMap<>(Map.of("startAt", at("2026-12-12T11:00").toString(),
                "expectedPricePaise", 16000));
        Reply refused = post("/bookings/" + booking + "/reschedule", move, customer);
        assertThat(refused.status()).as(refused.text()).isEqualTo(409);
        assertThat(field(refused.body(), "code")).isEqualTo("PRICE_CHANGED");
        assertThat(field(field(refused.body(), "details"), "pricePaise")).isEqualTo(20000);
        assertThat(Instant.parse((String) field(get("/bookings/" + booking, customer).body(), "startsAt")))
                .as("nothing moved").isEqualTo(at("2026-12-11T11:00"));
        move.put("expectedPricePaise", 20000);
        Reply moved = post("/bookings/" + booking + "/reschedule", move, customer);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(Instant.parse((String) field(moved.body(), "startsAt"))).isEqualTo(at("2026-12-12T11:00"));
    }

    @Test
    void anotherSalonsOwnerCantEndOrReadAnOffer() {
        UUID offer = offerId(publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null)));
        UUID other = person();
        UUID theirs = UUID.randomUUID();
        TestData.salon(jdbc, theirs, other);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", theirs);
        Reply refused = post("/salon/offers/" + offer + "/end", Map.of(), other);
        assertThat(refused.status()).as(refused.text()).isEqualTo(404);
        assertThat(field(refused.body(), "code")).isEqualTo("OFFER_NOT_FOUND");
        assertThat(count("salon_offers WHERE ended_at IS NULL")).isEqualTo(1);
        assertThat((List<?>) get("/salon/offers", other).body()).isEmpty();
        assertThat((List<?>) get("/salon/offers/current", other).body()).isEmpty();
        assertThat(field(post("/salon/offers/preview", offer(20, List.of(haircut), "2026-12-11", "2026-12-11", null,
                null), other).body(), "services")).isNull();
    }

    @Test
    void theDayBoardAndTheTeamsListCarryThePrices() {
        assertThat(publish(offer(20, List.of(), "2026-12-11", "2026-12-12", null, null)).status()).isEqualTo(201);
        id(book(person(), at("2026-12-11T11:00"), haircut));
        Reply day = get("/salon/day?date=2026-12-11", owner);
        assertThat(day.status()).as(day.text()).isEqualTo(200);
        Object column = ((List<?>) field(day.body(), "barbers")).get(0);
        Object line = byService(field(((List<?>) field(column, "appointments")).get(0), "services"), haircut);
        assertThat(field(line, "pricePaise")).isEqualTo(16000);
        assertThat(field(field(line, "offerPrice"), "lowestPricePaise")).isEqualTo(20000);
        assertThat(field(field(line, "offerPrice"), "lower")).isEqualTo(true);
        Object team = field(((List<?>) get("/salon/offers/current", owner).body()).get(0), "offer");
        assertThat(((List<?>) field(team, "prices")).stream().map(p -> String.valueOf(field(p, "name"))).toList())
                .isEqualTo(List.of("Haircut", "Beard trim"));
        assertThat(field(byService(field(team, "prices"), beard), "offerPricePaise")).isEqualTo(8000);
    }

    // ---------- at the same moment, and offers from before ----------

    @Test
    void twoPublishedAtOnceNeverBothRunOnOneServiceAndEachHasItsPrices() throws Exception {
        for (int round = 0; round < 5; round++) {
            CLOCK.set(NOW.plus(Duration.ofHours(round)));
            jdbc.update("DELETE FROM salon_offer_prices");
            jdbc.update("DELETE FROM salon_offers");
            Map<String, Object> body = offer(20, List.of(), "2026-12-11", "2026-12-12", null, null);
            ExecutorService two = Executors.newFixedThreadPool(2);
            try {
                Future<Reply> a = two.submit(() -> publish(body));
                Future<Reply> b = two.submit(() -> publish(body));
                assertThat(List.of(a.get().status(), b.get().status())).containsExactlyInAnyOrder(201, 409);
            } finally {
                two.shutdownNow();
            }
            assertThat(count("salon_offers WHERE prices_fixed_at = created_at")).isEqualTo(1);
            assertThat(count("salon_offer_prices WHERE offer_price_paise IN (16000, 8000)")).isEqualTo(2);
        }
    }

    @Test
    void anOfferFromBeforeIsFixedOnceAsItWasWhenItWasPublished() {
        // As an older server published it on 5 December: 20% off all services, no fixed prices
        UUID before = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-06', '2026-12-12', 0, ?, ?)", before, salon,
                owner, Timestamp.from(at("2026-12-05T10:00")));
        CLOCK.set(at("2026-12-08T10:00"));
        edit(haircut, Map.of("pricePaise", 25000));
        UUID added = add("Added since", 5000);
        skills(List.of(haircut, beard, added));
        CLOCK.set(NOW);
        UUID customer = person();
        // Until the job has run: the percentage off today's prices, and no earlier price is told
        Map<?, ?> cut = service(customer, haircut);
        assertThat(cut.get("offerPricePaise")).isEqualTo(20000);
        assertThat(field(cut.get("offerPrice"), "lowestPricePaise")).isNull();
        assertThat(field(cut.get("offerPrice"), "lower")).isEqualTo(false);
        assertThat(service(customer, added).get("offerPricePaise")).isEqualTo(4000);

        assertThat(job.runOnce()).isEqualTo(1);
        cut = service(customer, haircut);
        assertThat(cut.get("offerPricePaise")).isEqualTo(16000);   // off the ₹200 of 5 December
        assertThat(field(cut.get("offerPrice"), "lowestPricePaise")).isEqualTo(20000);
        assertThat(field(cut.get("offerPrice"), "lower")).isEqualTo(true);
        assertThat(service(customer, added).get("offerPricePaise")).isNull();
        assertThat(job.runOnce()).isZero();
        assertThat(count("salon_offer_prices")).isEqualTo(2);
        // An ended one, or one whose last day is over, is left as it is
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-06', '2026-12-09', 0, ?, ?)",
                UUID.randomUUID(), salon, owner, Timestamp.from(at("2026-12-05T10:00")));
        assertThat(job.runOnce()).isZero();
    }

    @Test
    void aBookingPaidMoreThanTheFixedLowestIsNeverCalledLower() {
        // From an older server on 5 December, the haircut raised to ₹300 since: 20% off today's price is ₹240
        oldOffer("2026-12-05T10:00", "2026-12-12", true);
        CLOCK.set(at("2026-12-08T10:00"));
        edit(haircut, Map.of("pricePaise", 30000));
        CLOCK.set(NOW);
        UUID customer = person();
        UUID booking = id(book(customer, at("2026-12-11T11:00"), haircut));
        assertThat(job.runOnce()).isEqualTo(1);   // fixed at ₹160, the lowest before it ₹200
        Object b = get("/bookings/" + booking, customer).body();
        assertThat(field(b, "totalPricePaise")).isEqualTo(24000);
        assertThat(field(b, "totalLowestPricePaise")).isNull();
        assertThat(field(field(byService(field(b, "services"), haircut), "offerPrice"), "lower")).isEqualTo(false);
    }

    @Test
    void offersThatCantBeFixedNeverHoldUpTheOthersHoweverMany() {
        // Published before the salon had any service: no price then. They end first, and fill more than one batch (2)
        for (int i = 0; i < 3; i++) {
            oldOffer("2026-08-01T10:00", "2026-12-11", true);
        }
        for (int i = 0; i < 3; i++) {
            oldOffer("2026-12-05T10:00", "2026-12-12", true);
        }
        assertThat(job.runOnce()).isEqualTo(3);
        assertThat(count("salon_offers WHERE prices_fixed_at IS NULL")).isEqualTo(3);
        assertThat(job.runOnce()).isZero();
    }

    /** An offer of 20% as an older server published it: no fixed prices. */
    private void oldOffer(String published, String lastDay, boolean all) {
        jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                + "created_by, created_at) VALUES (?, ?, 20, ?, ?::date, ?::date, 0, ?, ?)", UUID.randomUUID(), salon,
                all, published.substring(0, 10), lastDay, owner, Timestamp.from(at(published)));
    }

    // ---------- a new price under half the old one ----------

    @Test
    void addingAServiceAgainForUnderHalfItsPriceIsAskedAboutToo() {
        edit(haircut, Map.of("active", false));
        Map<String, Object> typo = service("HAIRCUT", 30, 1500, null);
        typo.put("priceChecked", false);
        CLOCK.advance(Duration.ofHours(1));
        Reply asked = post("/salon/services", typo, owner);
        assertThat(asked.status()).as(asked.text()).isEqualTo(409);
        assertThat(field(asked.body(), "code")).isEqualTo("PRICE_UNDER_HALF");
        assertThat(field(asked.body(), "details")).isEqualTo(Map.of("oldPricePaise", 20000, "newPricePaise", 1500,
                "name", "HAIRCUT"));
        // Several at once: none is saved, and the answer says which one
        Map<String, Object> fresh = service("Shave", 15, 3000, null);
        fresh.put("priceChecked", false);
        Reply batch = post("/salon/services/batch", Map.of("services", List.of(fresh, typo)), owner);
        assertThat(batch.status()).as(batch.text()).isEqualTo(409);
        assertThat(field(field(batch.body(), "details"), "index")).isEqualTo(1);
        assertThat(count("salon_services")).isEqualTo(2);
        // Sure of it; and an older app, which doesn't ask
        typo.put("priceChecked", true);
        Reply sure = post("/salon/services/batch", Map.of("services", List.of(fresh, typo)), owner);
        assertThat(sure.status()).as(sure.text()).isEqualTo(201);
        assertThat(((List<?>) sure.body()).stream().map(s -> field(s, "priceUnderHalf")).toList())
                .isEqualTo(List.of(false, true));
        edit(beard, Map.of("active", false));
        CLOCK.advance(Duration.ofHours(1));
        Reply older = post("/salon/services", service("Beard trim", 15, 1000, null), owner);
        assertThat(older.status()).as(older.text()).isEqualTo(201);
        assertThat(field(older.body(), "priceUnderHalf")).isEqualTo(true);
    }

    @Test
    void aPriceUnderHalfTheOldOneIsAskedAboutFirstWhenTheAppCanAsk() {
        Map<String, Object> typo = new HashMap<>(Map.of("version", 0, "pricePaise", 2000, "priceChecked", false));
        Reply asked = call(HttpMethod.PATCH, "/salon/services/" + haircut, typo, owner, null);
        assertThat(asked.status()).as(asked.text()).isEqualTo(409);
        assertThat(field(asked.body(), "code")).isEqualTo("PRICE_UNDER_HALF");
        assertThat(field(asked.body(), "details")).isEqualTo(Map.of("oldPricePaise", 20000, "newPricePaise", 2000,
                "name", "Haircut"));
        assertThat(count("salon_services_aud WHERE id = '" + haircut + "'")).as("nothing saved").isEqualTo(1);
        // Exactly half is no surprise
        typo.put("pricePaise", 10000);
        Reply half = call(HttpMethod.PATCH, "/salon/services/" + haircut, typo, owner, null);
        assertThat(half.status()).as(half.text()).isEqualTo(200);
        assertThat(field(half.body(), "priceUnderHalf")).isEqualTo(false);
        // He says it is right
        Reply sure = call(HttpMethod.PATCH, "/salon/services/" + haircut, Map.of("version", 1, "pricePaise", 4000,
                "priceChecked", true), owner, null);
        assertThat(sure.status()).as(sure.text()).isEqualTo(200);
        assertThat(field(sure.body(), "priceUnderHalf")).isEqualTo(true);
        // An older app doesn't ask: saved as always
        Reply older = call(HttpMethod.PATCH, "/salon/services/" + beard, Map.of("version", 0, "pricePaise", 1000), owner,
                null);
        assertThat(older.status()).as(older.text()).isEqualTo(200);
        assertThat(field(older.body(), "priceUnderHalf")).isEqualTo(true);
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

    private static Object priceOf(Object services, UUID service) {
        return field(byService(services, service), "offerPrice");
    }

    private static void assertLowest(Object services, UUID service, int paise, String period, String on) {
        Object price = priceOf(services, service);
        assertThat(field(price, "lowestPricePaise")).as(String.valueOf(byService(services, service))).isEqualTo(paise);
        assertThat(field(price, "lowestPeriod")).isEqualTo(period);
        assertThat(field(byService(services, service), "lowestOn")).isEqualTo(on);
    }

    /** The service as customers see it on the salon's page. */
    private Map<?, ?> service(UUID customer, UUID service) {
        return ((List<?>) get("/salons/" + salon + "/services", customer).body()).stream().map(x -> (Map<?, ?>) x)
                .filter(x -> service.toString().equals(x.get("id"))).findFirst().orElseThrow();
    }

    private Object slots(UUID customer, String date, UUID... services) {
        StringBuilder path = new StringBuilder("/salons/" + salon + "/availability?date=" + date);
        for (UUID s : services) {
            path.append("&services=").append(s);
        }
        Reply r = get(path.toString(), customer);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private Object firstStart(UUID customer, String date, UUID... services) {
        return ((List<?>) field(slots(customer, date, services), "starts")).get(0);
    }

    private static Object start(Object slots, String time) {
        return ((List<?>) field(slots, "starts")).stream().filter(s -> time.equals(field(s, "time"))).findFirst()
                .orElseThrow();
    }

    private Map<?, ?> card() {
        Reply list = get("/salons?lat=17.465&lng=78.364", person());
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        return (Map<?, ?>) ((List<?>) list.body()).get(0);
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
