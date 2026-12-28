package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.LoyaltyJob;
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
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pro loyalty end to end (docs/grow-pro/api.md §4): real Postgres and Redis, the real sign-in tokens and a clock the
 * test moves. Visits are completed by the automatic end (AutoEndJob) and counted by LoyaltyJob, as on a server.
 *
 * "Now" is Thursday 17 Dec 2026, 12:00 in India. Sharma Hair's plan is a salon_plans row (no subscription here):
 * Pro unless a test changes it. Haircut ₹150 (21 days), Beard ₹80; barbers Ravi and Imran.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, LoyaltyIntegrationTest.Clocked.class})
class LoyaltyIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String PHONE = "9848012345";
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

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
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired AutoEndJob autoEnd;
    @Autowired LoyaltyJob loyaltyJob;
    @Autowired in.apnidukan.salon.repo.LoyaltyStore loyaltyStore;
    @Autowired in.apnidukan.salon.service.Loyalty loyalty;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired List<in.apnidukan.common.context.AccountDeletionListener> listeners;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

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

    // ---------- counting and the reward ----------

    @Test
    void everySixthVisitIsHalfOffCountedOnceADayFromTheDayTheSalonIsOnPro() {
        // On Grow until the 18th: a visit then never counts (F2), and the counter shows nothing
        plan("GROW");
        done(PHONE, india("2026-12-17T12:00"));
        assertThat(number(PHONE)).containsEntry("available", false).containsEntry("count", null)
                .containsEntry("reward", null);
        // Upgraded mid-month, on the 18th: visits count from then
        plan("PRO");
        done(PHONE, india("2026-12-18T10:00"));
        done(PHONE, india("2026-12-18T23:40"));   // the same India day (it ends after midnight): counts once
        assertThat(number(PHONE)).containsEntry("available", true).containsEntry("count", 1)
                .containsEntry("every", 6).containsEntry("percent", 50).containsEntry("reward", null);
        done(PHONE, india("2026-12-19T00:50"));   // just after midnight: the next India day
        done(PHONE, india("2026-12-20T10:00"));
        done(PHONE, india("2026-12-21T10:00"));
        assertThat(number(PHONE)).containsEntry("count", 4).containsEntry("reward", null);
        done(PHONE, india("2026-12-22T10:00"));   // the 5th: the 6th visit is the reward
        assertThat(number(PHONE)).containsEntry("count", 0).containsEntry("reward", Map.of("percent", 50));
        assertThat(count("loyalty_visits")).isEqualTo(5);

        // The 6th visit: ₹75 instead of ₹150, as a loyalty reward
        CLOCK.set(india("2026-12-23T10:00"));
        Reply sixth = walkIn(PHONE, ravi, List.of(haircut), null);
        assertThat(sixth.status()).as(sixth.text()).isBetween(200, 201);
        Map<String, Object> line = map(((List<?>) map(sixth.body()).get("services")).get(0));
        assertThat(line).containsEntry("pricePaise", 7500).containsEntry("listPricePaise", 15000)
                .containsEntry("pricedAs", "LOYALTY").containsEntry("loyaltyPercent", 50);
        assertThat(map(sixth.body())).containsEntry("loyaltyKept", false);
        assertThat(number(PHONE)).as("held by the visit in the chair").containsEntry("reward", null);
        finish(india("2026-12-23T10:00"));
        assertThat(count("loyalty_rewards WHERE status = 'USED' AND off_paise = 7500")).isEqualTo(1);
        assertThat(number(PHONE)).containsEntry("count", 0).containsEntry("reward", null);
        // Kavya: the salon side's countedSince, the India day of their last reward (later than the Pro start)
        String lastReward = java.time.LocalDate.ofInstant(jdbc.queryForObject("SELECT max(earned_at) FROM loyalty_rewards",
                Timestamp.class).toInstant(), java.time.ZoneId.of("Asia/Kolkata")).toString();
        assertThat(lastReward).isGreaterThanOrEqualTo("2026-12-18");
        assertThat(number(PHONE)).containsEntry("countedSince", lastReward);

        // The owner's check: who, how much, which day, which barber
        Map<String, Object> screen = map(get("/salon/loyalty", owner).body());
        assertThat(screen).containsEntry("available", true).containsEntry("every", 6).containsEntry("percent", 50)
                .containsEntry("rewardsNext", null);
        assertThat(Instant.parse((String) screen.get("proFrom"))).isEqualTo(india("2026-12-18T10:00"));   // the first walk-in seen on Pro
        assertThat(list(screen.get("rewards"))).singleElement().satisfies(r -> assertThat(map(r))
                .containsAllEntriesOf(Map.of("name", "Venu", "percent", 50, "offPaise", 7500, "day", "2026-12-23",
                        "barber", "Ravi")).containsKey("customerId"));
        // Kavya: the row opens the customer (as on Customers)
        String customerId = (String) map(list(screen.get("rewards")).get(0)).get("customerId");
        Reply customer = get("/salon/customers/" + customerId + "/loyalty", owner);
        assertThat(customer.status()).as(customer.text()).isEqualTo(200);
        assertThat(map(customer.body())).containsEntry("countsForLoyalty", true).containsEntry("given", 1)
                .containsEntry("countedSince", lastReward);
        // Later reads of the visit still say how it was priced
        Reply history = get("/salon/history?from=2026-12-23&to=2026-12-23", owner);
        assertThat(history.status()).as(history.text()).isEqualTo(200);
        assertThat(history.text()).contains("\"pricedAs\":\"LOYALTY\"").contains("\"loyaltyPercent\":50");
    }

    @Test
    void aRewardVisitCancelledOrMissedGivesTheRewardBack() {
        earnedReward(PHONE, 50);
        // A walk-in kept for later today, priced with the reward, then cancelled: the reward is back
        Reply kept = walkIn(PHONE, ravi, List.of(haircut), NOW.plus(Duration.ofHours(3)));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isEqualTo(1);
        Reply cancelled = post("/salon/appointments/" + id(kept) + "/cancel", Map.of("reason", "Not coming"), owner);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(200);
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE status = 'EARNED'")).isEqualTo(1);
        assertThat(number(PHONE)).containsEntry("reward", Map.of("percent", 50));

        // An app customer's booking, priced with their reward, then a no-show: the reward is back
        UUID venu = person("Venu");
        jdbc.update("UPDATE loyalty_rewards SET who = ? WHERE status = 'EARNED'", "U" + venu);
        Instant at = india("2026-12-18T11:00");
        Reply booked = call(HttpMethod.POST, "/bookings", Map.of("salonId", salon.toString(), "serviceIds",
                List.of(haircut), "startAt", at.toString()), venu, UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isBetween(200, 201);
        assertThat(map(booked.body())).containsEntry("totalPricePaise", 7500).containsEntry("totalListPricePaise", 15000)
                .containsEntry("loyaltyKept", false);
        assertThat(map(((List<?>) map(booked.body()).get("services")).get(0))).containsEntry("pricedAs", "LOYALTY")
                .containsEntry("loyaltyPercent", 50);
        // Read again later (the customer's booking, the salon's day): the reward's percent is still on the line
        Reply read = get("/bookings/" + id(booked), venu);
        assertThat(map(((List<?>) map(read.body()).get("services")).get(0))).containsEntry("pricedAs", "LOYALTY")
                .containsEntry("loyaltyPercent", 50);
        Reply day = get("/salon/day?date=2026-12-18", owner);
        assertThat(day.status()).as(day.text()).isEqualTo(200);
        assertThat(day.text()).contains("\"loyaltyPercent\":50");
        CLOCK.set(at.plus(Duration.ofMinutes(11)));
        autoEnd.runOnce();   // not started 10 minutes after its time: a no-show
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE status = 'EARNED' AND appointment_id IS NULL")).isEqualTo(1);
        // Booked again and cancelled by the customer: back again
        Instant later = india("2026-12-19T11:00");
        Reply again = call(HttpMethod.POST, "/bookings", Map.of("salonId", salon.toString(), "serviceIds",
                List.of(haircut), "startAt", later.toString()), venu, UUID.randomUUID());
        assertThat(again.status()).as(again.text()).isBetween(200, 201);
        assertThat(post("/bookings/" + id(again) + "/cancel", null, venu).status()).isEqualTo(200);
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE status = 'EARNED'")).isEqualTo(1);
        assertThat(count("loyalty_rewards WHERE status = 'USED'")).isZero();
    }

    /** The missed booking brings no visit; the walk-in one, for its number, not for her account (as any walk-in). */
    @Test
    void cameLateAndAddedAsAWalkInCountsOnceNeverTwice() {
        UUID venu = person("Venu");
        Instant at = india("2026-12-18T11:00");
        UUID booked = id(book(venu, at, null));
        CLOCK.set(at.plus(Duration.ofMinutes(12)));
        autoEnd.runOnce();
        Reply w = call(HttpMethod.POST, "/salon/walk-ins", Map.of("serviceIds", List.of(haircut), "staffId", ravi.toString(),
                "phone", PHONE, "lateBookingId", booked.toString()), owner, UUID.randomUUID());
        id(w);
        assertThat(map(w.body())).containsEntry("lateBookingId", booked.toString());
        finish(at.plus(Duration.ofMinutes(12)));
        assertThat(sinceLastReward("P" + PHONE)).isEqualTo(1);
        assertThat(sinceLastReward("U" + venu)).isZero();
        assertThat(count("loyalty_visits")).isEqualTo(1);
    }

    @Test
    void theCustomerAppsFreeTimesShowTheRewardsTotalAndHoldNothing() {
        UUID venu = person("Venu");
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-18";
        // No reward yet: none shown
        Reply none = get(times, venu);
        assertThat(none.status()).as(none.text()).isEqualTo(200);
        assertThat(map(none.body()).get("reward")).isNull();
        assertThat(map(list(map(none.body()).get("starts")).get(0)).get("rewardTotalPaise")).isNull();
        // Pooja's H2: the salon's rule, with this customer's count, for the app's own words. Before loyalty has run at
        // the salon (no settings row yet: its first booking or walk-in priced makes it) none is shown: one read only
        assertThat(count("loyalty_settings")).isZero();
        assertThat(map(none.body()).get("loyalty")).isNull();
        // Two visits counted for a customer (loyalty running: the settings row): the rule and their count of 2
        UUID kiran = person("Kiran");
        counted("9700000077", NOW.minus(Duration.ofDays(9)));
        counted("9700000077", NOW.minus(Duration.ofDays(4)));
        jdbc.update("UPDATE loyalty_visits SET who = ? WHERE who = 'P9700000077'", "U" + kiran);
        Map<String, Object> rule = jdbc.queryForMap("SELECT every_visit, percent FROM loyalty_settings WHERE shop_id = ?",
                salon);
        assertThat(map(map(get(times, kiran).body()).get("loyalty"))).isEqualTo(Map.of(
                "every", ((Number) rule.get("every_visit")).intValue(),
                "percent", ((Number) rule.get("percent")).intValue(), "count", 2,
                "countedSince", "2026-10-18"));   // Kavya: the salon's start on Pro (60 days ago), no reward yet
        assertThat(map(map(get(times, venu).body()).get("loyalty"))).containsEntry("count", 0);
        // Earned: 50% off the haircut at every start, nothing held or written by looking
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ? WHERE status = 'EARNED'", "U" + venu);
        int rewards = count("loyalty_rewards");
        Reply shown = get(times, venu);
        assertThat(shown.status()).as(shown.text()).isEqualTo(200);
        assertThat(map(shown.body())).containsEntry("reward", Map.of("percent", 50));
        // Kavya: counted since the reward (1 Dec), and on the salon's page before picking services
        assertThat(map(map(shown.body()).get("loyalty"))).containsEntry("countedSince", "2026-12-01");
        assertThat(map(get("/salons/" + salon, venu).body())).containsEntry("myReward", Map.of("percent", 50));
        assertThat(map(get("/salons/" + salon, kiran).body())).containsEntry("myReward", null);
        Map<String, Object> first = map(list(map(shown.body()).get("starts")).get(0));
        assertThat(first).containsEntry("pricePaise", 15000).containsEntry("rewardTotalPaise", 7500);
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isZero();
        assertThat(count("loyalty_rewards")).isEqualTo(rewards);
        // The booking costs what was shown
        Reply booked = call(HttpMethod.POST, "/bookings", Map.of("salonId", salon.toString(), "serviceIds",
                List.of(haircut), "startAt", first.get("startAt")), venu, UUID.randomUUID());
        assertThat(booked.status()).as(booked.text()).isBetween(200, 201);
        assertThat(map(booked.body())).containsEntry("totalPricePaise", 7500)
                .as("on Pro: no end set").containsEntry("rewardEnds", null);
        // Not on Pro (and never was): no reward shown
        plan("GROW");
        jdbc.update("DELETE FROM loyalty_settings");
        Map<String, Object> offPro = map(get(times, person("Asha")).body());
        assertThat(offPro.get("reward")).isNull();
        assertThat(offPro.get("loyalty")).as("loyalty isn't counting").isNull();
    }

    @Test
    void theOfferWinsWhenItIsLowerAndTheRewardIsKeptAndA100PercentRewardIsFree() {
        earnedReward(PHONE, 10);
        Reply offer = post("/salon/offers", Map.of("percentOff", 20, "serviceIds", List.of(), "startsOn",
                "2026-12-17", "endsOn", "2026-12-24"), owner);
        assertThat(offer.status()).as(offer.text()).isBetween(200, 201);
        // The offer: ₹120; the 10% reward: ₹135. The offer, and the reward stays for the next visit (W10)
        Reply visit = walkIn(PHONE, ravi, List.of(haircut), null);
        assertThat(visit.status()).as(visit.text()).isBetween(200, 201);
        assertThat(map(visit.body())).containsEntry("loyaltyKept", true);
        assertThat(map(((List<?>) map(visit.body()).get("services")).get(0))).containsEntry("pricePaise", 12000)
                .containsEntry("pricedAs", "OFFER").containsEntry("loyaltyPercent", null);
        finish(NOW);
        assertThat(count("loyalty_rewards WHERE status = 'EARNED' AND percent = 10")).isEqualTo(1);

        // A 100% reward: that visit is free; a total the screen showed without it is refused with the new one
        jdbc.update("UPDATE loyalty_rewards SET percent = 100");
        Instant next = NOW.plus(Duration.ofDays(1));
        CLOCK.set(next);
        Reply stale = walkIn(PHONE, ravi, List.of(haircut, beard), null, 12_000L + 6_400L);
        assertThat(stale.status()).as(stale.text()).isEqualTo(409);
        assertThat(stale.code()).isEqualTo("PRICE_CHANGED");
        assertThat(map(map(stale.body()).get("details"))).containsEntry("pricePaise", 0);
        Reply free = walkIn(PHONE, ravi, List.of(haircut, beard), null, 0L);
        assertThat(free.status()).as(free.text()).isBetween(200, 201);
        assertThat((List<?>) map(free.body()).get("services")).allSatisfy(l -> assertThat(map(l))
                .containsEntry("pricePaise", 0).containsEntry("pricedAs", "LOYALTY"));
        finish(next);
        assertThat(count("loyalty_rewards WHERE status = 'USED' AND off_paise = 23000")).isEqualTo(1);
        // The free visit counts towards nothing (it takes its day's place)
        assertThat(count("loyalty_visits WHERE reward")).isEqualTo(1);
    }

    @Test
    void aChangeOfTheRuleCountsForNewVisitsAndAnEarnedRewardKeepsItsPercent() {
        for (int day = 0; day < 5; day++) {
            counted(PHONE, NOW.minus(Duration.ofDays(10 - day)));
        }
        String other = "9848012346";
        for (int day = 0; day < 3; day++) {
            counted(other, NOW.minus(Duration.ofDays(10 - day)));
        }
        assertThat(number(PHONE)).containsEntry("reward", Map.of("percent", 50));   // earned at 5 of 6
        // 6 -> 8 and 50% -> 30%: the earned reward keeps 50%; the other number now needs 7 visits
        Reply changed = put("/salon/loyalty", Map.of("every", 8, "percent", 30), owner);
        assertThat(changed.status()).as(changed.text()).isEqualTo(200);
        assertThat(map(changed.body())).containsEntry("every", 8).containsEntry("percent", 30);
        assertThat(number(PHONE)).containsEntry("reward", Map.of("percent", 50)).containsEntry("every", 8);
        assertThat(number(other)).containsEntry("count", 3).containsEntry("every", 8).containsEntry("reward", null);
        // 8 -> 4: the other number already has 3, so its reward (at the new 30%) is there at its next visit
        put("/salon/loyalty", Map.of("every", 4, "percent", 30), owner);
        assertThat(number(other)).containsEntry("reward", Map.of("percent", 30));
    }

    @Test
    void leavingProGivesEarnedRewardsForThirtyDaysAndCountsNothingNew() {
        earnedReward(PHONE, 50);
        String other = "9848012346";
        counted(other, NOW.minus(Duration.ofDays(2)));
        // The salon drops to Grow on 10 Jan (a new year): the hourly check sees it
        Instant dropped = india("2027-01-10T09:00");
        CLOCK.set(dropped);
        plan("GROW");
        assertThat(loyaltyJob.checkPlans()).isEqualTo(1);
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("available", false)
                .containsEntry("every", null).containsEntry("rewards", null);
        assertThat(put("/salon/loyalty", Map.of("every", 8, "percent", 50), owner).code()).isEqualTo("PLAN_FEATURE");
        // No new counting
        done(other, india("2027-01-11T10:00"));
        assertThat(count("loyalty_visits WHERE who = 'P" + other + "'")).isEqualTo(1);
        assertThat(number(other)).containsEntry("available", false).containsEntry("count", null)
                .containsEntry("reward", null);
        // The earned reward is still given within 30 days
        assertThat(number(PHONE)).containsEntry("available", false)
                .containsEntry("reward", Map.of("percent", 50, "lastDay", "2027-02-09"));
        CLOCK.set(dropped.plus(Duration.ofDays(29)));
        Reply used = walkIn(PHONE, ravi, List.of(haircut), null);
        assertThat(map(((List<?>) map(used.body()).get("services")).get(0))).containsEntry("pricedAs", "LOYALTY");
        finish(CLOCK.instant());
        assertThat(count("loyalty_rewards WHERE status = 'USED'")).isEqualTo(1);
        // Another earned reward, after the 30 days: list price
        earnedReward(other, 50);
        CLOCK.set(india("2027-02-10T00:01"));
        Reply late = walkIn(other, ravi, List.of(haircut), null);
        assertThat(map(((List<?>) map(late.body()).get("services")).get(0))).containsEntry("pricedAs", "LIST")
                .containsEntry("pricePaise", 15000);
        assertThat(number(other)).containsEntry("available", false).containsEntry("reward", null);
        // Back on Pro: a new start
        plan("PRO");
        Map<String, Object> back = map(get("/salon/loyalty", owner).body());
        assertThat(back).containsEntry("available", true);
        assertThat(Instant.parse((String) back.get("proFrom"))).isEqualTo(CLOCK.instant());
    }

    @Test
    void theOwnerChangesTheRuleHelpersReadItBarbersDontAndWrongInputIsSaidPerField() {
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(get("/salon/loyalty", helper).status()).isEqualTo(200);
        assertThat(put("/salon/loyalty", Map.of("every", 8, "percent", 50), helper).code()).isEqualTo("OWNER_ONLY");
        UUID barberLogin = person("Ravi");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barberLogin, ravi);
        TestData.member(jdbc, salon, barberLogin, "BARBER");
        assertThat(get("/salon/loyalty", barberLogin).code()).isEqualTo("NOT_ALLOWED");
        Reply three = put("/salon/loyalty", Map.of("every", 3, "percent", 50), owner);
        assertThat(three.status()).isEqualTo(400);
        assertThat(map(map(three.body()).get("details"))).containsOnlyKeys("every");
        Reply both = put("/salon/loyalty", Map.of("every", 12, "percent", 120), owner);
        assertThat(map(map(both.body()).get("details"))).containsOnlyKeys("every", "percent");
        assertThat(put("/salon/loyalty", Map.of("every", 6, "percent", 50, "extra", 1), owner).code())
                .isEqualTo("UNKNOWN_FIELD");
        assertThat(post("/salon/loyalty/number", Map.of("phone", "12345"), owner).code()).isEqualTo("INVALID_PHONE");
    }

    @Test
    void rewardsGivenComeThirtyAPageNewestFirst() {
        for (int i = 0; i < 31; i++) {
            usedReward("Customer " + i, NOW.minus(Duration.ofHours(i + 1L)));
        }
        Map<String, Object> first = map(get("/salon/loyalty", owner).body());
        List<?> page1 = (List<?>) first.get("rewards");
        assertThat(page1).hasSize(30);
        assertThat(map(page1.get(0))).containsEntry("name", "Customer 0");
        Map<String, Object> next = map(first.get("rewardsNext"));
        Reply second = get("/salon/loyalty/rewards?afterAt=" + next.get("afterAt") + "&afterId=" + next.get("afterId"),
                owner);
        assertThat(second.status()).as(second.text()).isEqualTo(200);
        assertThat(list(map(second.body()).get("rewards"))).singleElement().satisfies(r -> assertThat(map(r))
                .containsAllEntriesOf(Map.of("name", "Customer 30", "percent", 50, "offPaise", 7500,
                        "day", "2026-12-16", "barber", "Ravi")).containsKey("customerId"));
        assertThat(map(second.body()).get("rewardsNext")).isNull();
    }

    @Test
    void twoWalkInsAtOnceWithTheSameNumberUseTheRewardOnce() throws Exception {
        earnedReward(PHONE, 50);
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            List<Future<Reply>> replies = new ArrayList<>();
            for (UUID barber : List.of(ravi, imran)) {
                Callable<Reply> add = () -> walkIn(PHONE, barber, List.of(haircut), null);
                replies.add(two.submit(add));
            }
            int rewarded = 0;
            for (Future<Reply> f : replies) {
                Reply r = f.get();
                assertThat(r.status()).as(r.text()).isBetween(200, 201);
                if ("LOYALTY".equals(map(((List<?>) map(r.body()).get("services")).get(0)).get("pricedAs"))) {
                    rewarded++;
                }
            }
            assertThat(rewarded).isEqualTo(1);
            assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isEqualTo(1);
        } finally {
            two.shutdownNow();
        }
    }

    @Test
    void theWalkInFormsPricesForANumberAreWorkedOutByTheBackendAndAddUpToTheWalkInsTotal() {
        // No reward yet: every service at its own price
        Reply none = post("/salon/walk-ins/prices", Map.of("phone", PHONE), owner);
        assertThat(none.status()).as(none.text()).isEqualTo(200);
        assertThat(map(none.body())).containsEntry("reward", null);
        assertThat(list(map(none.body()).get("prices"))).allSatisfy(p -> assertThat(map(p)).containsEntry("pricedAs",
                "LIST"));
        // An earned 50% reward and a 50% offer on the haircut only
        earnedReward(PHONE, 50);
        Reply offer = post("/salon/offers", Map.of("percentOff", 50, "serviceIds", List.of(haircut), "startsOn",
                "2026-12-17", "endsOn", "2026-12-24"), owner);
        assertThat(offer.status()).as(offer.text()).isBetween(200, 201);
        Reply priced = post("/salon/walk-ins/prices", Map.of("phone", "+91 98480 12345"), owner);
        assertThat(priced.status()).as(priced.text()).isEqualTo(200);
        assertThat(map(priced.body())).containsEntry("reward", Map.of("percent", 50));
        Map<String, Map<String, Object>> byService = new HashMap<>();
        for (Object p : list(map(priced.body()).get("prices"))) {
            byService.put((String) map(p).get("serviceId"), map(p));
        }
        // 50% offer ₹75 = the reward's ₹75: the offer stays on the haircut (not lower); the beard ₹40 with the reward
        assertThat(byService.get(haircut.toString())).containsEntry("pricePaise", 7500).containsEntry("pricedAs", "OFFER");
        assertThat(byService.get(beard.toString())).containsEntry("pricePaise", 4000).containsEntry("pricedAs", "LOYALTY")
                .containsEntry("listPricePaise", 8000);
        // The sum of the chosen services is the total the walk-in is checked against
        Reply added = walkIn(PHONE, ravi, List.of(haircut, beard), null, 7500L + 4000L);
        assertThat(added.status()).as(added.text()).isBetween(200, 201);
        assertThat(count("loyalty_rewards WHERE status = 'HELD' AND off_paise = 4000")).isEqualTo(1);
        // The number is in the body, never the URL; a wrong one is said so
        assertThat(post("/salon/walk-ins/prices", Map.of("phone", "12345"), owner).code()).isEqualTo("INVALID_PHONE");
    }

    @Test
    void aCustomersPageShowsTheirLoyaltyOnProForOwnerAndHelpers() {
        done(PHONE, india("2026-12-17T12:00"));
        done(PHONE, india("2026-12-18T12:00"));
        UUID nameOnly = UUID.randomUUID();
        Instant past = NOW.minus(Duration.ofDays(3));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', 'Raghu', ?, ?, 'COMPLETED', ?, ?, ?)",
                nameOnly, salon, ravi, Timestamp.from(past), Timestamp.from(past.plus(Duration.ofMinutes(30))), owner,
                Timestamp.from(past), Timestamp.from(past));
        Map<String, String> ids = new HashMap<>();
        for (Object c : list(map(get("/salon/customers", owner).body()).get("items"))) {
            ids.put((String) map(c).get("name"), (String) map(c).get("id"));
        }
        Reply venu = get("/salon/customers/" + ids.get("Venu") + "/loyalty", owner);
        assertThat(venu.status()).as(venu.text()).isEqualTo(200);
        assertThat(map(venu.body())).containsEntry("countsForLoyalty", true).containsEntry("count", 2)
                .containsEntry("every", 6).containsEntry("percent", 50).containsEntry("reward", null)
                .containsEntry("given", 0);
        assertThat(map(get("/salon/customers/" + ids.get("Raghu") + "/loyalty", owner).body()))
                .containsEntry("countsForLoyalty", false).containsEntry("count", null);
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(get("/salon/customers/" + ids.get("Venu") + "/loyalty", helper).status()).isEqualTo(200);
        assertThat(get("/salon/customers/" + UUID.randomUUID() + "/loyalty", owner).code())
                .isEqualTo("CUSTOMER_NOT_FOUND");
        plan("GROW");
        assertThat(get("/salon/customers/" + ids.get("Venu") + "/loyalty", owner).code()).isEqualTo("PLAN_FEATURE");
    }

    // ---------- review panel round ----------

    @Test
    void cancelAndAddAgainAtOnceUsesTheRewardWithoutWaitingForTheJob() {
        earnedReward(PHONE, 50);
        Reply kept = walkIn(PHONE, ravi, List.of(haircut), NOW.plus(Duration.ofHours(3)));
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isEqualTo(1);
        assertThat(post("/salon/appointments/" + id(kept) + "/cancel", Map.of("reason", "Not coming"), owner).status())
                .isEqualTo(200);
        // Back in the same transaction as the cancel: no LoyaltyJob round in between
        assertThat(count("loyalty_rewards WHERE status = 'EARNED' AND appointment_id IS NULL")).isEqualTo(1);
        Reply again = walkIn(PHONE, imran, List.of(haircut), null);
        assertThat(map(((List<?>) map(again.body()).get("services")).get(0))).containsEntry("pricedAs", "LOYALTY");
        // The customer's own cancel, and booking again at once
        UUID venu = person("Venu");
        jdbc.update("UPDATE loyalty_rewards SET status = 'EARNED', appointment_id = NULL, staff_id = NULL, "
                + "off_paise = NULL, who = ?", "U" + venu);
        Reply booked = book(venu, india("2026-12-18T11:00"), null);
        assertThat(post("/bookings/" + id(booked) + "/cancel", null, venu).status()).isEqualTo(200);
        assertThat(count("loyalty_rewards WHERE status = 'EARNED'")).isEqualTo(1);
        Reply rebooked = book(venu, india("2026-12-18T12:00"), null);
        assertThat(map(rebooked.body())).containsEntry("totalPricePaise", 7500);
        // The automatic no-show gives it back in its own statement too
        CLOCK.set(india("2026-12-18T12:11"));
        autoEnd.runOnce();
        assertThat(count("loyalty_rewards WHERE status = 'EARNED' AND appointment_id IS NULL")).isEqualTo(1);
    }

    @Test
    void theFreeTimesShowARewardDueAtOnceAfterTheRuleIsLoweredAndTheBookingChargesIt() {
        UUID venu = person("Venu");
        for (int i = 0; i < 3; i++) {
            counted("U" + venu, NOW.minus(Duration.ofDays(10 - i)));
        }
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-18";
        assertThat(map(get(times, venu).body()).get("reward")).as("3 of 6: not yet").isNull();
        // 6 -> 4: 3 counted visits make the reward due now
        assertThat(put("/salon/loyalty", Map.of("every", 4, "percent", 30), owner).status()).isEqualTo(200);
        Map<String, Object> shown = map(get(times, venu).body());
        assertThat(shown).containsEntry("reward", Map.of("percent", 30));
        Map<String, Object> slot = map(list(shown.get("starts")).get(0));
        assertThat(slot).containsEntry("rewardTotalPaise", 10500);
        // An offer of 20% (₹120) on top: the reward's ₹105 beats it, so the start names the reward, not the offer
        Reply offer = post("/salon/offers", Map.of("percentOff", 20, "serviceIds", List.of(haircut), "startsOn",
                "2026-12-18", "endsOn", "2026-12-18"), owner);
        assertThat(offer.status()).as(offer.text()).isEqualTo(201);
        shown = map(get(times, venu).body());
        slot = map(list(shown.get("starts")).get(0));
        assertThat(slot).containsEntry("pricePaise", 12000).containsEntry("rewardTotalPaise", 10500)
                .containsEntry("offerIds", List.of()).containsEntry("rewardServiceIds", List.of(haircut.toString()))
                .containsEntry("lowestTotalPaise", null);
        assertThat(list(shown.get("offerPrices"))).isEmpty();
        assertThat(shown).containsEntry("rewardPrices", List.of(Map.of("serviceId", haircut.toString(), "name",
                "Haircut", "pricePaise", 10500, "listPricePaise", 15000)));
        // What was shown is what the booking charges (and a different total is refused)
        Instant start = Instant.parse((String) slot.get("startAt"));
        Reply wrong = book(venu, start, 15_000L);
        assertThat(wrong.status()).isEqualTo(409);
        assertThat(wrong.code()).isEqualTo("PRICE_CHANGED");
        assertThat(map(map(wrong.body()).get("details"))).containsEntry("pricePaise", 10500);
        Reply right = book(venu, start, 10_500L);
        assertThat(right.status()).as(right.text()).isBetween(200, 201);
        assertThat(map(right.body())).containsEntry("totalPricePaise", 10500);
    }

    @Test
    void aSalonBackOnProLongAfterItLeftDoesntBringBackARewardEarnedBeforeAndItsVisitsDontCountAgain() {
        // 3b (the owner's rule): earned rewards are usable for 30 days after leaving Pro, then they expire
        UUID venu = person("Venu");
        earnedReward(PHONE, 50);
        String who = "U" + venu;
        jdbc.update("UPDATE loyalty_rewards SET who = ?, earned_at = earned_at - INTERVAL '30 days'", who);
        jdbc.update("UPDATE loyalty_visits SET who = ?, counted_at = counted_at - INTERVAL '30 days', "
                + "day = day - 30", who);
        jdbc.update("UPDATE loyalty_settings SET pro_from = ?, pro_until = ? WHERE shop_id = ?",
                Timestamp.from(NOW.minus(Duration.ofDays(90))), Timestamp.from(NOW.minus(Duration.ofDays(40))), salon);
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-18";
        // Its plan is Pro again (setUp): the reward, earned before it left 40 days ago, is neither shown nor charged
        Map<String, Object> answer = map(get(times, venu).body());
        assertThat(answer.get("reward")).isNull();
        Map<String, Object> slot = map(list(answer.get("starts")).get(0));
        assertThat(slot.get("rewardTotalPaise")).isNull();
        Reply booked = book(venu, Instant.parse((String) slot.get("startAt")), 15_000L);
        assertThat(booked.status()).as(booked.text()).isBetween(200, 201);
        // F1: the booking only marked it expired (O(1)); LoyaltyJob deletes it, with the visits that earned it, so
        // they don't earn it again
        assertThat(count("loyalty_rewards WHERE who = '" + who + "' AND status = 'EARNED'")).isEqualTo(1);
        assertThat(expiredBefore()).isEqualTo(NOW.minus(Duration.ofDays(10)));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE who = '" + who + "'")).isZero();
        assertThat(count("loyalty_visits WHERE who = '" + who + "'")).isZero();
        assertThat(expiredBefore()).as("nothing left to delete").isNull();
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("available", true);
    }

    @Test
    void theThirtyDaysStartOnTheDayThePlanChangedAndEndWithTheLastOne() {
        // The salon's Pro trial ends at 1 PM today, unpaid (its subscription: no salon_plans row)
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        Instant trialEnd = NOW.plus(Duration.ofHours(1));
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?)", salon, Timestamp.from(trialEnd),
                Timestamp.from(trialEnd.plus(Duration.ofDays(3))), Timestamp.from(NOW), Timestamp.from(NOW));
        earnedReward(PHONE, 50);
        String other = "9848012346";
        earnedReward(other, 50);
        // ...and an app customer's (Sneha's C2: the customer app's free times follow the same 30 days)
        UUID venu = person("Venu");
        earnedReward("9848012347", 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ? WHERE who = 'P9848012347'", "U" + venu);
        assertThat(number(PHONE)).as("in the trial: Pro").containsEntry("available", true);
        // 3a: the hourly check sees it a day late; the 30 days count from the day the trial ended, not from then
        Instant ended = india("2026-12-18T00:00");
        CLOCK.set(trialEnd.plus(Duration.ofDays(1)));
        assertThat(loyaltyJob.checkPlans()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT pro_until FROM loyalty_settings WHERE shop_id = ?", Timestamp.class,
                salon).toInstant()).isEqualTo(ended);
        // The owner pays a month of Grow in the grace (the salon stays live)
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, paid_plan = 'GROW', bookable_until = ? "
                + "WHERE shop_id = ?", Timestamp.from(trialEnd.plus(Duration.ofDays(31))),
                Timestamp.from(trialEnd.plus(Duration.ofDays(34))), salon);
        // The last day's last second: still given, so "until 16 January" is true all that day
        Map<String, Object> lastDay = Map.of("percent", 50, "lastDay", "2027-01-16");
        CLOCK.set(india("2027-01-17T00:00").minusSeconds(1));
        assertThat(number(PHONE)).containsEntry("available", false).containsEntry("reward", lastDay);
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date="
                + java.time.LocalDate.ofInstant(CLOCK.instant(), INDIA).plusDays(1);
        assertThat(map(get(times, venu).body())).as("C2: shown in the free times").containsEntry("reward", lastDay);
        Reply used = walkIn(PHONE, ravi, List.of(haircut), null);
        assertThat(map(((List<?>) map(used.body()).get("services")).get(0))).containsEntry("pricedAs", "LOYALTY");
        // A second into the next day: expired, list price
        CLOCK.set(india("2027-01-17T00:00").plusSeconds(1));
        assertThat(number(other)).containsEntry("available", false).containsEntry("reward", null);
        Map<String, Object> after = map(get(times, venu).body());
        assertThat(after.get("reward")).as("C2: not shown a second later").isNull();
        Map<String, Object> slot = map(list(after.get("starts")).get(0));
        assertThat(slot.get("rewardTotalPaise")).isNull();
        Reply booked = book(venu, Instant.parse((String) slot.get("startAt")), 15_000L);
        assertThat(booked.status()).as("C2: a booking pays the list price " + booked.text()).isBetween(200, 201);
        assertThat(count("loyalty_rewards WHERE who = 'U" + venu + "' AND status = 'HELD'")).isZero();
        Reply late = walkIn(other, imran, List.of(haircut), null);   // Ravi is with the first walk-in
        assertThat(late.status()).as(late.text()).isBetween(200, 201);
        assertThat(map(((List<?>) map(late.body()).get("services")).get(0))).containsEntry("pricedAs", "LIST")
                .containsEntry("pricePaise", 15000);
        // Back on Pro later (the month upgraded): the expired reward doesn't come back; the one used stays used
        jdbc.update("UPDATE salon_subscriptions SET paid_plan = 'PRO' WHERE shop_id = ?", salon);
        assertThat(number(other)).containsEntry("available", true).containsEntry("reward", null)
                .containsEntry("count", 0);
        loyaltyJob.runOnce();   // F1: deleted by the job, not by the request
        assertThat(count("loyalty_rewards WHERE who = 'P" + other + "'")).isZero();
        assertThat(count("loyalty_rewards WHERE who = 'P" + PHONE + "' AND status = 'HELD'")).isEqualTo(1);
    }

    @Test
    void backOnProADayLessASecondAfterTheThirtyDaysKeepsTheRewardAndAtThirtyDaysItExpires() {
        // C1: LoyaltyStore.onPro's expiry is at pro_until + 30 days exactly (Loyalty.windowClosed in SQL)
        earnedReward(PHONE, 50);   // earned 16 days ago, before the salon left Pro (now)
        jdbc.update("UPDATE loyalty_settings SET pro_until = ? WHERE shop_id = ?", Timestamp.from(NOW), salon);
        // Its plan is Pro again (setUp) at 30 days less a second: kept, with the visits that earned it
        CLOCK.set(NOW.plus(Duration.ofDays(30)).minusSeconds(1));
        assertThat(number(PHONE)).containsEntry("available", true).containsEntry("reward", Map.of("percent", 50));
        assertThat(count("loyalty_visits WHERE who = 'P" + PHONE + "'")).isEqualTo(5);
        // The same at exactly 30 days: expired, with its visits
        jdbc.update("UPDATE loyalty_settings SET pro_until = ? WHERE shop_id = ?", Timestamp.from(NOW), salon);
        CLOCK.set(NOW.plus(Duration.ofDays(30)));
        assertThat(number(PHONE)).containsEntry("available", true).containsEntry("reward", null)
                .containsEntry("count", 0);
        loyaltyJob.runOnce();   // F1: deleted by the job, not by the request
        assertThat(count("loyalty_rewards WHERE who = 'P" + PHONE + "'")).isZero();
        assertThat(count("loyalty_visits WHERE who = 'P" + PHONE + "'")).isZero();
    }

    // ---------- Siddharth's database review (fix/db-review) ----------

    @Test
    void aReturnToProAfterTheThirtyDaysOnlyMarksTheRewardsExpiredAndTheJobDeletesThemInBatches() {
        // F1: the request that sees the salon on Pro again changes one row; the deletes run in LoyaltyJob
        String[] phones = {PHONE, "9848012346", "9848012347"};
        for (String p : phones) {
            earnedReward(p, 50);
        }
        jdbc.update("UPDATE loyalty_settings SET pro_from = ?, pro_until = ? WHERE shop_id = ?",
                Timestamp.from(NOW.minus(Duration.ofDays(90))), Timestamp.from(NOW.minus(Duration.ofDays(40))), salon);
        // Its plan is Pro again (setUp): the counter's read marks them expired, as of the moment the 30 days closed
        assertThat(number(PHONE)).containsEntry("available", true).containsEntry("reward", null)
                .containsEntry("count", 0);
        assertThat(expiredBefore()).isEqualTo(NOW.minus(Duration.ofDays(10)));
        assertThat(count("loyalty_rewards WHERE status = 'EARNED'")).as("nothing deleted in the request").isEqualTo(3);
        // Two servers at once: the second finds the salon back on Pro and changes nothing
        Instant proFrom = loyaltyStore.settings(salon).orElseThrow().proFrom();
        assertThat(loyaltyStore.onPro(salon, NOW.plusSeconds(5)).proFrom()).isEqualTo(proFrom);
        assertThat(expiredBefore()).isEqualTo(NOW.minus(Duration.ofDays(10)));
        // A reward earned now, after the return, is not expired
        String fresh = "9848012348";
        for (int i = 0; i < 5; i++) {
            counted(fresh, NOW.minus(Duration.ofDays(5 - i)).plusSeconds(1));
        }
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) VALUES (?, ?, ?, 50, "
                + "'EARNED', ?)", UUID.randomUUID(), salon, "P" + fresh, Timestamp.from(NOW));
        assertThat(number(fresh)).containsEntry("reward", Map.of("percent", 50));
        // The job, 2 a transaction here (5,000 on a server): every expired reward goes with the visits that earned it
        assertThat(loyaltyStore.expireBatch(salon, NOW.minus(Duration.ofDays(10)), NOW, 2)).isEqualTo(2);
        assertThat(loyaltyJob.expire()).isEqualTo(1);
        for (String p : phones) {
            assertThat(count("loyalty_rewards WHERE who = 'P" + p + "'")).as(p).isZero();
            assertThat(count("loyalty_visits WHERE who = 'P" + p + "'")).as(p).isZero();
        }
        assertThat(count("loyalty_rewards WHERE who = 'P" + fresh + "' AND status = 'EARNED'")).isEqualTo(1);
        assertThat(count("loyalty_visits WHERE who = 'P" + fresh + "'")).isEqualTo(5);
        assertThat(expiredBefore()).as("finished").isNull();
        assertThat(loyaltyJob.expire()).isZero();
    }

    @Test
    void theExpiryStopsWhenItsTimeInTheRoundIsUpAndGoesOnInTheNext() {
        // Imran's F6: expire() has its own stopAt; what it didn't reach waits, its mark kept
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_settings SET pro_from = ?, pro_until = ? WHERE shop_id = ?",
                Timestamp.from(NOW.minus(Duration.ofDays(90))), Timestamp.from(NOW.minus(Duration.ofDays(40))), salon);
        assertThat(number(PHONE)).containsEntry("reward", null);   // the return marks it expired
        assertThat(loyaltyJob.expire(Duration.ZERO)).as("no time left").isZero();
        assertThat(count("loyalty_rewards WHERE who = 'P" + PHONE + "'")).isEqualTo(1);
        assertThat(expiredBefore()).isNotNull();
        assertThat(loyaltyJob.expire()).isEqualTo(1);
        assertThat(count("loyalty_rewards WHERE who = 'P" + PHONE + "'")).isZero();
        assertThat(expiredBefore()).isNull();
    }

    @Test
    void aRewardHeldOnDay29IsGoneWhenItsBookingIsCancelledOnDay35AfterTheSalonCameBackOnDay31() {
        // F2 (the owner's decision: an expired reward never comes back): held on day 29, the 30 days close on day 30,
        // back on Pro on day 31, the booking cancelled on day 35: no reward, the list price
        UUID venu = person("Venu");
        String who = "U" + venu;
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ? WHERE who = ?", who, "P" + PHONE);
        jdbc.update("UPDATE loyalty_visits SET who = ? WHERE who = ?", who, "P" + PHONE);
        Instant dropped = india("2027-01-10T09:00");
        CLOCK.set(dropped);
        plan("GROW");
        assertThat(loyaltyJob.checkPlans()).isEqualTo(1);
        Instant left = jdbc.queryForObject("SELECT pro_until FROM loyalty_settings WHERE shop_id = ?",
                Timestamp.class, salon).toInstant();
        // Day 29: booked for day 35 at 8 PM, priced with the reward
        CLOCK.set(dropped.plus(Duration.ofDays(29)));
        Reply booked = book(venu, india("2027-02-14T20:00"), 7_500L);
        assertThat(booked.status()).as(booked.text()).isBetween(200, 201);
        assertThat(map(booked.body())).containsEntry("totalPricePaise", 7500);
        assertThat(count("loyalty_rewards WHERE who = '" + who + "' AND status = 'HELD'")).isEqualTo(1);
        // Kavya: the booking says when its reward stops being valid (30 days after the salon left Pro)
        assertThat(Instant.parse((String) map(booked.body()).get("rewardEnds"))).isEqualTo(left.plus(Duration.ofDays(30)));
        // Day 31: back on Pro; the held reward stays with its booking (it keeps its price if it goes ahead)
        CLOCK.set(dropped.plus(Duration.ofDays(31)));
        plan("PRO");
        assertThat(map(get("/salon/loyalty", owner).body())).containsEntry("available", true);
        assertThat(expiredBefore()).isEqualTo(left.plus(Duration.ofDays(30)));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE who = '" + who + "' AND status = 'HELD'")).isEqualTo(1);
        assertThat(expiredBefore()).as("a held one is still there").isNotNull();
        assertThat(Instant.parse((String) map(get("/bookings/" + id(booked), venu).body()).get("rewardEnds")))
                .as("expired already: it won't come back").isEqualTo(left.plus(Duration.ofDays(30)));
        // Day 35: the customer cancels: the reward is not given back, and its visits go with it
        CLOCK.set(dropped.plus(Duration.ofDays(35)));
        assertThat(post("/bookings/" + id(booked) + "/cancel", null, venu).status()).isEqualTo(200);
        assertThat(count("loyalty_rewards WHERE who = '" + who + "'")).isZero();
        assertThat(count("loyalty_visits WHERE who = '" + who + "'")).isZero();
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE who = '" + who + "'")).isZero();
        assertThat(expiredBefore()).isNull();
        // The next booking: nothing shown, the list price
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date=2027-02-15";
        Map<String, Object> answer = map(get(times, venu).body());
        assertThat(answer.get("reward")).isNull();
        Map<String, Object> slot = map(list(answer.get("starts")).get(0));
        assertThat(slot.get("rewardTotalPaise")).isNull();
        Reply again = book(venu, Instant.parse((String) slot.get("startAt")), 15_000L);
        assertThat(again.status()).as(again.text()).isBetween(200, 201);
        assertThat(map(again.body())).containsEntry("totalPricePaise", 15000);
    }

    @Test
    void theJobsGiveBackOfAnExpiredHeldRewardDeletesItAndAnyOtherGoesBackToEarned() {
        // F2 through LoyaltyStore.giveBack (LoyaltyJob's safety net and a moved booking), the same rule as the trigger's
        earnedReward(PHONE, 50);
        earnedReward("9848012346", 50);
        UUID expiredId = jdbc.queryForObject("SELECT id FROM loyalty_rewards WHERE who = ?", UUID.class, "P" + PHONE);
        UUID otherId = jdbc.queryForObject("SELECT id FROM loyalty_rewards WHERE who = 'P9848012346'", UUID.class);
        jdbc.update("UPDATE loyalty_rewards SET status = 'HELD', appointment_id = ? WHERE id = ?", UUID.randomUUID(),
                expiredId);
        jdbc.update("UPDATE loyalty_rewards SET status = 'HELD', appointment_id = ?, earned_at = ? WHERE id = ?",
                UUID.randomUUID(), Timestamp.from(NOW), otherId);
        jdbc.update("UPDATE loyalty_settings SET expired_before = ? WHERE shop_id = ?",
                Timestamp.from(NOW.minus(Duration.ofDays(1))), salon);
        assertThat(loyaltyStore.giveBack(expiredId, false, NOW)).isTrue();
        assertThat(count("loyalty_rewards WHERE id = '" + expiredId + "'")).isZero();
        assertThat(count("loyalty_visits WHERE who = 'P" + PHONE + "'")).isZero();
        assertThat(loyaltyStore.giveBack(otherId, false, NOW)).isTrue();
        assertThat(count("loyalty_rewards WHERE id = '" + otherId + "' AND status = 'EARNED'")).isEqualTo(1);
        assertThat(loyaltyStore.giveBack(otherId, false, NOW)).as("not held any more").isFalse();
    }

    @Test
    void anEarnedRewardOfAnyDateExpiresOnceTheThirtyDaysCloseAndIsNeverShownBeforeTheReturnIsSeen() {
        // F6: nobody earns while off Pro, so every EARNED reward expires, not only those earned before pro_until (one
        // earned just after it, as a stale plan read could make)
        UUID venu = person("Venu");
        String who = "U" + venu;
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ?, earned_at = ? WHERE who = ?", who,
                Timestamp.from(NOW.minus(Duration.ofDays(39))), "P" + PHONE);
        jdbc.update("UPDATE loyalty_visits SET who = ?, counted_at = counted_at - INTERVAL '30 days', day = day - 30 "
                + "WHERE who = ?", who, "P" + PHONE);
        jdbc.update("UPDATE loyalty_settings SET pro_from = ?, pro_until = ? WHERE shop_id = ?",
                Timestamp.from(NOW.minus(Duration.ofDays(90))), Timestamp.from(NOW.minus(Duration.ofDays(40))), salon);
        // Its plan is Pro again, loyalty hasn't seen it yet: the free times (read only) show nothing
        assertThat(loyalty.forFreeTimes(salon, who, NOW).reward()).isEmpty();
        assertThat(loyalty.rewardToShow(salon, who, NOW)).isEmpty();
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-18";
        Map<String, Object> answer = map(get(times, venu).body());
        assertThat(answer.get("reward")).isNull();
        Map<String, Object> slot = map(list(answer.get("starts")).get(0));
        // ...and the booking charges the list price; the return marks it expired, the job deletes it
        Reply booked = book(venu, Instant.parse((String) slot.get("startAt")), 15_000L);
        assertThat(booked.status()).as(booked.text()).isBetween(200, 201);
        assertThat(map(booked.body())).containsEntry("totalPricePaise", 15000);
        assertThat(expiredBefore()).isEqualTo(NOW.minus(Duration.ofDays(10)));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_rewards WHERE who = '" + who + "'")).isZero();
        assertThat(count("loyalty_visits WHERE who = '" + who + "'")).isZero();
    }

    @Test
    void theFreeTimesAndRewardToShowGiveTheSameAnswerInEveryState() {
        // G6: one rule (Loyalty.shown), read the same way, in each state the salon's loyalty can be in
        UUID venu = person("Venu");
        String who = "U" + venu;
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ? WHERE who = ?", who, "P" + PHONE);
        Timestamp earned = jdbc.queryForObject("SELECT earned_at FROM loyalty_rewards WHERE who = ?", Timestamp.class,
                who);
        // On Pro as loyalty knows it
        assertSameAnswer(who, true);
        // Left Pro 10 days ago (plan Grow): within the 30 days
        plan("GROW");
        setSettings(NOW.minus(Duration.ofDays(90)), NOW.minus(Duration.ofDays(10)), null);
        assertSameAnswer(who, true);
        // Left 30 days ago to the second: over (whenever it was earned)
        setSettings(NOW.minus(Duration.ofDays(90)), NOW.minus(Duration.ofDays(30)), null);
        assertSameAnswer(who, false);
        // ...and its plan Pro again before loyalty saw it: still over
        plan("PRO");
        assertSameAnswer(who, false);
        // Back on Pro, the reward marked expired (earned before expired_before), and one earned after the mark
        setSettings(NOW.minus(Duration.ofDays(1)), null, earned.toInstant().plusSeconds(1));
        assertSameAnswer(who, false);
        setSettings(NOW.minus(Duration.ofDays(1)), null, earned.toInstant());
        assertSameAnswer(who, true);
        // Loyalty never saw the salon on Pro: the plan decides
        jdbc.update("UPDATE loyalty_settings SET pro_from = NULL, pro_until = NULL, expired_before = NULL "
                + "WHERE shop_id = ?", salon);
        assertSameAnswer(who, true);
        plan("GROW");
        assertSameAnswer(who, false);
    }

    @Test
    void theNightlyDeleteSkipsARowAnotherTransactionHoldsInsteadOfWaitingForIt() throws Exception {
        // F3: forgetOld takes its rows FOR UPDATE SKIP LOCKED, so it never waits in a lock cycle (40P01) with the
        // expiry or a give-back; a row skipped goes the next night
        String gone = "9848012346";
        counted(gone, NOW.minus(Duration.ofDays(400)));
        counted(gone, NOW.minus(Duration.ofDays(380)));
        UUID held = jdbc.queryForObject("SELECT appointment_id FROM loyalty_visits WHERE who = ? ORDER BY counted_at "
                + "LIMIT 1", UUID.class, "P" + gone);
        try (java.sql.Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (java.sql.PreparedStatement lock = other.prepareStatement(
                    "SELECT 1 FROM loyalty_visits WHERE appointment_id = ? FOR UPDATE")) {
                lock.setObject(1, held);
                lock.executeQuery().close();
            }
            // With a 2-second lock limit: waiting for the held row would fail it
            Integer n = new org.springframework.transaction.support.TransactionTemplate(transactions).execute(t -> {
                jdbc.execute("SET LOCAL lock_timeout = '2s'");
                return loyaltyStore.forgetOld(NOW.minus(Duration.ofDays(365)), NOW.minus(Duration.ofDays(7)), 5_000);
            });
            assertThat(n).isEqualTo(1);
            assertThat(count("loyalty_visits WHERE appointment_id = '" + held + "'")).isEqualTo(1);
            other.rollback();
        }
        assertThat(loyaltyStore.forgetOld(NOW.minus(Duration.ofDays(365)), NOW.minus(Duration.ofDays(7)), 5_000))
                .isEqualTo(1);
        assertThat(count("loyalty_visits WHERE who = 'P" + gone + "'")).isZero();
    }

    @Test
    void aLoweredRuleEarnsFromVisitsTwelveMonthsApartButNotAGapOverAYear() {
        // C3: LoyaltyStore.earnDue (6 -> 4: 3 counted visits earn), visits within 365 days of each other
        String apart = "9848012346";    // a gap of 365 days and a day: only the two latest count
        String exactly = "9848012347";  // a gap of exactly 365 days: all three count
        for (String phone : List.of(apart, exactly)) {
            counted(phone, NOW.minus(Duration.ofDays(10)));
            counted(phone, NOW.minus(Duration.ofDays(20)));
        }
        counted(apart, NOW.minus(Duration.ofDays(20 + 366)));
        counted(exactly, NOW.minus(Duration.ofDays(20 + 365)));
        Reply lowered = put("/salon/loyalty", Map.of("every", 4, "percent", 50), owner);
        assertThat(lowered.status()).as(lowered.text()).isEqualTo(200);
        assertThat(count("loyalty_rewards WHERE who = 'P" + exactly + "' AND status = 'EARNED'")).isEqualTo(1);
        assertThat(count("loyalty_rewards WHERE who = 'P" + apart + "'")).isZero();
    }

    @Test
    void aRewardEarnedInTheProTrialIsUsedOnDay29AfterTheTrialAndRefusedOnDay31() {
        // The 30-day free trial gives Pro (Premanshu, 18 Dec 2026): the salon's subscription is in its trial
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?)", salon, Timestamp.from(NOW.plus(Duration.ofHours(1))),
                Timestamp.from(NOW.plus(Duration.ofHours(1)).plus(Duration.ofDays(3))), Timestamp.from(NOW),
                Timestamp.from(NOW));
        UUID venu = person("Venu");
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ?", "U" + venu);
        String day1 = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-18";
        assertThat(map(get(day1, venu).body())).as("in the trial: Pro").containsEntry("reward", Map.of("percent", 50));
        // The trial ends; the owner pays for Grow. The hourly check sees the salon left Pro
        Instant ended = NOW.plus(Duration.ofHours(2));
        CLOCK.set(ended);
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, paid_plan = 'GROW', plan = 'GROW', "
                + "bookable_until = ? WHERE shop_id = ?", Timestamp.from(ended.plus(Duration.ofDays(90))),
                Timestamp.from(ended.plus(Duration.ofDays(93))), salon);
        assertThat(loyaltyJob.checkPlans()).isEqualTo(1);
        // Day 29 after: the earned reward still shows struck in the customer app and is charged
        CLOCK.set(ended.plus(Duration.ofDays(29)));
        java.time.LocalDate next = java.time.LocalDate.ofInstant(CLOCK.instant(), INDIA).plusDays(1);
        Map<String, Object> slot = map(list(map(get("/salons/" + salon + "/availability?services=" + haircut
                + "&date=" + next, venu).body()).get("starts")).get(0));
        assertThat(slot).containsEntry("rewardTotalPaise", 7500);
        Reply used = book(venu, Instant.parse((String) slot.get("startAt")), 7_500L);
        assertThat(used.status()).as(used.text()).isBetween(200, 201);
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isEqualTo(1);
        // Day 31: the grace is over; a reward earned in the trial is no longer given
        jdbc.update("UPDATE loyalty_rewards SET status = 'EARNED', appointment_id = NULL, staff_id = NULL, off_paise = NULL");
        jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_CUSTOMER' WHERE customer_id = ?", venu);
        CLOCK.set(ended.plus(Duration.ofDays(31)));
        java.time.LocalDate later = java.time.LocalDate.ofInstant(CLOCK.instant(), INDIA).plusDays(1);
        Map<String, Object> after = map(get("/salons/" + salon + "/availability?services=" + haircut + "&date=" + later,
                venu).body());
        assertThat(after.get("reward")).isNull();
        Map<String, Object> laterSlot = map(list(after.get("starts")).get(0));
        assertThat(laterSlot.get("rewardTotalPaise")).isNull();
        Reply refused = book(venu, Instant.parse((String) laterSlot.get("startAt")), 15_000L);
        assertThat(refused.status()).as(refused.text()).isBetween(200, 201);
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).as("the reward isn't used").isZero();
    }

    @Test
    void aMovedBookingKeepsTheRewardWhenStillLowerElseGivesItBack() {
        UUID venu = person("Venu");
        earnedReward(PHONE, 50);
        jdbc.update("UPDATE loyalty_rewards SET who = ?", "U" + venu);
        Reply booked = book(venu, india("2026-12-18T11:00"), 7_500L);
        UUID id = id(booked);
        // The free times for a move show the held reward's price
        Map<String, Object> moving = map(get("/salons/" + salon + "/availability?services=" + haircut
                + "&date=2026-12-19&moving=" + id, venu).body());
        assertThat(moving).containsEntry("reward", Map.of("percent", 50));
        assertThat(map(list(moving.get("starts")).get(0))).containsEntry("rewardTotalPaise", 7500);
        // Moved to another day without an offer: the reward stays
        Reply moved = post("/bookings/" + id + "/reschedule", Map.of("startAt", india("2026-12-19T11:00").toString()),
                venu);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        assertThat(map(moved.body())).containsEntry("totalPricePaise", 7500);
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isEqualTo(1);
        // Moved into a 50% offer (₹75 too: not lower): the offer's price, and the reward is back for the next visit
        assertThat(post("/salon/offers", Map.of("percentOff", 50, "serviceIds", List.of(), "startsOn", "2026-12-20",
                "endsOn", "2026-12-21"), owner).status()).isBetween(200, 201);
        Reply intoOffer = post("/bookings/" + id + "/reschedule", Map.of("startAt", india("2026-12-20T11:00").toString()),
                venu);
        assertThat(intoOffer.status()).as(intoOffer.text()).isEqualTo(200);
        assertThat(map(((List<?>) map(intoOffer.body()).get("services")).get(0))).containsEntry("pricedAs", "OFFER");
        assertThat(count("loyalty_rewards WHERE status = 'EARNED' AND appointment_id IS NULL")).isEqualTo(1);
    }

    @Test
    void aVisitCompletedLateInALongAutoEndRoundIsStillCounted() {
        CLOCK.set(india("2026-12-17T12:30"));
        loyaltyJob.runOnce();   // its position is now about 12:29
        // A walk-in completed by a round that started at 12:20 (its stamp) and committed only now, after the read
        UUID late = UUID.randomUUID();
        Instant stamp = india("2026-12-17T12:20");
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', 'Venu', ?, ?, 'COMPLETED', ?, ?, ?)",
                late, salon, ravi, Timestamp.from(stamp.minus(Duration.ofMinutes(30))), Timestamp.from(stamp), owner,
                Timestamp.from(stamp), Timestamp.from(stamp));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 15000, false)", late, haircut);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at) VALUES (?, ?, ?, ?)",
                late, salon, PHONE, Timestamp.from(stamp));
        CLOCK.set(india("2026-12-17T12:32"));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits WHERE appointment_id = '" + late + "'")).isEqualTo(1);
        // Read once: another round counts nothing again
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits")).isEqualTo(1);
    }

    @Test
    void aFreeServiceOnlyVisitCountsNothing() {
        UUID free = id(post("/salon/services", service("Head massage", 15, 0), owner));
        completedWithNumber(india("2026-12-17T12:00"), free, 0);       // ₹0 only: nothing to count
        completedWithNumber(india("2026-12-18T12:00"), haircut, 15000);
        CLOCK.set(india("2026-12-18T13:00"));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits")).as("only the priced visit").isEqualTo(1);
        assertThat(count("loyalty_visits WHERE day = DATE '2026-12-18'")).isEqualTo(1);
    }

    /** A completed walk-in with the number and one service, as the automatic end leaves it (its come-back row too). */
    private void completedWithNumber(Instant start, UUID service, long paise) {
        UUID v = UUID.randomUUID();
        Instant end = start.plus(Duration.ofMinutes(30));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, 'COMPLETED', ?, ?, ?)", v, salon, ravi,
                Timestamp.from(start), Timestamp.from(end), owner, Timestamp.from(start), Timestamp.from(end));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'A service', 30, ?, false)", v, service, paise);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at) VALUES (?, ?, ?, ?)",
                v, salon, PHONE, Timestamp.from(end));
    }

    @Test
    void aCustomerWithNoVisitFor12MonthsLosesTheirLoyaltyAndARegularKeepsOldVisits() {
        String gone = "9848012346";
        counted(gone, NOW.minus(Duration.ofDays(400)));
        counted(gone, NOW.minus(Duration.ofDays(380)));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) VALUES (?, ?, ?, 50, "
                + "'EARNED', ?)", UUID.randomUUID(), salon, "P" + gone, Timestamp.from(NOW.minus(Duration.ofDays(380))));
        counted(PHONE, NOW.minus(Duration.ofDays(400)));   // a regular: an old visit and a recent one
        counted(PHONE, NOW.minus(Duration.ofDays(10)));
        CLOCK.set(india("2026-12-18T03:05"));   // the nightly delete runs at 3 AM India time
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits WHERE who = 'P" + gone + "'")).isZero();
        assertThat(count("loyalty_rewards WHERE who = 'P" + gone + "'")).isZero();
        assertThat(count("loyalty_visits WHERE who = 'P" + PHONE + "'")).as("still coming: kept").isEqualTo(2);
    }

    @Test
    void aRegularsVisitsBeforeTheirLatestRewardGoOnceAWeekOldAndTheCountIsTheSame() {
        // Six visits, the reward earned 30 days ago and used; two visits since. The count reads only those two
        for (int d = 60; d >= 35; d -= 5) {
            counted(PHONE, NOW.minus(Duration.ofDays(d)));
        }
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at, used_at, "
                + "appointment_id) VALUES (?, ?, ?, 50, 'USED', ?, ?, ?)", UUID.randomUUID(), salon, "P" + PHONE,
                Timestamp.from(NOW.minus(Duration.ofDays(30))), Timestamp.from(NOW.minus(Duration.ofDays(29))),
                UUID.randomUUID());
        counted(PHONE, NOW.minus(Duration.ofDays(20)));
        counted(PHONE, NOW.minus(Duration.ofDays(10)));
        // Another regular whose reward was earned yesterday: the visits before it are less than a week old, kept
        String recent = "9848012347";
        counted(recent, NOW.minus(Duration.ofDays(3)));
        counted(recent, NOW.minus(Duration.ofDays(2)));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) VALUES (?, ?, ?, 50, "
                + "'EARNED', ?)", UUID.randomUUID(), salon, "P" + recent, Timestamp.from(NOW.minus(Duration.ofDays(1))));
        int before = sinceLastReward("P" + PHONE);
        assertThat(before).isEqualTo(2);
        CLOCK.set(india("2026-12-20T03:05"));   // 3 AM India time (its own day: the delete runs once a day per job)
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits WHERE who = 'P" + PHONE + "'")).as("only the two after the reward")
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM loyalty_visits WHERE who = ? AND counted_at < ?",
                Long.class, "P" + PHONE, Timestamp.from(NOW.minus(Duration.ofDays(30))))).isZero();
        assertThat(sinceLastReward("P" + PHONE)).isEqualTo(before);
        assertThat(count("loyalty_rewards WHERE who = 'P" + PHONE + "'")).as("the reward given stays").isEqualTo(1);
        assertThat(count("loyalty_visits WHERE who = 'P" + recent + "'")).as("less than a week old").isEqualTo(2);
    }

    @Test
    void aDeletedAccountsBirthdayAndLoyaltyGoAtOnce() {
        UUID venu = person("Venu");
        counted("U" + venu, NOW.minus(Duration.ofDays(5)));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) VALUES (?, ?, ?, 50, "
                + "'EARNED', now())", UUID.randomUUID(), salon, "U" + venu);
        jdbc.update("INSERT INTO user_birthdays (user_id, month, day, updated_at) VALUES (?, 7, 14, now())", venu);
        // The salon module's two listeners (its own rows and loyalty), in one transaction as auth calls them
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s ->
                listeners.stream().filter(l -> l.getClass().getName().startsWith("in.apnidukan.salon."))
                        .forEach(l -> l.accountDeleted(venu, CLOCK.instant())));
        assertThat(count("loyalty_visits WHERE who = 'U" + venu + "'")).isZero();
        assertThat(count("loyalty_rewards WHERE who = 'U" + venu + "'")).isZero();
        assertThat(count("user_birthdays WHERE user_id = '" + venu + "'")).isZero();
    }

    // ---------- helpers ----------

    /** The salon's loyalty_settings.expired_before (F1), or null. */
    private Instant expiredBefore() {
        Timestamp t = jdbc.queryForObject("SELECT expired_before FROM loyalty_settings WHERE shop_id = ?",
                Timestamp.class, salon);
        return t == null ? null : t.toInstant();
    }

    private void setSettings(Instant proFrom, Instant proUntil, Instant expiredBefore) {
        jdbc.update("UPDATE loyalty_settings SET pro_from = ?, pro_until = ?, expired_before = ? WHERE shop_id = ?",
                Timestamp.from(proFrom), proUntil == null ? null : Timestamp.from(proUntil),
                expiredBefore == null ? null : Timestamp.from(expiredBefore), salon);
    }

    /** G6: the free times and rewardToShow, read only, in the state the database is in now. */
    private void assertSameAnswer(String who, boolean shown) {
        boolean freeTimes = loyalty.forFreeTimes(salon, who, NOW).reward().isPresent();
        assertThat(loyalty.rewardToShow(salon, who, NOW).isPresent()).isEqualTo(freeTimes);
        assertThat(freeTimes).as(jdbc.queryForMap("SELECT pro_from, pro_until, expired_before FROM loyalty_settings "
                + "WHERE shop_id = ?", salon).toString()).isEqualTo(shown);
    }

    /** The visits the count reads (Loyalty.count: those after the latest reward). */
    private int sinceLastReward(String who) {
        return loyaltyStore.visitsAfter(salon, who, loyaltyStore.lastEarned(salon, who), 50).size();
    }

    /** A walk-in with the number, started at {@code at}, completed by the automatic end and read by LoyaltyJob. */
    private void done(String phone, Instant at) {
        CLOCK.set(at);
        Reply r = walkIn(phone, ravi, List.of(haircut), null);
        assertThat(r.status()).as(r.text()).isBetween(200, 201);
        finish(at);
    }

    /** Whatever started at {@code at} has ended (an hour on), and LoyaltyJob reads it (a minute or two later). */
    private void finish(Instant at) {
        CLOCK.set(at.plus(Duration.ofMinutes(61)));
        autoEnd.runOnce();
        CLOCK.set(at.plus(Duration.ofMinutes(63)));
        loyaltyJob.runOnce();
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

    /** A visit counted for the number (or a 'U' + id customer) on that day, written directly. */
    private void counted(String phone, Instant at) {
        jdbc.update("INSERT INTO loyalty_settings (shop_id, pro_from, updated_at) VALUES (?, ?, now()) "
                + "ON CONFLICT (shop_id) DO NOTHING", salon, Timestamp.from(NOW.minus(Duration.ofDays(60))));
        jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), salon, phone.startsWith("U") ? phone : "P" + phone,
                LocalDateTime.ofInstant(at, INDIA).toLocalDate(),
                Timestamp.from(at));
    }

    /** An earned reward for the number, written directly (its visits counted before). */
    private void earnedReward(String phone, int percent) {
        for (int i = 0; i < 5; i++) {
            counted(phone, NOW.minus(Duration.ofDays(20 - i)));
        }
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) "
                + "VALUES (?, ?, ?, ?, 'EARNED', ?)", UUID.randomUUID(), salon, "P" + phone, percent,
                Timestamp.from(NOW.minus(Duration.ofDays(16))));
    }

    /** A reward used on a completed walk-in of {@code name} at {@code at}, with Ravi, written directly. */
    private void usedReward(String name, Instant at) {
        UUID visit = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, ?, 'COMPLETED', ?, ?, ?)",
                visit, salon, ravi, name, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), owner,
                Timestamp.from(at), Timestamp.from(at));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at, appointment_id, "
                        + "off_paise, staff_id, used_at) VALUES (?, ?, ?, 50, 'USED', ?, ?, 7500, ?, ?)", UUID.randomUUID(),
                salon, "P98480" + String.format("%05d", ++phones), Timestamp.from(at.minus(Duration.ofDays(1))), visit,
                ravi, Timestamp.from(at.plus(Duration.ofMinutes(30))));
    }

    private Map<String, Object> number(String phone) {
        Reply r = post("/salon/loyalty/number", Map.of("phone", phone), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return map(r.body());
    }

    private Reply walkIn(String phone, UUID barber, List<UUID> services, Instant startAt) {
        return walkIn(phone, barber, services, startAt, null);
    }

    private Reply walkIn(String phone, UUID barber, List<UUID> services, Instant startAt, Long expected) {
        Map<String, Object> body = new HashMap<>();
        body.put("serviceIds", services);
        body.put("staffId", barber.toString());
        body.put("phone", phone);
        body.put("name", "Venu");
        if (startAt != null) {
            body.put("startAt", startAt.toString());
        }
        if (expected != null) {
            body.put("expectedPricePaise", expected);
        }
        return call(HttpMethod.POST, "/salon/walk-ins", body, owner, UUID.randomUUID());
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

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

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

    private record Reply(int status, Object body, String text) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
