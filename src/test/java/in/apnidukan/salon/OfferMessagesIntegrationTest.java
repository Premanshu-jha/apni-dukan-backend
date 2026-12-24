package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.OfferMessageJob;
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
import java.time.LocalDate;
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
 * When an offer's message goes and to whom (V283), end to end against real Postgres: 9:00 to 20:35, at most one a week
 * from a salon to a person, everything checked again as it goes, and a big salon's in slices.
 *
 * "Now" is Thursday 10 Dec 2026, 10:00 in India. The salon is open every day 10:00-21:00; Raju does its haircut (₹200)
 * and beard trim (₹100), at these prices since 1 September.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, OfferMessagesIntegrationTest.Fakes.class})
class OfferMessagesIntegrationTest {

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

        /** Payments are set up, so a salon whose subscription lapsed takes no bookings. */
        @Bean
        @Primary
        in.apnidukan.common.context.PaymentsReady paymentsReady() {
            return () -> true;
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
    @Autowired in.apnidukan.salon.repo.OfferMessageStore messages;
    @Autowired List<in.apnidukan.common.context.AccountDeletionListener> deletions;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired OfferMessageJob job;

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

    // ---------- when ----------

    @Test
    void inTheDayItGoesWithinTheMinuteAndOnlyOnceAWeek() {
        UUID asha = person();
        completedVisit(asha);
        Map<String, Object> first = offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null);
        Object plan = field(preview(first), "message");
        assertThat(field(plan, "goes")).isEqualTo(true);
        assertThat(field(plan, "now")).isEqualTo(true);
        assertThat(field(plan, "at")).isEqualTo(NOW.toString());
        assertThat(field(plan, "customers")).isEqualTo(few());
        assertThat(((Map<?, ?>) plan).containsKey("alreadyHad")).isFalse();
        assertThat(field(plan, "afterAnother")).isEqualTo(false);
        assertThat(field(plan, "why")).isNull();
        Reply published = publish(first);
        assertThat(field(published.body(), "message")).isEqualTo(message("WAITING", NOW, 1));
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER'")).isZero();
        CLOCK.advance(Duration.ofSeconds(20));
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(job.runOnce()).isZero();
        assertThat(field(listed(offerId(published)), "message"))
                .isEqualTo(message("SENT", NOW.plusSeconds(20), 1));

        // Another offer in the same week: she had one; somebody new gets it
        Map<String, Object> second = offer(20, List.of(beard), "2026-12-17", "2026-12-31", null, null);
        CLOCK.set(at("2026-12-16T20:00"));
        plan = field(preview(second), "message");
        assertThat(messages.counts(salon, LocalDate.of(2026, 12, 16)).turn()).isZero();
        assertThat(field(plan, "goes")).as("not told that nobody can get it").isEqualTo(true);
        assertThat(field(plan, "why")).isNull();
        assertThat(field(plan, "customers")).isEqualTo(few());
        visitOf(person(), at("2026-10-06T12:00"));
        plan = field(preview(second), "message");
        assertThat(field(plan, "goes")).isEqualTo(true);
        assertThat(field(plan, "customers")).isEqualTo(few());
        // Seven days later (counted in India days: earlier in the day too) it is her turn again
        CLOCK.set(at("2026-12-17T09:00"));
        assertThat(messages.counts(salon, LocalDate.of(2026, 12, 17)).turn()).isEqualTo(2);
        publish(second);
        assertThat(job.runOnce()).isEqualTo(2);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER' AND user_id = '" + asha + "'")).isEqualTo(2);
        assertThat(count("salon_message_turns WHERE last_on <> '2026-12-17'")).isZero();
    }

    @Test
    void lateOnesWaitForNineAndEndingOneFirstUsesUpNobodysWeek() {
        UUID asha = person();
        completedVisit(asha);
        Map<String, Object> body = offer(20, List.of(haircut), "2026-12-10", "2026-12-12", null, null);
        CLOCK.set(at("2026-12-10T08:59"));
        assertThat(field(field(preview(body), "message"), "at")).isEqualTo(at("2026-12-10T09:00").toString());
        CLOCK.set(at("2026-12-10T20:34"));
        assertThat(field(field(preview(body), "message"), "now")).isEqualTo(true);
        CLOCK.set(at("2026-12-10T20:35"));
        Object plan = field(preview(body), "message");
        assertThat(field(plan, "goes")).isEqualTo(true);
        assertThat(field(plan, "now")).isEqualTo(false);
        Reply held = publish(body);
        assertThat(field(held.body(), "message")).isEqualTo(message("WAITING", at("2026-12-11T09:00"), 1));
        assertThat(field(held.body(), "notified")).isEqualTo(0);
        assertThat(job.runOnce()).isZero();

        Reply ended = post("/salon/offers/" + offerId(held) + "/end", Map.of(), owner);
        assertThat(field(ended.body(), "message")).isEqualTo(message("NONE", null, 0));
        assertThat(field(ended.body(), "notified")).isEqualTo(0);
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isZero();
        assertThat(count("salon_message_turns")).isZero();

        CLOCK.set(at("2026-12-10T21:30"));
        Reply again = publish(offer(25, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        CLOCK.set(at("2026-12-11T08:59"));
        assertThat(job.runOnce()).isZero();
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(field(listed(offerId(again)), "message")).isEqualTo(message("SENT", at("2026-12-11T09:00"), 1));
    }

    @Test
    void noMessageWhenItIsOverBeforeNineOrThereIsNobody() {
        CLOCK.set(at("2026-12-10T20:40"));
        Map<String, Object> tonight = offer(20, List.of(haircut), "2026-12-10", "2026-12-10", null, null);
        assertThat(field(field(preview(tonight), "message"), "why")).isEqualTo("OVER_BEFORE");
        assertThat(field(field(preview(offer(20, List.of(haircut), "2026-12-10", "2026-12-11", null, null)),
                "message"), "why")).isEqualTo("NO_CUSTOMERS");
        completedVisit(person());
        CLOCK.set(at("2026-12-10T20:40"));
        Reply published = publish(tonight);
        assertThat(published.status()).as(published.text()).isEqualTo(201);
        assertThat(field(published.body(), "message")).isEqualTo(message("NONE", null, 0));
        assertThat(count("salon_offer_messages")).isZero();
        // Nothing lower: that is why, whatever the hour
        CLOCK.set(at("2026-12-11T10:00"));
        assertThat(field(field(preview(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null)),
                "message"), "why")).isEqualTo("NOTHING_LOWER");
    }

    // ---------- checked again as it goes ----------

    @Test
    void everythingIsCheckedAgainAsItGoes() {
        UUID asha = person();
        completedVisit(asha);
        // Suspended meanwhile
        heldAndRun(() -> jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon), 0);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        // Nobody does the haircut any more
        heldAndRun(() -> skills(List.of(beard)), 0);
        skills(List.of(haircut, beard));
        // She stopped the salon
        heldAndRun(() -> put("/salons/" + salon + "/messages", Map.of("on", false), asha), 0);
        put("/salons/" + salon + "/messages", Map.of("on", true), asha);
        assertThat(count("salon_message_turns")).as("nobody's week was used").isZero();
        assertThat(count("salon_offers WHERE notified <> 0")).isZero();
        // As it was: it goes
        heldAndRun(() -> { }, 1);
        // His list price fell to the offer price: nothing is lower
        jdbc.update("DELETE FROM salon_message_turns");
        heldAndRun(() -> edit(haircut, Map.of("pricePaise", 15000)), 0);
        assertThat(count("salon_message_turns")).isZero();
    }

    @Test
    void aFullOfferTellsNobodyAndAPausedSalonsWaits() {
        UUID asha = person();
        completedVisit(asha);
        UUID ben = person();
        CLOCK.set(at("2026-12-10T21:30"));
        // One haircut fits in it, and Ben books it
        Reply small = publish(offer(20, List.of(haircut), "2026-12-12", "2026-12-12", "11:00", "11:15"));
        assertThat(field(field(small.body(), "message"), "state")).isEqualTo("WAITING");
        Reply booked = book(ben, at("2026-12-12T11:00"), haircut);
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isZero();
        assertThat(field(listed(offerId(small)), "message")).isEqualTo(message("NONE", null, 0));

        Reply paused = publish(offer(20, List.of(beard), "2026-12-11", "2026-12-13", null, null));
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, ?)",
                salon, Timestamp.from(at("2026-12-11T21:00")), owner, Timestamp.from(CLOCK.instant()));
        assertThat(job.runOnce()).isZero();
        assertThat(field(listed(offerId(paused)), "message")).isEqualTo(message("WAITING", at("2026-12-12T09:00"), 1));
        CLOCK.set(at("2026-12-12T09:00"));
        assertThat(job.runOnce()).isEqualTo(1);
    }

    @Test
    void aSalonThatTakesNoBookingsTellsNobodyAndOneFullOnlyInsideTheWindowDoes() {
        completedVisit(person());
        heldAndRun(() -> jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, "
                + "updated_at) VALUES (?, ?, ?, ?, ?)", salon, Timestamp.from(SEPTEMBER), Timestamp.from(NOW),
                Timestamp.from(SEPTEMBER), Timestamp.from(SEPTEMBER)), 0);
        jdbc.update("DELETE FROM salon_subscriptions");
        assertThat(count("salon_message_turns")).isZero();

        // Raju's next 8 days are full: an offer that ends inside them has no time, one that goes on after them has
        for (String last : List.of("2026-12-17", "2026-12-31")) {
            CLOCK.set(at("2026-12-10T21:30"));
            Reply held = publish(offer(20, List.of(haircut), "2026-12-11", last, null, null));
            assertThat(field(field(held.body(), "message"), "state")).isEqualTo("WAITING");
            for (int day = 11; day <= 19; day++) {
                busy(at("2026-12-" + day + "T10:00"), at("2026-12-" + day + "T21:00"));
            }
            CLOCK.set(at("2026-12-11T09:00"));
            assertThat(job.runOnce()).as(last).isEqualTo(last.endsWith("31") ? 1 : 0);
            assertThat(field(field(listed(offerId(held)), "message"), "state")).isEqualTo(last.endsWith("31") ? "SENT" : "NONE");
            jdbc.update("DELETE FROM appointments WHERE kind = 'BLOCK'");
            forgetOffers();
        }
    }

    // ---------- what the owner is told ----------

    @Test
    void theOwnerReadsTheSameWhetherSomebodyStoppedOrNot() {
        Map<String, Object> body = offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null);
        assertThat(field(field(preview(body), "message"), "why")).isEqualTo("NO_CUSTOMERS");
        // Kiran is the only one who came through the app
        UUID kiran = person();
        visitOf(kiran, at("2026-12-09T12:00"));
        Object before = preview(body);
        assertThat(field(before, "customers")).as("older apps").isEqualTo(0);
        put("/salons/" + salon + "/messages", Map.of("on", false), kiran);
        assertThat(preview(body)).as("not that nobody takes them").isEqualTo(before);
        put("/salons/" + salon + "/messages", Map.of("on", true), kiran);
        put("/me/salon-preferences", Map.of("salonOffers", false), kiran);
        assertThat(preview(body)).isEqualTo(before);
        Reply published = publish(body);
        assertThat(field(published.body(), "message")).isEqualTo(message("WAITING", NOW, 0));
        assertThat(job.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER'")).isZero();
        Object sent = listed(offerId(published));
        assertThat(field(sent, "message")).as("as for 1 to 4").isEqualTo(message("SENT", NOW, 0));
        assertThat(field(sent, "notified")).isEqualTo(0);
    }

    /** Everything the owner reads of one offer and of the next one in the same week, as it came. */
    private record Read(String preview, String published, String waiting, String sent, String previewAgain,
                        String publishedAgain, String sentAgain) {

        /** Without the totals. */
        Read withoutTotals() {
            return new Read(plain(preview), plain(published), plain(waiting), plain(sent), plain(previewAgain),
                    plain(publishedAgain), plain(sentAgain));
        }

        private static String plain(String text) {
            return text.replaceAll("\"customers\":(\\{[^}]*}|\\d+)", "\"customers\":_")
                    .replaceAll("\"notified\":\\d+", "\"notified\":_");
        }
    }

    /** The owner's week. {@code had}: these had one two days ago already. */
    private Read week(List<UUID> had) {
        forgetOffers();
        for (UUID who : had) {
            jdbc.update("INSERT INTO salon_message_turns (shop_id, user_id, last_on) VALUES (?, ?, '2026-12-08')", salon, who);
        }
        CLOCK.set(at("2026-12-10T21:30"));
        Map<String, Object> first = offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null);
        Map<String, Object> next = offer(20, List.of(beard), "2026-12-12", "2026-12-13", null, null);
        String preview = post("/salon/offers/preview", first, owner).text();
        Reply published = publish(first);
        String waiting = get("/salon/offers", owner).text();
        CLOCK.set(at("2026-12-11T09:00"));
        job.runOnce();
        String sent = get("/salon/offers", owner).text();
        allSent();
        CLOCK.advance(Duration.ofHours(1));
        String previewAgain = post("/salon/offers/preview", next, owner).text();
        Reply publishedAgain = publish(next);
        job.runOnce();
        String sentAgain = get("/salon/offers", owner).text();
        String one = offerId(published).toString();
        String two = offerId(publishedAgain).toString();
        return new Read(preview, published.text().replace(one, "1"), waiting.replace(one, "1"), sent.replace(one, "1"),
                previewAgain, publishedAgain.text().replace(two, "2"), sentAgain.replace(one, "1").replace(two, "2"));
    }

    private void takesOffers(UUID who, boolean messages, boolean offers) {
        assertThat(messages(who, messages).status()).isEqualTo(200);
        assertThat(put("/me/salon-preferences", Map.of("salonOffers", offers), who).status()).isEqualTo(200);
    }

    private Reply messages(UUID who, boolean on) {
        return put("/salons/" + salon + "/messages", Map.of("on", on), who);
    }

    @Test
    void theOwnersWeekReadsTheSameWithAndWithoutTheOnePersonsStop() {
        // His only app customer
        UUID kiran = person();
        visitOf(kiran, at("2026-12-09T12:00"));
        Read takes = week(List.of());
        assertThat(count("notification_jobs WHERE user_id = '" + kiran + "'")).as("told once").isEqualTo(1);
        assertThat(takes.preview()).contains("\"goes\":true").contains("\"fewerThan5\":true");
        assertThat(takes.previewAgain()).contains("\"goes\":true").contains("\"fewerThan5\":true");
        takesOffers(kiran, false, true);
        assertThat(week(List.of())).isEqualTo(takes);
        assertThat(count("notification_jobs")).isZero();
        takesOffers(kiran, true, false);
        assertThat(week(List.of())).as("switched off for every salon").isEqualTo(takes);
        takesOffers(kiran, true, true);

        // Kiran, named in New on Clozest, beside 80 who all had one this week
        List<UUID> others = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            others.add(person());
            visitOf(others.get(i), at("2026-10-01T10:00").minus(Duration.ofHours(i)));
        }
        takes = week(others);
        assertThat(count("notification_jobs WHERE user_id = '" + kiran + "'")).isEqualTo(1);
        assertThat(count("notification_jobs")).isEqualTo(1);
        takesOffers(kiran, false, true);
        assertThat(week(others)).isEqualTo(takes);
        assertThat(count("notification_jobs")).isZero();
    }

    @Test
    void withFiveOnlyTheTotalChangesWhenOneStops() {
        List<UUID> five = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            five.add(person());
            visitOf(five.get(i), at("2026-10-01T10:00").minus(Duration.ofHours(i)));
        }
        Read takes = week(List.of());
        takesOffers(five.get(0), false, true);
        Read stopped = week(List.of());
        // Once it went, and of the next one, he reads the same
        assertThat(stopped.previewAgain()).isEqualTo(takes.previewAgain());
        assertThat(stopped.publishedAgain()).isEqualTo(takes.publishedAgain());
        // Before: 5, then "fewer than 5" (the known limit: at the edge of a step one person still shows); nothing else
        // differs
        assertThat(takes.waiting()).contains("\"count\":5");
        assertThat(stopped.waiting()).doesNotContain("\"count\":5");
        assertThat(stopped.withoutTotals()).isEqualTo(takes.withoutTotals());
    }

    @Test
    void amongThirtyFourTheOwnersWeekReadsTheSameWithAndWithoutOnePersonsStop() {
        List<UUID> all = visitors(34);
        Read takes = week(List.of());
        assertThat(count("(SELECT DISTINCT user_id FROM notification_jobs WHERE type = 'BOOKING_OFFER') x"))
                .as("everybody got it").isEqualTo(34);
        for (String read : List.of(takes.preview(), takes.published(), takes.waiting(), takes.sent())) {
            assertThat(read).as("before, waiting and sent")
                    .contains("\"customers\":{\"count\":30,\"fewerThan5\":false}").doesNotContain("\":34");
        }
        assertThat(takes.sent()).as("older apps").contains("\"notified\":30");
        takesOffers(all.get(7), false, true);
        assertThat(week(List.of())).as("stopped the salon").isEqualTo(takes);
        assertThat(count("(SELECT DISTINCT user_id FROM notification_jobs WHERE type = 'BOOKING_OFFER') x"))
                .isEqualTo(33);
        takesOffers(all.get(7), true, false);
        assertThat(week(List.of())).as("switched off for every salon").isEqualTo(takes);
    }

    @Test
    void theTotalsStepAtFiveTenAndEveryTenBeforeAndAfterItGoes() {
        List<UUID> all = new ArrayList<>();
        Map<Integer, Integer> steps = new java.util.TreeMap<>(Map.of(4, 0, 5, 5, 9, 5, 10, 10, 19, 10, 20, 20));
        steps.forEach((people, shown) -> {
            all.addAll(visitors(people - all.size()));
            assertThat(told(people)).as("%d customers", people).isEqualTo(shown);
        });
        // One of 20 stops: the known limit, at the edge of a step. A second one: nothing to see
        takesOffers(all.get(0), false, true);
        assertThat(told(19)).isEqualTo(10);
        takesOffers(all.get(1), false, true);
        assertThat(told(18)).isEqualTo(10);
    }

    /** What the owner is told of an offer going now to this many: the same before and after (0: no number). */
    private int told(int people) {
        forgetOffers();
        CLOCK.set(NOW);
        Map<String, Object> body = offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null);
        Object preview = preview(body);
        int shown = (Integer) field(preview, "customers");
        Object number = shown == 0 ? few() : number(shown);
        assertThat(field(field(preview, "message"), "customers")).isEqualTo(number);
        Reply published = publish(body);
        for (Object offer : List.of(published.body(), listed(offerId(published)))) {
            assertThat(field(offer, "notified")).as("waiting").isEqualTo(shown);
            assertThat(field(field(offer, "message"), "customers")).isEqualTo(number);
        }
        assertThat(job.runOnce()).as("really sent").isEqualTo(people);
        allSent();
        Object sent = listed(offerId(published));
        assertThat(field(sent, "message")).isEqualTo(message("SENT", NOW, shown));
        assertThat(field(sent, "notified")).isEqualTo(shown);
        return shown;
    }

    /** New customers who came once each, booked in the app. */
    private List<UUID> visitors(int many) {
        List<UUID> out = new ArrayList<>();
        for (int i = 0; i < many; i++) {
            UUID who = person();
            visitOf(who, at("2026-10-01T10:00").minus(Duration.ofHours(phones)));
            out.add(who);
        }
        return out;
    }

    @Test
    void anOfferThatFailedDoesntHoldTheSalonsNextOne() {
        completedVisit(person());
        CLOCK.set(at("2026-12-10T21:30"));
        UUID first = offerId(publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null)));
        CLOCK.advance(Duration.ofMinutes(1));
        UUID second = offerId(publish(offer(20, List.of(beard), "2026-12-11", "2026-12-12", null, null)));
        Instant nine = at("2026-12-11T09:00");
        assertThat(messages.due(nine, 10).get(0).offerId()).isEqualTo(first);
        messages.postpone(first, nine.plus(Duration.ofMinutes(10)));   // what the job does after a failure
        CLOCK.set(nine);
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(field(listed(second), "message")).isEqualTo(message("SENT", nine, 1));
        // One that is done isn't made due again
        messages.postpone(second, nine);
        assertThat(count("salon_offer_messages WHERE offer_id = '" + second + "' AND due_at IS NOT NULL")).isZero();
    }

    @Test
    void anOfferFromBeforeMessagesWereNotedWasSentWhenItWasPublished() {
        for (int told : new int[] {0, 3, 6, 34}) {
            int shown = told == 34 ? 30 : told == 6 ? 5 : 0;
            UUID old = UUID.randomUUID();
            jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                    + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-01', '2026-12-02', ?, ?, ?)", old, salon,
                    told, owner, Timestamp.from(SEPTEMBER));
            assertThat(field(listed(old), "message")).as("told " + told)
                    .isEqualTo(told == 0 ? message("NONE", null, 0) : message("SENT", SEPTEMBER, shown));
            assertThat(field(listed(old), "notified")).isEqualTo(shown);
        }
    }

    // ---------- two offers, and pauses ----------

    @Test
    void aSecondOffersMessageWaitsBehindTheFirstAndGoesWhenThatIsDropped() {
        UUID asha = person();
        completedVisit(asha);
        Map<String, Object> other = offer(20, List.of(beard), "2026-12-11", "2026-12-13", null, null);
        Instant nine = at("2026-12-11T09:00");
        for (boolean dropped : new boolean[] {true, false}) {
            CLOCK.set(at("2026-12-10T21:30"));
            Reply first = publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
            CLOCK.advance(Duration.ofMinutes(1));
            Object plan = field(preview(other), "message");
            assertThat(field(plan, "goes")).isEqualTo(true);
            assertThat(field(plan, "afterAnother")).isEqualTo(true);
            assertThat(field(plan, "customers")).isNull();
            Reply second = publish(other);
            assertThat(field(second.body(), "message")).isEqualTo(behind(nine));
            assertThat(field(listed(offerId(second)), "message")).isEqualTo(behind(nine));
            assertThat(field(listed(offerId(first)), "message")).isEqualTo(message("WAITING", nine, 1));
            if (dropped) {
                skills(List.of(beard));   // nobody does the haircut any more
            }
            CLOCK.set(nine);
            int told = job.runOnce();
            assertThat(told).isEqualTo(dropped ? 0 : 1);
            assertThat(told + job.runOnce()).as("once in the week, whichever goes").isEqualTo(1);
            assertThat(field(listed(offerId(first)), "message")).isEqualTo(dropped ? message("NONE", null, 0)
                    : message("SENT", nine, 1));
            assertThat(field(listed(offerId(second)), "message")).isEqualTo(message("SENT", nine, 1));
            assertThat(jdbc.queryForList("SELECT ref_id FROM notification_jobs WHERE type = 'BOOKING_OFFER' AND user_id = ?",
                    UUID.class, asha)).containsExactly(offerId(dropped ? second : first));
            skills(List.of(haircut, beard));
            forgetOffers();
        }
    }

    @Test
    void resumingEarlySendsTheMessageThatWaitedForThePause() {
        completedVisit(person());
        // Paused for longer than the offer lasts: no message, unless he resumes before
        UUID offer = heldThenPaused("2026-12-13", "2026-12-15T00:00");
        assertThat(field(listed(offer), "message")).isEqualTo(message("NONE", null, 0));
        CLOCK.set(at("2026-12-11T10:00"));
        assertThat(post("/salon/resume", Map.of(), owner).status()).isEqualTo(200);
        assertThat(field(listed(offer), "message")).isEqualTo(message("WAITING", at("2026-12-11T10:00"), 1));
        assertThat(job.runOnce()).isEqualTo(1);
        forgetOffers();

        // In the evening: at 9:00
        offer = heldThenPaused("2026-12-13", "2026-12-13T00:00");
        assertThat(field(listed(offer), "message")).isEqualTo(message("WAITING", at("2026-12-13T09:00"), 1));
        CLOCK.set(at("2026-12-11T20:40"));
        post("/salon/resume", Map.of(), owner);
        assertThat(field(listed(offer), "message")).isEqualTo(message("WAITING", at("2026-12-12T09:00"), 1));
        forgetOffers();

        // Over by the next 9:00: dropped at once
        offer = heldThenPaused("2026-12-11", "2026-12-13T00:00");
        CLOCK.set(at("2026-12-11T20:40"));
        post("/salon/resume", Map.of(), owner);
        assertThat(field(listed(offer), "message")).isEqualTo(message("NONE", null, 0));
        assertThat(count("salon_offer_messages WHERE due_at IS NOT NULL")).isZero();
        forgetOffers();

        // A shorter pause instead of the long one; a longer one moves nothing
        offer = heldThenPaused("2026-12-13", "2026-12-13T00:00");
        post("/salon/pause", Map.of("until", at("2026-12-12T00:00").toString()), owner);
        assertThat(field(listed(offer), "message")).isEqualTo(message("WAITING", at("2026-12-12T09:00"), 1));
        post("/salon/pause", Map.of("until", at("2026-12-20T00:00").toString()), owner);
        assertThat(field(listed(offer), "message")).isEqualTo(message("WAITING", at("2026-12-12T09:00"), 1));
    }

    /** Held for 9:00 on the 11th, when the salon has been paused: put off until after the pause. */
    private UUID heldThenPaused(String lastDay, String pausedUntil) {
        CLOCK.set(at("2026-12-10T21:30"));
        jdbc.update("DELETE FROM salon_pauses");
        UUID offer = offerId(publish(offer(20, List.of(haircut), "2026-12-11", lastDay, null, null)));
        Reply paused = post("/salon/pause", Map.of("until", at(pausedUntil).toString()), owner);
        assertThat(paused.status()).as(paused.text()).isEqualTo(200);
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isZero();
        return offer;
    }

    /** As if none was ever published: an earlier offer's price would count as the lowest. */
    private void forgetOffers() {
        for (String table : List.of("notification_jobs", "salon_message_turns", "salon_offer_messages",
                "salon_offer_services", "salon_offer_prices", "salon_offers")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    @Test
    void whoCouldGetItIsCountedForTheDayAfterThePause() {
        completedVisit(person());
        publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(job.runOnce()).isEqualTo(1);
        CLOCK.set(at("2026-12-13T10:00"));
        post("/salon/pause", Map.of("until", at("2026-12-19T00:00").toString()), owner);
        Map<String, Object> after = offer(20, List.of(beard), "2026-12-19", "2026-12-20", null, null);
        Object plan = field(preview(after), "message");
        assertThat(field(plan, "why")).as("on the 19th everybody can get one again").isNull();
        assertThat(field(plan, "at")).isEqualTo(at("2026-12-19T09:00").toString());
        Reply published = publish(after);
        assertThat(field(published.body(), "message")).isEqualTo(message("WAITING", at("2026-12-19T09:00"), 1));
        CLOCK.set(at("2026-12-19T09:00"));
        assertThat(job.runOnce()).isEqualTo(1);
    }

    // ---------- many ----------

    @Test
    void aBigSalonsGoesInRoundsToEachOnceAndStopsWhereItIsEnded() throws Exception {
        for (int i = 0; i < 650; i++) {
            visitOf(person(), at("2026-10-01T10:00").minus(Duration.ofHours(i)));
        }
        Reply published = publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(field(field(published.body(), "message"), "customers")).isEqualTo(number(650));
        assertThat(field(published.body(), "notified")).as("older apps: it goes now").isEqualTo(650);
        // Two servers at the same moment (a lease that ran out): nobody gets two
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = two.submit(job::runOnce);
            Future<Integer> b = two.submit(job::runOnce);
            assertThat(a.get() + b.get()).isBetween(600, 650);
        } finally {
            two.shutdownNow();
        }
        allSent();
        job.runOnce();
        allSent();
        assertThat(count("(SELECT DISTINCT user_id FROM notification_jobs WHERE type = 'BOOKING_OFFER') x"))
                .isEqualTo(650);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_OFFER' AND channel = 'PUSH'")).isEqualTo(650);

        // One server: 600 a round; ended after the first
        CLOCK.advance(Duration.ofDays(7));
        Reply next = publish(offer(20, List.of(beard), "2026-12-18", "2026-12-19", null, null));
        assertThat(job.runOnce()).isEqualTo(600);
        assertThat(field(field(listed(offerId(next)), "message"), "customers")).isEqualTo(number(600));
        assertThat(job.runOnce()).as("600 are still waiting to be sent").isZero();
        Reply ended = post("/salon/offers/" + offerId(next) + "/end", Map.of(), owner);
        assertThat(field(ended.body(), "notified")).isEqualTo(600);
        assertThat(field(field(ended.body(), "message"), "state")).isEqualTo("SENT");
        assertThat(job.runOnce()).isZero();
        assertThat(count("salon_message_turns WHERE last_on = '2026-12-17'")).isEqualTo(600);
    }

    @Test
    void nothingIsQueuedWhileSixHundredOffersWaitToBeSent() {
        UUID asha = person();
        completedVisit(asha);
        visitOf(person(), at("2026-10-06T12:00"));
        publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        waitingOffers(asha, 600);
        assertThat(job.runOnce()).as("the push service is slow").isZero();
        // The messages about her booking wait in the same table: those that go make no room for offers
        assertThat(jdbc.update("UPDATE notification_jobs SET status = 'SENT', finished_at = now() "
                + "WHERE type <> 'BOOKING_OFFER' AND status = 'PENDING'")).isPositive();
        assertThat(job.runOnce()).as("600 offers still wait").isZero();
        // One offer goes (named by its type: any row would do for the database, and it may pick a booking's)
        assertThat(jdbc.update("UPDATE notification_jobs SET status = 'SENT', finished_at = now() WHERE id = (SELECT id "
                + "FROM notification_jobs WHERE type = 'BOOKING_OFFER' AND status = 'PENDING' ORDER BY id LIMIT 1)"))
                .isEqualTo(1);
        assertThat(job.runOnce()).as("only what is missing to 600").isEqualTo(1);
        allSent();
        assertThat(job.runOnce()).isEqualTo(1);
    }

    @Test
    void salonsTakeTurnsFromRoundToRound() {
        List<UUID> offers = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            UUID shop = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, longitude, "
                    + "status, ever_approved, type, version, created_at, updated_at) VALUES (?, 'Salon', 'Owner', 'Shop 5', "
                    + "'Kondapur', 'Hyderabad', '500084', 17.466, 78.364, 'APPROVED', true, 'SALON', 0, now(), now())", shop);
            UUID offer = UUID.randomUUID();
            jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, notified, "
                    + "created_by, created_at) VALUES (?, ?, 20, true, '2026-12-11', '2026-12-12', 0, ?, ?)", offer, shop,
                    owner, Timestamp.from(NOW.plusSeconds(i)));
            messages.add(offer, shop, NOW.minusSeconds(100 - i));
            offers.add(offer);
        }
        assertThat(order()).isEqualTo(offers);
        // The first two had their share of a round: the third is next, then the one served longest ago
        messages.told(offers.get(0), 200, NOW);
        messages.told(offers.get(1), 200, NOW.plusSeconds(20));
        assertThat(order()).containsExactly(offers.get(2), offers.get(0), offers.get(1));
        messages.told(offers.get(2), 200, NOW.plusSeconds(40));
        messages.told(offers.get(0), 200, NOW.plusSeconds(60));
        assertThat(order()).containsExactly(offers.get(1), offers.get(2), offers.get(0));
    }

    private List<UUID> order() {
        return messages.due(NOW, 10).stream().map(in.apnidukan.salon.repo.OfferMessageStore.Due::offerId).toList();
    }

    @Test
    void anAccountDeletedAtThatMomentLeavesNoTurnBehind() throws Exception {
        UUID asha = person();
        UUID ben = person();
        visitOf(asha, at("2026-10-05T12:00"));
        visitOf(ben, at("2026-10-06T12:00"));
        publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> round = new org.springframework.transaction.support.TransactionTemplate(transactions).execute(t -> {
                jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, asha);
                deletions.forEach(l -> l.accountDeleted(asha, CLOCK.instant()));
                jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL, email = NULL, name = NULL WHERE id = ?", asha);
                Future<Integer> f = one.submit(job::runOnce);
                // Until it waits for her row
                for (int i = 0; i < 200 && count("pg_locks WHERE NOT granted") == 0; i++) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return f;
            });
            round.get();
        } finally {
            one.shutdownNow();
        }
        assertThat(jdbc.queryForList("SELECT user_id FROM salon_message_turns", UUID.class)).containsExactly(ben);
        assertThat(jdbc.queryForList("SELECT user_id FROM notification_jobs WHERE type = 'BOOKING_OFFER'", UUID.class))
                .containsExactly(ben);
    }

    @Test
    void turnsGoWithTheAccountAndAfterTheirWeek() {
        UUID asha = person();
        UUID ben = person();
        visitOf(asha, at("2026-10-05T12:00"));
        visitOf(ben, at("2026-10-06T12:00"));
        publish(offer(20, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(job.runOnce()).isEqualTo(2);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(
                t -> deletions.forEach(l -> l.accountDeleted(asha, CLOCK.instant())));
        assertThat(count("salon_message_turns WHERE user_id = '" + asha + "'")).isZero();
        CLOCK.set(at("2026-12-16T22:00"));
        job.runOnce();
        assertThat(count("salon_message_turns")).isEqualTo(1);
        CLOCK.set(at("2026-12-17T22:00"));
        job.runOnce();
        assertThat(count("salon_message_turns")).isZero();
    }

    /** An offer published at 21:30, {@code meanwhile}, and the round at 9:00 the next day; then it is ended. */
    private void heldAndRun(Runnable meanwhile, int goes) {
        CLOCK.set(at("2026-12-10T21:30"));
        Reply held = publish(offer(25, List.of(haircut), "2026-12-11", "2026-12-12", null, null));
        assertThat(field(field(held.body(), "message"), "state")).as(held.text()).isEqualTo("WAITING");
        meanwhile.run();
        CLOCK.set(at("2026-12-11T09:00"));
        assertThat(job.runOnce()).isEqualTo(goes);
        assertThat(count("salon_offer_messages WHERE due_at IS NOT NULL")).isZero();
        jdbc.update("DELETE FROM salon_offer_messages");
        jdbc.update("DELETE FROM salon_offer_services");
        jdbc.update("DELETE FROM salon_offer_prices");
        jdbc.update("DELETE FROM salon_offers");
    }

    /** An offer's message; NONE has no number. */
    private static Map<String, Object> message(String state, Instant at, int customers) {
        Map<String, Object> m = new HashMap<>();
        m.put("state", state);
        m.put("at", at == null ? null : at.toString());
        m.put("customers", "NONE".equals(state) ? null : customers < 5 ? few() : number(customers));
        m.put("afterAnother", false);
        return m;
    }

    /** One waiting behind another offer's. */
    private static Map<String, Object> behind(Instant at) {
        Map<String, Object> m = message("NONE", at, 0);
        m.put("state", "WAITING");
        m.put("afterAnother", true);
        return m;
    }

    private static Map<String, Object> number(int count) {
        return Map.of("count", count, "fewerThan5", false);
    }

    private void allSent() {
        jdbc.update("UPDATE notification_jobs SET status = 'SENT', finished_at = now() WHERE status = 'PENDING'");
    }

    /** Offers of ours waiting to be sent, all to this person. */
    private void waitingOffers(UUID who, int many) {
        Timestamp now = Timestamp.from(CLOCK.instant());
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, ref_id, title, body, url, send_at, status, "
                + "attempts, next_try_at, created_at) SELECT gen_random_uuid(), ?, 'PUSH', 'BOOKING_OFFER', "
                + "gen_random_uuid(), 'T', 'B', '/x', ?, 'PENDING', 0, ?, ? FROM generate_series(1, ?)", who, now, now,
                now, many);
    }

    private static Map<String, Object> few() {
        Map<String, Object> m = new HashMap<>();
        m.put("count", null);
        m.put("fewerThan5", true);
        return m;
    }

    private Object listed(UUID offer) {
        return ((List<?>) get("/salon/offers", owner).body()).stream()
                .filter(o -> offer.toString().equals(field(field(o, "offer"), "id"))).findFirst().orElseThrow();
    }

    /** Raju's time blocked. */
    private void busy(Instant from, Instant to) {
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, closure_id, starts_at, ends_at, "
                + "status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BLOCK', 'CLOSED', ?, ?, ?, 'BLOCKED', ?, "
                + "now(), now())", UUID.randomUUID(), salon, raju, UUID.randomUUID(), Timestamp.from(from),
                Timestamp.from(to), owner);
    }

    /** An online booking of theirs, done. */
    private void visitOf(UUID customer, Instant at) {
        Timestamp t = Timestamp.from(at);
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'COMPLETED', ?, ?, ?)", UUID.randomUUID(),
                salon, raju, customer, String.format("OM%06d", ++phones), t,
                Timestamp.from(at.plus(Duration.ofMinutes(30))), customer, t, t);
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
