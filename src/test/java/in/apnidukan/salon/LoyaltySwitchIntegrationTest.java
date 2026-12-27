package in.apnidukan.salon;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.notifications.service.NotificationSendJob;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.LoyaltyEndsJob;
import in.apnidukan.salon.service.LoyaltyJob;
import in.apnidukan.salon.service.SalonSetups;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Loyalty switched off and on by its owner (README "Loyalty off and on"; scenarios 68): the 30 days and their last day, visits
 * that stand still, plan changes meanwhile, bookings made with a reward, and the one message to customers who hold one.
 *
 * "Now" is Thursday 17 Dec 2026, 12:00 in India: switched off then, a reward is good until 16 January, all day.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, LoyaltySwitchIntegrationTest.Clocked.class})
class LoyaltySwitchIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String PHONE = "9848012345";
    static final String OTHER = "9848012346";
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    static final String LAST_DAY = "2027-01-16";
    static final Map<String, Object> REWARD = Map.of("percent", 50);
    static final Map<String, Object> ENDING = Map.of("percent", 50, "lastDay", LAST_DAY);

    @TestConfiguration
    static class Clocked {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        // Payments set up: only then is an unpaid salon hidden. Nothing here asks Razorpay
        registry.add("app.razorpay.key-id", () -> "rzp_test_abc");
        registry.add("app.razorpay.key-secret", () -> "not-a-real-secret");
        registry.add("app.razorpay.plan-id-start", () -> "plan_s");
        registry.add("app.razorpay.plan-id-grow", () -> "plan_g");
        registry.add("app.razorpay.plan-id-pro", () -> "plan_p");
        registry.add("app.razorpay.webhook-secret", () -> "not-a-real-secret-either");
        registry.add("app.razorpay.endpoint", () -> "http://127.0.0.1:1");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired AutoEndJob autoEnd;
    @Autowired LoyaltyJob loyaltyJob;
    @Autowired LoyaltyEndsJob endsJob;
    @Autowired NotificationSendJob sendJob;
    @Autowired LoyaltyStore loyaltyStore;
    @Autowired ShopDirectory shops;
    @Autowired SalonSetups setups;
    @Autowired in.apnidukan.salon.service.SalonFeatures features;
    @Autowired in.apnidukan.salon.service.BookingPauses pauses;
    @Autowired Notifications notifications;
    @Autowired JobLeases leases;
    @Autowired LongStatements statements;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID beard;
    UUID ravi;
    UUID imran;
    int phones;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl(base()).build();
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        phones = 0;
        owner = person("Owner");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        plan("PRO");
        haircut = id(post("/salon/services", service("Haircut", 30, 15000), owner));
        beard = id(post("/salon/services", service("Beard", 15, 8000), owner));
        Reply hours = put("/salon/hours", Map.of("days", week()), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        ravi = barber("Ravi");
        imran = barber("Imran");
        loyaltyJob.runOnce();   // the first round ever: visits count from here on
    }

    // ---------- off, and on again ----------

    @Test
    void offStandsStillAndOnGoesOn() {
        rewardOf("P" + PHONE);
        visits("P" + OTHER, 4);
        Map<String, Object> on = map(get("/salon/loyalty", owner).body());
        assertThat(on).containsEntry("available", true).containsEntry("off", false).containsEntry("lastDay", null)
                .containsEntry("lastDayIfOff", LAST_DAY);
        assertThat(map(post("/salon/walk-ins/prices", Map.of(), owner).body())).containsEntry("loyaltyCounts", true)
                .containsEntry("reward", null);

        Map<String, Object> off = off();
        assertThat(off).containsEntry("available", false).containsEntry("off", true).containsEntry("every", 6)
                .containsEntry("percent", 50).containsEntry("lastDay", LAST_DAY).containsEntry("lastDayIfOff", null)
                .containsEntry("rewards", List.of());
        // The counter: no count, but the reward and its day; without a number: visits don't count now
        assertThat(number(PHONE)).containsEntry("available", false).containsEntry("reward", ENDING);
        assertThat(number(OTHER)).containsEntry("available", false).containsEntry("count", null)
                .containsEntry("reward", null);
        Map<String, Object> prices = map(post("/salon/walk-ins/prices", Map.of(), owner).body());
        assertThat(prices).containsEntry("loyaltyCounts", false).containsEntry("reward", null);
        assertThat(list(prices.get("prices"))).isEqualTo(list(get("/salon/walk-ins/prices", owner).body())).hasSize(2);
        assertThat(map(post("/salon/walk-ins/prices", Map.of("phone", PHONE), owner).body()))
                .containsEntry("loyaltyCounts", false).containsEntry("reward", REWARD);

        // A visit while it is off never counts; a second tap the next day doesn't start new 30 days
        CLOCK.set(NOW.plus(Duration.ofDays(1)));
        done(OTHER);
        assertThat(off()).containsEntry("lastDay", LAST_DAY);
        // On again within the 30 days: the reward is normal again, the 4 visits go on, without a false "counted since"
        CLOCK.set(NOW.plus(Duration.ofDays(20)));
        assertThat(on(null, null)).containsEntry("available", true).containsEntry("off", false)
                .containsEntry("lastDay", null);
        assertThat(number(PHONE)).containsEntry("reward", REWARD);
        assertThat(number(OTHER)).containsEntry("count", 4).containsEntry("countedSince", null)
                .containsEntry("reward", null);
        assertThat(on(null, null)).as("on when it is on").containsEntry("available", true);
        done(OTHER);
        assertThat(number(OTHER)).as("the 5th").containsEntry("reward", REWARD);
    }

    @Test
    void theRewardIsGoodAllOfTheLastDayAndGoneAfterItAlsoWhenItIsOnAgain() {
        rewardOf("P" + PHONE);
        rewardOf("P" + OTHER);
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID asha = person("Asha");
        visits("U" + asha, 4);
        off();
        CLOCK.set(india("2027-01-16T23:59"));
        assertThat(map(times(venu, "2027-01-18")).get("reward")).isEqualTo(ENDING);
        assertThat(pricedAs(walkIn(PHONE, ravi))).isEqualTo("LOYALTY");
        CLOCK.set(india("2027-01-17T00:00"));
        assertThat(pricedAs(walkIn(OTHER, imran))).isEqualTo("LIST");
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("off", true).containsEntry("lastDay", null);
        assertThat(times(venu, "2027-01-18")).containsEntry("reward", null);
        assertThat(map(book(venu, india("2027-01-18T11:00"), null).body())).containsEntry("totalPricePaise", 15000);
        // On again: ended rewards don't come back, nor the visits that earned them; the others' visits go on
        assertThat(on(8, 30)).containsEntry("every", 8).containsEntry("percent", 30);
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE status = 'EARNED'")).isZero();
        assertThat(number(OTHER)).containsEntry("count", 0).containsEntry("reward", null);
        assertThat(map(times(asha, "2027-01-18").get("loyalty"))).containsEntry("count", 4).containsEntry("every", 8)
                .containsEntry("countedSince", null);
    }

    @Test
    void aVisitDoneBeforeTheTapCountsAndOneDoneWhileOffNeverDoesWheneverTheyAreRead() {
        walkIn(PHONE, ravi);   // 12:00 to 12:30
        CLOCK.set(NOW.plus(Duration.ofMinutes(31)));
        off();                 // 12:31: over, but not noted as done yet
        walkIn(OTHER, imran);  // 12:31 to 13:01
        CLOCK.set(NOW.plus(Duration.ofMinutes(62)));
        on(null, null);        // 13:02
        autoEnd.runOnce();
        CLOCK.set(NOW.plus(Duration.ofMinutes(65)));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits WHERE who = 'P" + PHONE + "'")).isEqualTo(1);
        assertThat(count("loyalty_visits WHERE who = 'P" + OTHER + "'")).isZero();
    }

    @Test
    void onlyTheOwnerSwitchesItAndWrongInputIsRefused() {
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(put("/salon/loyalty/switch", Map.of("on", false), helper).code()).isEqualTo("OWNER_ONLY");
        assertThat(map(map(put("/salon/loyalty/switch", Map.of(), owner).body()).get("details"))).containsOnlyKeys("on");
        assertThat(map(map(put("/salon/loyalty/switch", Map.of("on", true, "every", 6), owner).body()).get("details")))
                .containsOnlyKeys("percent");
        assertThat(put("/salon/loyalty/switch", Map.of("on", false, "every", 6, "percent", 50), owner).code())
                .isEqualTo("VALIDATION_FAILED");
        off();
        assertThat(map(get("/salon/loyalty", helper).body())).containsEntry("off", true)
                .containsEntry("lastDay", LAST_DAY);
        // New numbers from a screen left open: refused, never on again by them
        visits("P" + PHONE, 4);
        Reply numbers = put("/salon/loyalty", Map.of("every", 4, "percent", 80), owner);
        assertThat(numbers.status()).isEqualTo(409);
        assertThat(numbers.code()).isEqualTo("LOYALTY_OFF");
        assertThat(count("loyalty_rewards")).isZero();
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("off", true).containsEntry("every", 6);
        plan("GROW");
        assertThat(put("/salon/loyalty/switch", Map.of("on", true), owner).code()).isEqualTo("PLAN_FEATURE");
    }

    @Test
    void offStaysOffThroughEveryPlanChangeAndTheThirtyDaysDontStartAgain() {
        rewardOf("P" + PHONE);
        off();
        CLOCK.set(NOW.plus(Duration.ofDays(10)));
        plan("GROW");
        assertThat(loyaltyJob.checkPlans()).as("it had ended before Pro did").isZero();
        assertThat(number(PHONE)).containsEntry("reward", ENDING);
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("off", false).containsEntry("available", false)
                .containsEntry("lastDay", LAST_DAY).containsEntry("rewards", null);
        CLOCK.set(NOW.plus(Duration.ofDays(20)));
        plan("PRO");
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("off", true).containsEntry("lastDay", LAST_DAY);
        done(OTHER);
        assertThat(count("loyalty_visits WHERE who = 'P" + OTHER + "'")).isZero();
        // An older server for a moment (a rollback) takes it for a salon back on Pro: put right by the hourly check
        jdbc.update("UPDATE loyalty_settings SET pro_from = ?, pro_until = NULL", Timestamp.from(CLOCK.instant()));
        loyaltyJob.checkPlans();
        assertThat(count("loyalty_settings WHERE pro_until IS NOT NULL")).isEqualTo(1);
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("off", true).containsEntry("available", false);
    }

    @Test
    void offFromTheFirstDayAndTheCustomersPageAndRewardsGivenStayReadable() {
        assertThat(off()).as("before any visit").containsEntry("off", true).containsEntry("lastDay", LAST_DAY);
        done(PHONE);
        assertThat(count("loyalty_visits")).isZero();
        String customer = (String) map(list(map(get("/salon/customers", owner).body()).get("items")).get(0)).get("id");
        Reply page = get("/salon/customers/" + customer + "/loyalty", owner);
        assertThat(page.status()).as(page.text()).isEqualTo(200);
        assertThat(map(page.body())).containsEntry("off", true).containsEntry("count", null).containsEntry("every", null)
                .containsEntry("given", 0).containsEntry("reward", null);
        rewardOf("P" + OTHER);
        walkIn(OTHER, ravi);
        finish();
        assertThat(list(map(get("/salon/loyalty", owner).body()).get("rewards"))).hasSize(1);
        assertThat(get("/salon/loyalty/rewards", owner).text()).contains("\"percent\":50");
    }

    // ---------- what the customer reads ----------

    @Test
    void theCustomerReadsTheLastDayAndThatItEnded() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID asha = person("Asha");
        visits("U" + asha, 3);
        UUID kiran = person("Kiran");
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", REWARD);
        assertThat(times(asha, "2026-12-18")).containsEntry("loyaltyEnded", null);
        off();
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", ENDING);
        assertThat(times(venu, "2026-12-18")).containsEntry("reward", ENDING).containsEntry("loyalty", null)
                .containsEntry("loyaltyEnded", null);
        Map<String, Object> visitsOnly = new HashMap<>();
        visitsOnly.put("rewardPercent", null);
        visitsOnly.put("rewardLastDay", null);
        assertThat(times(asha, "2026-12-18")).containsEntry("loyalty", null).containsEntry("loyaltyEnded", visitsOnly);
        assertThat(times(kiran, "2026-12-18")).as("nothing to miss").containsEntry("loyaltyEnded", null);
        CLOCK.set(india("2027-03-17T12:00"));
        assertThat(times(venu, "2027-03-18")).containsEntry("reward", null)
                .containsEntry("loyaltyEnded", Map.of("rewardPercent", 50, "rewardLastDay", LAST_DAY));
        assertThat(times(asha, "2027-03-18")).containsEntry("loyaltyEnded", visitsOnly);
        CLOCK.set(india("2027-03-18T12:00"));   // 90 days are over
        assertThat(times(venu, "2027-03-19")).containsEntry("loyaltyEnded", null);
        assertThat(times(asha, "2027-03-19")).containsEntry("loyaltyEnded", null);
    }

    @Test
    void aBookingMadeWithTheRewardKeepsItsPriceAndOnlyTheSalonsCancelGivesThirtyMoreDays() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID asha = person("Asha");
        rewardOf("U" + asha);
        off();
        CLOCK.set(india("2027-01-15T10:00"));
        Reply booked = book(venu, india("2027-01-20T11:00"), 7_500L);
        assertThat(map(booked.body())).containsEntry("totalPricePaise", 7500).containsEntry("rewardLastDay", LAST_DAY);
        // Cancelled within the 30 days: it comes back, with the same last day
        assertThat(post("/bookings/" + id(booked) + "/cancel", null, venu).status()).isEqualTo(200);
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", ENDING);
        booked = book(venu, india("2027-01-20T11:00"), 7_500L);
        Reply ashas = book(asha, india("2027-01-20T15:00"), 7_500L);
        // After its last day: her own cancel ends it...
        CLOCK.set(india("2027-01-18T10:00"));
        assertThat(map(get("/bookings/" + id(ashas), asha).body())).containsEntry("totalPricePaise", 7500);
        assertThat(post("/bookings/" + id(ashas) + "/cancel", null, asha).status()).isEqualTo(200);
        assertThat(map(get("/salons/" + salon, asha).body())).containsEntry("myReward", null);
        // ...the salon's gives her 30 more days
        Reply cancelled = post("/salon/appointments/" + id(booked) + "/cancel", Map.of("reason", "Closed"), owner);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(200);
        Map<String, Object> again = Map.of("percent", 50, "lastDay", "2027-02-17");
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", again);
        // Also when loyalty is on again: the job leaves it until its own last day
        on(null, null);
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards")).as("only hers").isEqualTo(1);
        assertThat(times(venu, "2027-01-19")).containsEntry("reward", again);
        CLOCK.set(india("2027-02-17T12:00"));
        booked = book(venu, india("2027-02-19T11:00"), 7_500L);
        assertThat(map(booked.body())).containsEntry("totalPricePaise", 7500).containsEntry("rewardLastDay", "2027-02-17");
        CLOCK.set(india("2027-02-18T10:00"));
        assertThat(post("/bookings/" + id(booked) + "/cancel", null, venu).status()).isEqualTo(200);
        assertThat(count("loyalty_rewards")).isZero();
        assertThat(count("loyalty_visits WHERE who = 'U" + venu + "'")).isZero();
    }

    @Test
    void aPhoneBookingTakenOffOrMovedKeepsTheRewardAsAnOnlineOneDoes() {
        rewardOf("P" + PHONE);
        rewardOf("P" + OTHER);
        off();
        CLOCK.set(india("2027-01-15T10:00"));
        Reply suresh = byPhone(PHONE, ravi, "2027-01-20T11:00");
        Reply other = byPhone(OTHER, imran, "2027-01-20T11:00");
        // Two days after the reward's last day he phones to come on another day: taken off, written down again, the same price
        CLOCK.set(india("2027-01-18T10:00"));
        assertThat(post("/salon/appointments/" + id(suresh) + "/cancel", Map.of("reason", "Taken off"), owner).status()).isEqualTo(200);
        assertThat(number(PHONE)).containsEntry("reward", Map.of("percent", 50, "lastDay", "2027-02-17"));
        byPhone(PHONE, ravi, "2027-01-21T11:00");
        // Who doesn't come has lost it, as online
        CLOCK.set(india("2027-01-20T11:11"));
        autoEnd.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String.class, id(other))).isEqualTo("NO_SHOW");
        assertThat(number(OTHER)).containsEntry("reward", null);
    }

    /** Priced with the reward: Rs 150 becomes Rs 75. */
    private Reply byPhone(String phone, UUID with, String at) {
        Reply r = call(HttpMethod.POST, "/salon/walk-ins", Map.of("serviceIds", List.of(haircut), "staffId", with.toString(), "startAt",
                india(at).toString(), "byPhone", true, "name", "Suresh", "phone", phone, "expectedPricePaise", 7_500), owner, UUID.randomUUID());
        assertThat(pricedAs(r)).isEqualTo("LOYALTY");
        return r;
    }

    // ---------- the message ----------

    @Test
    void whoHoldsARewardIsToldOnceAtTenTheNextMorning() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID stopped = person("Stopped");
        rewardOf("U" + stopped);
        jdbc.update("INSERT INTO salon_offer_mutes (user_id, shop_id, created_at, stopped_at, offers_stopped) "
                + "VALUES (?, ?, now(), now(), false)", stopped, salon);
        UUID booked = person("Booked");
        rewardOf("U" + booked);
        UUID visits = person("Visits");
        visits("U" + visits, 3);
        rewardOf("P" + PHONE);
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", booked);
        Reply hers = book(booked, india("2026-12-20T11:00"), 7_500L);
        off();
        CLOCK.set(india("2026-12-17T19:00"));
        assertThat(endsJob.runOnce()).as("not the same day").isZero();
        CLOCK.set(india("2026-12-18T09:59"));
        assertThat(endsJob.runOnce()).isZero();
        CLOCK.set(india("2026-12-18T10:00"));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(endsJob.runOnce()).as("once").isZero();
        assertThat(jdbc.queryForMap("SELECT user_id, channel, title, body, url FROM notification_jobs WHERE type = ?",
                LoyaltyEndsJob.TYPE)).containsEntry("user_id", venu).containsEntry("channel", "PUSH")
                .containsEntry("title", "Your 50% off ends on 16 January")
                .containsEntry("body", "Loyalty at Sharma Hair has ended. Your reward is still good: book in the app by "
                        + "16 January.").containsEntry("url", "/salons/" + salon);
        assertThat(get("/me/notifications?app=CUSTOMER", venu).text()).contains("Your 50% off ends on 16 January");
        // Her booking is cancelled: the reward is back with a last day, and she hears of it, in her language
        assertThat(post("/bookings/" + id(hers) + "/cancel", null, booked).status()).isEqualTo(200);
        CLOCK.set(india("2026-12-18T21:00"));
        assertThat(endsJob.runOnce()).as("not in the evening").isZero();
        CLOCK.set(india("2026-12-19T10:00"));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT title FROM notification_jobs WHERE type = ? AND user_id = ?", String.class,
                LoyaltyEndsJob.TYPE, booked)).contains("50%").contains("16 जनवरी");
        // On again and off again (twice that evening): a new last day. The screens have it at once; the message waits until 7 days after
        // the last one, so that no owner's taps write to his customers every day
        CLOCK.set(india("2026-12-19T18:00"));
        on(null, null);
        off();
        on(null, null);
        off();
        CLOCK.set(india("2026-12-20T10:00"));
        assertThat(endsJob.runOnce()).as("told on the 18th and the 19th").isZero();
        assertThat(get("/salons/" + salon, venu).text()).contains("\"lastDay\":\"2027-01-18\"");
        CLOCK.set(india("2026-12-25T10:00").plusSeconds(1));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        CLOCK.set(india("2026-12-26T10:00").plusSeconds(1));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(endsJob.runOnce()).isZero();
        CLOCK.set(india("2027-01-04T10:00"));
        assertThat(endsJob.runOnce()).as("once for that end").isZero();
        assertThat(jdbc.queryForList("SELECT title FROM notification_jobs WHERE type = ? AND user_id = ? ORDER BY created_at", String.class,
                LoyaltyEndsJob.TYPE, venu)).containsExactly("Your 50% off ends on 16 January", "Your 50% off ends on 18 January");
    }

    @Test
    void endedAgainMonthsLaterWhoStillHoldsARewardIsToldItsNewLastDay() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        off();
        CLOCK.set(india("2026-12-18T10:00"));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        CLOCK.set(india("2026-12-24T10:00"));
        on(null, null);
        assertThat(endsJob.runOnce()).isZero();
        CLOCK.set(india("2027-06-10T12:00"));
        assertThat(off()).containsEntry("lastDay", "2027-07-10");
        CLOCK.set(india("2027-06-11T10:00"));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT title FROM notification_jobs WHERE type = ? ORDER BY created_at DESC LIMIT 1", String.class,
                LoyaltyEndsJob.TYPE)).isEqualTo("Your 50% off ends on 10 July");
        // A day of its own, given by the salon's cancel, isn't changed by another end: she isn't told again
        jdbc.update("UPDATE loyalty_rewards SET good_until = ?", Timestamp.from(india("2027-08-01T00:00")));
        on(null, null);
        CLOCK.set(india("2027-06-20T12:00"));
        off();
        CLOCK.set(india("2027-06-21T10:00"));
        assertThat(endsJob.runOnce()).isZero();
    }

    @Test
    void nothingGoesWhenItIsOnAgainOrTheRewardWasUsedByThenAndItWaitsWhileNobodyCanBook() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID asha = person("Asha");
        rewardOf("U" + asha);
        off();
        CLOCK.set(india("2026-12-18T10:00"));
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(endsJob.runOnce()).as("customers can't see the salon").isZero();
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        assertThat(endsJob.runOnce()).isEqualTo(2);
        // Queued, not gone yet: she books with it, then he switches it on
        assertThat(book(asha, india("2026-12-19T11:00"), 7_500L).status()).isBetween(200, 201);
        sendJob.runOnce();
        assertThat(message(asha)).isEqualTo("CANCELLED");
        assertThat(message(venu)).isNotEqualTo("CANCELLED");
        UUID late = person("Late");
        rewardOf("U" + late);
        assertThat(endsJob.runOnce()).isEqualTo(1);
        on(null, null);
        sendJob.runOnce();
        assertThat(message(late)).isEqualTo("CANCELLED");
        UUID never = person("Never");
        rewardOf("U" + never);
        assertThat(endsJob.runOnce()).as("on: nobody is told").isZero();
    }

    @Test
    void whenProEndsTheyAreToldTheSame() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        plan("GROW");
        assertThat(loyaltyJob.checkPlans()).isEqualTo(1);
        CLOCK.set(india("2026-12-18T10:00"));
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", ENDING);
    }

    @Test
    void manySalonsEndingOnOneDayNeverQueueMoreThanTheRoundsShare() {
        for (int i = 0; i < 5; i++) {
            rewardOf("U" + person("Customer " + i));
        }
        off();
        CLOCK.set(india("2026-12-18T10:00"));
        LoyaltyEndsJob small = new LoyaltyEndsJob(loyaltyStore, shops, setups, features, pauses, notifications, leases, statements,
                CLOCK, 3,
                false);
        assertThat(small.runOnce()).isEqualTo(3);
        assertThat(small.runOnce()).as("those three wait still").isZero();
        jdbc.update("UPDATE notification_jobs SET status = 'SENT', finished_at = now() WHERE type = ?", LoyaltyEndsJob.TYPE);
        assertThat(small.runOnce()).isEqualTo(2);
        assertThat(small.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = '" + LoyaltyEndsJob.TYPE + "'")).isEqualTo(5);
    }

    // ---------- never a day on which they couldn't use it (Pooja, 27 Dec) ----------

    @Test
    void afterAnUnpaidTrialTheMessageWaitsForAPaymentAndNoneGoesWhenItIsForProOrNeverComes() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        trialEnds(NOW);
        CLOCK.set(NOW.plus(Duration.ofMinutes(5)));
        assertThat(loyaltyJob.checkPlans()).isEqualTo(1);
        CLOCK.set(india("2026-12-18T10:00"));
        assertThat(endsJob.runOnce()).as("nobody knows whether he pays").isZero();
        assertThat(map(get("/salons/" + salon, venu).body())).as("she can really book in these 3 days").containsEntry("myReward", ENDING);
        // AutoPay approved, its first charge on its way: not a payment yet
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = 'sub_X', razorpay_status = 'AUTHENTICATED', plan = 'GROW', "
                + "subscription_made_at = ?", Timestamp.from(CLOCK.instant()));
        assertThat(endsJob.runOnce()).isZero();
        // It pays for Pro: loyalty is on again, also before the hourly check has noted it
        paid("PRO");
        assertThat(endsJob.runOnce()).isZero();
        // For Grow instead: now it is true
        paid("GROW");
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT title FROM notification_jobs WHERE type = ?", String.class, LoyaltyEndsJob.TYPE))
                .isEqualTo("Your 50% off ends on 16 January");
    }

    @Test
    void aSalonThatNeverPaysIsHiddenAndNeitherAMessageNorItsPagePromisesTheReward() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID asha = person("Asha");
        rewardOf("U" + asha);
        String hers = id(book(asha, india("2026-12-23T11:00"), 7_500L)).toString();
        trialEnds(NOW);
        CLOCK.set(NOW.plus(Duration.ofMinutes(5)));
        loyaltyJob.checkPlans();
        assertThat(map(get("/bookings/" + hers, asha).body())).containsEntry("rewardLastDay", LAST_DAY);
        CLOCK.set(india("2026-12-21T10:00"));   // hidden since midnight
        assertThat(endsJob.runOnce()).isZero();
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("notTakingBookings", true).containsEntry("myReward", null);
        assertThat(map(get("/bookings/" + hers, asha).body())).as("cancelling wouldn't give her one she can use")
                .containsEntry("rewardLastDay", null).containsEntry("totalPricePaise", 7500);
        // Paid after all, in time: shown and told again
        paid("START");
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", ENDING);
        assertThat(map(get("/bookings/" + hers, asha).body())).containsEntry("rewardLastDay", LAST_DAY);
        assertThat(endsJob.runOnce()).isEqualTo(1);
    }

    @Test
    void switchedOffInTheTrialTheyAreToldAtOnceWhenTenDaysAreLeftToBookThere() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        off();
        CLOCK.set(india("2026-12-18T10:00"));
        trialEnds(india("2026-12-24T09:00"));   // hidden from the 28th, 9 days and some hours away, unless he pays
        assertThat(endsJob.runOnce()).isZero();
        trialEnds(india("2026-12-25T09:00"));   // from the 29th: more than 10 days, though before the reward's last day, 16 January
        assertThat(endsJob.runOnce()).isEqualTo(1);
    }

    @Test
    void whoseOwnBookingIsPausedBeyondTheLastDayIsNeitherToldNorShownTheReward() {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        UUID asha = person("Asha");
        rewardOf("U" + asha);
        off();
        CLOCK.set(india("2026-12-20T10:00"));
        missedThree(venu, india("2026-12-19T10:00"));   // paused until 18 January
        missedThree(asha, india("2026-12-16T10:00"));   // until 15 January: a day is left
        assertThat(endsJob.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT user_id FROM notification_jobs WHERE type = ?", UUID.class, LoyaltyEndsJob.TYPE)).isEqualTo(asha);
        assertThat(endsJob.runOnce()).as("and not asked about again every minute").isZero();
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", null);
        assertThat(times(venu, "2026-12-21")).containsEntry("reward", null).containsEntry("loyaltyEnded", null);
        assertThat(map(get("/salons/" + salon, asha).body())).containsEntry("myReward", ENDING);
        assertThat(times(asha, "2026-12-21")).containsEntry("reward", ENDING);
        // Loyalty is on: it waits for her, whatever her pause
        on(null, null);
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", REWARD);
    }

    // ---------- many at once ----------

    @Test
    void tapsOnTwoPhonesAtOnceAreOneChange() throws Exception {
        List<Reply> replies = together(List.of(() -> put("/salon/loyalty/switch", Map.of("on", false), owner),
                () -> put("/salon/loyalty/switch", Map.of("on", false), owner),
                () -> put("/salon/loyalty/switch", Map.of("on", false), owner)));
        assertThat(replies).allSatisfy(r -> {
            assertThat(r.status()).as(r.text()).isEqualTo(200);
            assertThat(map(r.body())).containsEntry("off", true).containsEntry("lastDay", LAST_DAY);
        });
        // One off, one on, one new rule: whatever came last, every part of it fits together
        for (int i = 0; i < 5; i++) {
            replies = together(List.of(() -> put("/salon/loyalty/switch", Map.of("on", false), owner),
                    () -> put("/salon/loyalty/switch", Map.of("on", true), owner),
                    () -> put("/salon/loyalty", Map.of("every", 8, "percent", 40), owner)));
            assertThat(replies).allSatisfy(r -> assertThat(r.status() == 200 || "LOYALTY_OFF".equals(r.code()))
                    .as(r.text()).isTrue());
            boolean off = (boolean) map(get("/salon/loyalty", owner).body()).get("off");
            assertThat(count("loyalty_settings WHERE (off_until IS NULL) = (pro_until IS NOT NULL) AND off_from IS NOT NULL"))
                    .isEqualTo(1);
            assertThat(count("loyalty_settings WHERE pro_until IS NOT NULL")).isEqualTo(off ? 1 : 0);
        }
    }

    @Test
    void bookingsWalkInsAndTheJobAtTheMomentOfTheSwitch() throws Exception {
        UUID venu = person("Venu");
        rewardOf("U" + venu);
        rewardOf("P" + PHONE);
        visits("P" + OTHER, 4);
        List<Reply> replies = together(List.of(() -> put("/salon/loyalty/switch", Map.of("on", false), owner),
                () -> book(venu, india("2026-12-18T11:00"), 7_500L),
                () -> walkIn(PHONE, ravi), () -> walkIn(OTHER, imran), () -> {
                    loyaltyJob.runOnce();
                    return get("/salon/loyalty", owner);
                }));
        assertThat(replies).allSatisfy(r -> assertThat(r.status()).as(r.text()).isBetween(200, 201));
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).as("the reward counts before and after").isEqualTo(2);
        assertThat(map(get("/salon/loyalty", owner).body())).as("no booking switches it on again").containsEntry("off", true)
                .containsEntry("lastDay", LAST_DAY);
        assertThat(count("loyalty_visits WHERE who = 'P" + OTHER + "'")).isEqualTo(4);
    }

    // ---------- helpers ----------

    /** The salon's free trial ends then, and nothing was paid. */
    private void trialEnds(Instant at) {
        Timestamp hidden = Timestamp.from(in.apnidukan.shops.repo.SubscriptionStore.bookableAfter(at));
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) VALUES (?, ?, ?, now(), "
                + "now()) ON CONFLICT (shop_id) DO UPDATE SET trial_ends_at = EXCLUDED.trial_ends_at, bookable_until = "
                + "EXCLUDED.bookable_until", salon, Timestamp.from(at), hidden);
    }

    /** A month from now is paid. */
    private void paid(String plan) {
        Instant until = CLOCK.instant().plus(Duration.ofDays(30));
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, paid_plan = ?, plan = ?, razorpay_status = 'ACTIVE', bookable_until = ?",
                Timestamp.from(until), plan, plan, Timestamp.from(in.apnidukan.shops.repo.SubscriptionStore.bookableAfter(until)));
    }

    /** Three missed bookings, the last one then. */
    private void missedThree(UUID who, Instant last) {
        for (int i = 0; i < 3; i++) {
            UUID a = UUID.randomUUID();
            Instant at = last.minus(Duration.ofDays(i)).plus(Duration.ofMinutes(31L * (++phones % 9)));
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, ends_at, status, "
                    + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'NO_SHOW', ?, now(), now())", a, salon,
                    ravi, who, "SBM" + phones, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), who);
            jdbc.update("INSERT INTO customer_strikes (id, customer_id, appointment_id, kind, struck_at) VALUES (?, ?, ?, 'NO_SHOW', ?)",
                    UUID.randomUUID(), who, a, Timestamp.from(last.minus(Duration.ofDays(i))));
        }
    }

    private Map<String, Object> off() {
        Reply r = put("/salon/loyalty/switch", Map.of("on", false), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return map(r.body());
    }

    private Map<String, Object> on(Integer every, Integer percent) {
        Reply r = put("/salon/loyalty/switch", every == null ? Map.of("on", true)
                : Map.of("on", true, "every", every, "percent", percent), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return map(r.body());
    }

    /** {@code n} visits counted for this customer ('P' + number or 'U' + id), the last one 5 days before NOW. */
    private void visits(String who, int n) {
        jdbc.update("INSERT INTO loyalty_settings (shop_id, pro_from, updated_at) VALUES (?, ?, now()) "
                + "ON CONFLICT (shop_id) DO NOTHING", salon, Timestamp.from(NOW.minus(Duration.ofDays(60))));
        for (int i = 0; i < n; i++) {
            Instant at = NOW.minus(Duration.ofDays(5 + i));
            jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at) VALUES (?, ?, ?, ?, ?)",
                    UUID.randomUUID(), salon, who, LocalDateTime.ofInstant(at, INDIA).toLocalDate(), Timestamp.from(at));
        }
    }

    /** An earned 50% reward of this customer, with the five visits that earned it. */
    private void rewardOf(String who) {
        visits(who, 5);
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) VALUES (?, ?, ?, 50, "
                + "'EARNED', ?)", UUID.randomUUID(), salon, who, Timestamp.from(NOW.minus(Duration.ofDays(4))));
    }

    private Map<String, Object> times(UUID who, String date) {
        Reply r = get("/salons/" + salon + "/availability?services=" + haircut + "&date=" + date, who);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(list(map(r.body()).get("starts"))).isNotEmpty();
        return map(r.body());
    }

    private Reply walkIn(String phone, UUID barber) {
        return call(HttpMethod.POST, "/salon/walk-ins", Map.of("serviceIds", List.of(haircut), "staffId", barber.toString(),
                "phone", phone, "name", "Venu"), owner, UUID.randomUUID());
    }

    private static Object pricedAs(Reply walkIn) {
        assertThat(walkIn.status()).as(walkIn.text()).isBetween(200, 201);
        return map(list(map(walkIn.body()).get("services")).get(0)).get("pricedAs");
    }

    /** A walk-in with the number now, done and read by LoyaltyJob. */
    private void done(String phone) {
        pricedAs(walkIn(phone, ravi));
        finish();
    }

    private void finish() {
        Instant at = CLOCK.instant();
        CLOCK.set(at.plus(Duration.ofMinutes(61)));
        autoEnd.runOnce();
        CLOCK.set(at.plus(Duration.ofMinutes(63)));
        loyaltyJob.runOnce();
    }

    private String message(UUID who) {
        return jdbc.queryForObject("SELECT status FROM notification_jobs WHERE type = ? AND user_id = ?", String.class,
                LoyaltyEndsJob.TYPE, who);
    }

    /** All of them started at the same moment. */
    private static List<Reply> together(List<Callable<Reply>> calls) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(calls.size());
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Reply>> running = new ArrayList<>();
            for (Callable<Reply> c : calls) {
                running.add(threads.submit(() -> {
                    go.await();
                    return c.call();
                }));
            }
            go.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> f : running) {
                replies.add(f.get());
            }
            return replies;
        } finally {
            threads.shutdownNow();
        }
    }

    private Reply book(UUID who, Instant start, Long expected) {
        Map<String, Object> body = new HashMap<>();
        body.put("salonId", salon.toString());
        body.put("serviceIds", List.of(haircut));
        body.put("startAt", start.toString());
        if (expected != null) {
            body.put("expectedPricePaise", expected);
        }
        return call(HttpMethod.POST, "/bookings", body, who, UUID.randomUUID());
    }

    private Map<String, Object> number(String phone) {
        Reply r = post("/salon/loyalty/number", Map.of("phone", phone), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return map(r.body());
    }

    private void plan(String plan) {
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now()) "
                + "ON CONFLICT (shop_id) DO UPDATE SET plan = EXCLUDED.plan", salon, plan);
    }

    private static Instant india(String localTime) {
        return LocalDateTime.parse(localTime).atZone(INDIA).toInstant();
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "93" + String.format("%08d", ++phones));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private UUID barber(String name) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", List.of(haircut, beard)),
                owner);
        List<Map<String, Object>> hours = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            hours.add(Map.of("weekday", day, "start", "08:00", "end", "22:00"));
        }
        Reply h = put("/salon/staff/" + id + "/hours", Map.of("version", map(s.body()).get("version"), "hours",
                hours), owner);
        assertThat(h.status()).as(h.text()).isEqualTo(200);
        return id;
    }

    private static List<Map<String, Object>> week() {
        List<Map<String, Object>> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(Map.of("weekday", d, "open", "08:00", "close", "22:00"));
        }
        return days;
    }

    private static Map<String, Object> service(String name, int minutes, long paise) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("durationMinutes", minutes);
        body.put("pricePaise", paise);
        body.put("returnAfterDays", 21);
        return body;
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
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path)).headers(h -> {
            h.setBearerAuth(token(who));
            if (key != null) {
                h.set("Idempotency-Key", key.toString());
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private String base() {
        return "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1";
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text);
    }

    private static List<Object> list(Object json) {
        return new ArrayList<>((List<?>) json);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    private static UUID id(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        return UUID.fromString((String) map(r.body()).get("id"));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private record Reply(int status, Object body, String text) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
