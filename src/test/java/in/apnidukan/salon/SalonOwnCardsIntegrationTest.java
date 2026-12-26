package in.apnidukan.salon;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.privacy.service.VaultCipher;
import in.apnidukan.salon.domain.CardFacts;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.service.BirthdayJob;
import in.apnidukan.salon.service.CardCheckJob;
import in.apnidukan.salon.service.CardChecker;
import in.apnidukan.salon.service.SalonCardCleanupJob;
import in.apnidukan.salon.service.VisitFollowUpJob;
import in.apnidukan.salon.service.WalkInWhatsApp;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.RecordingPushes;
import in.apnidukan.support.LockedCopies;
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
 * A salon's own cards (V290), end to end against real Postgres and Redis: what an owner may choose and on which plan, the
 * card going with a real come-back reminder and birthday wish, what the customer sees then and later, the owner's totals,
 * "Tell us", our team taking one off, and what ends them. "Now" is Wednesday 16 Dec 2026, 12:00 in India. New Look is a
 * men's salon on Grow, open every day, with a haircut every 21 days.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, RecordingPushes.class, SalonOwnCardsIntegrationTest.Fakes.class})
class SalonOwnCardsIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String VIDEO = "https://www.youtube.com/watch?v=k3XvR8mNq2s";
    static final String PLAIN = "It's been 3 weeks since your Haircut at New Look. Book your next visit in a few taps.";

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }

        /** Own words are fine here; what else becomes of them: OwnCardPicturesIntegrationTest. */
        @Bean
        CardChecker fineByMe() {
            return (second, picture, words) -> new CardChecker.Report(new CardFacts(null,
                    CardFacts.Part.clear(CardPart.WORDS)), 1, 1);
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.card-check.on", () -> "true");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired VaultCipher cipher;
    @Autowired WalkInWhatsApp queue;
    @Autowired VisitFollowUpJob followUps;
    @Autowired BirthdayJob birthdays;
    @Autowired SalonCardCleanupJob cleanup;
    @Autowired CardCheckJob checks;
    @Autowired in.apnidukan.salon.service.CardReports reports;
    @Autowired in.apnidukan.notifications.service.NotificationSendJob sender;
    @Autowired List<AccountDeletionListener> deletions;
    @Autowired PlatformTransactionManager transactions;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID ravi;
    UUID front;
    UUID inside;
    UUID asha;
    int phones;
    int visits;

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
        phones = 0;
        visits = 0;
        owner = person();
        salon = salonOf(owner, "New Look");
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        haircut = service("Haircut", 3, 21, "HAIRCUT");
        for (int day = 1; day <= 7; day++) {
            jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) "
                    + "VALUES (?, ?, ?, 0, 1440, now())", UUID.randomUUID(), salon, day);
        }
        ravi = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Ravi', true, 0, now(), now())", ravi, salon);
        front = photo(salon, "FRONT", true);
        inside = photo(salon, "INSIDE", true);
        jdbc.update("UPDATE shops SET shop_photo_file_id = ?, shown_photo_file_id = ? WHERE id = ?", front, front, salon);
        asha = customer();
    }

    // ---------- choosing ----------

    @Test
    void beforeHeChoosesThereIsNoCardAndWhatHeMayChooseIsThere() {
        UUID waiting = photo(salon, "INSIDE", false);
        Object mine = ok(get("/salon/cards", owner));
        assertThat(field(mine, "sends")).isEqualTo(true);
        assertThat(field(mine, "canChoose")).isEqualTo(true);
        assertThat(((List<?>) field(mine, "cards")).stream().map(c -> field(c, "kind") + " " + field(c, "state") + " "
                + field(c, "card") + " " + field(c, "last30Days"))).containsExactly("NEXT_VISIT NONE null null",
                "BIRTHDAY NONE null null");
        assertThat(field(mine, "prices")).as("installed apps read it").isEqualTo(List.of());
        assertThat(((List<?>) field(mine, "photos")).stream().map(p -> field(p, "fileId") + " " + field(p, "front")))
                .as("not the one our team hasn't looked at: " + waiting).containsExactly(front + " true", inside + " false");
        assertThat(field(mine, "salonKind")).isEqualTo("MEN");
        assertThat(field(mine, "services")).isEqualTo(List.of("Haircut"));
        assertThat(field(mine, "bridal")).isEqualTo(false);
    }

    @Test
    void aCardIsKeptWholeAndTheSameOneAgainChangesNothing() {
        Object saved = card(ok(save("NEXT_VISIT", poster())), "NEXT_VISIT");
        assertThat(field(saved, "state")).isEqualTo("ON");
        assertThat(field(saved, "onSince")).isEqualTo(NOW.toString());
        assertThat(field(saved, "check")).isEqualTo("OK");
        Object c = field(saved, "card");
        assertThat(field(c, "design")).isEqualTo(1);
        assertThat(field(c, "line")).isEqualTo("CHAIR");
        assertThat(field(c, "words")).isNull();
        assertThat(field(c, "photoFileId")).isEqualTo(front.toString());
        assertThat(field(c, "photoUrl").toString()).startsWith("http");
        assertThat(field(c, "madeWithAi")).isEqualTo(false);
        assertThat(field(c, "showPhone")).isEqualTo(true);
        assertThat(field(c, "link")).isNull();
        assertThat(field(saved, "last30Days").toString()).contains("shownTo={count=null, fewerThan5=true}");

        CLOCK.advance(Duration.ofDays(1));
        ok(save("NEXT_VISIT", poster()));
        assertThat(count("salon_cards")).as("a double tap").isEqualTo(1);
        // Changed while on: "On since" stays, and there is one card
        Object changed = card(ok(save("NEXT_VISIT", with(poster(), "design", 4, "madeWithAi", true))), "NEXT_VISIT");
        assertThat(field(changed, "onSince")).isEqualTo(NOW.toString());
        assertThat(field(field(changed, "card"), "line")).as("this design has no words").isNull();
        assertThat(field(field(changed, "card"), "madeWithAi")).isEqualTo(true);
        assertThat(count("salon_cards WHERE is_current")).isEqualTo(1);
        // Without a photo there is nothing to tick
        Object bare = card(ok(save("NEXT_VISIT", map("design", 2, "line", "SOON", "madeWithAi", true))), "NEXT_VISIT");
        assertThat(field(field(bare, "card"), "madeWithAi")).isEqualTo(false);
        assertThat(field(field(bare, "card"), "photoUrl")).isNull();
    }

    @Test
    void whatDoesntFitIsRefusedWithItsReason() {
        refused("NEXT_VISIT", with(poster(), "words", "Call 98480 12345", "line", null), 400, "CARD_WORDS_PHONE", null);
        refused("NEXT_VISIT", with(poster(), "words", "See newlook.com", "line", null), 400, "CARD_WORDS_LINK", null);
        refused("NEXT_VISIT", with(poster(), "words", "50% off this week", "line", null), 400, "CARD_WORDS_PRICE", null);
        refused("NEXT_VISIT", with(poster(), "words", "x".repeat(101), "line", null), 400, "VALIDATION_FAILED", "words");
        refused("NEXT_VISIT", with(poster(), "words", "Come and see"), 400, "VALIDATION_FAILED", "words");
        refused("NEXT_VISIT", with(poster(), "line", null), 400, "VALIDATION_FAILED", "line");
        refused("NEXT_VISIT", with(poster(), "line", "WARM"), 400, "VALIDATION_FAILED", "line");
        refused("NEXT_VISIT", with(poster(), "line", "RELAX"), 400, "VALIDATION_FAILED", "line");
        for (int design : new int[] {-1, 6, 10, 20, 70_000}) {
            refused("NEXT_VISIT", with(poster(), "design", design), 400, "VALIDATION_FAILED", "design");
        }
        refused("BIRTHDAY", map("design", 6, "line", "WARM", "showPhone", true), 400, "VALIDATION_FAILED", "showPhone");
        refused("BIRTHDAY", map("design", 1, "line", "WARM"), 400, "VALIDATION_FAILED", "design");
        // Another salon's photo, one our team hasn't approved, and none at all
        UUID other = salonOf(person(), "Glow");
        for (UUID photo : List.of(photo(other, "INSIDE", true), photo(salon, "INSIDE", false), UUID.randomUUID())) {
            refused("NEXT_VISIT", with(poster(), "photoFileId", photo.toString()), 400, "PHOTO_NOT_APPROVED", null);
        }
        assertThat(put("/salon/cards/OTHER", poster(), owner).status()).isEqualTo(400);
        assertThat(put("/salon/cards/NEXT_VISIT", map("line", "CHAIR"), owner).status()).as("no design").isEqualTo(400);
        assertThat(count("salon_cards")).isZero();
    }

    @Test
    void theLinesFollowTheKindOfSalonAndAreTrue() {
        kind("BEAUTY_PARLOUR", null);
        Map<String, Object> arch = map("design", 3, "photoFileId", front.toString());
        refused("NEXT_VISIT", with(arch, "line", "CHAIR"), 400, "VALIDATION_FAILED", "line");
        refused("NEXT_VISIT", with(arch, "line", "SERVICES"), 400, "VALIDATION_FAILED", "line");   // one service only
        refused("NEXT_VISIT", with(arch, "line", "BRIDAL"), 400, "VALIDATION_FAILED", "line");
        service("Facial", 0, 0, null);
        service("Bridal make-up", 5, 0, null);
        ok(save("NEXT_VISIT", with(arch, "line", "SERVICES")));
        ok(save("NEXT_VISIT", with(arch, "line", "BRIDAL")));
        assertThat(field(ok(get("/salon/cards", owner)), "services")).isEqualTo(List.of("Facial", "Haircut",
                "Bridal make-up"));
        // A spa: never the chair or the pole, whatever its level
        kind("SPA_WELLNESS", "PREMIUM");
        for (int design : new int[] {1, 2}) {
            refused("NEXT_VISIT", map("design", design, "line", "RELAX"), 400, "VALIDATION_FAILED", "design");
        }
        refused("BIRTHDAY", map("design", 8, "line", "YEAR"), 400, "VALIDATION_FAILED", "design");
        ok(save("NEXT_VISIT", map("design", 5, "line", "RELAX")));
        kind("MENS_SALON", "PREMIUM");
        assertThat(field(ok(get("/salon/cards", owner)), "salonKind")).isEqualTo("PREMIUM");
        ok(save("NEXT_VISIT", map("design", 5, "line", "APPOINT")));
    }

    @Test
    void whatAppsInstalledBeforeStillSendAndAskForIsNothing() {
        // A link on a card: none can be used, and one sent all the same is nowhere
        Reply r = post("/salon/cards/link", Map.of("link", VIDEO), owner);
        assertThat(r.status()).isEqualTo(400);
        assertThat(field(r.body(), "code")).isEqualTo("CARD_LINK");
        assertThat(field(r.body(), "details")).isEqualTo(Map.of("reason", "NOT_THIS_PAGE"));
        ok(save("BIRTHDAY", map("design", 6, "line", "WARM", "link", VIDEO)));
        Object saved = card(ok(save("NEXT_VISIT", with(poster(), "link", VIDEO, "services", List.of(haircut.toString())))), "NEXT_VISIT");
        assertThat(field(saved, "state")).isEqualTo("ON");
        assertThat(field(field(saved, "card"), "link")).isNull();
        assertThat(count("salon_cards WHERE link IS NOT NULL OR cardinality(services) > 0")).isZero();
        assertThat(count("salon_cards WHERE is_current")).isEqualTo(2);
        // "Featured nearby": nothing, and nothing is kept
        assertThat(ok(get("/featured?lat=17.465&lng=78.364&category=MENS_SALON", asha))).isEqualTo(map("ad", null, "more", false));
        assertThat(ok(get("/featured/all?lat=17.465&lng=78.364", asha))).isEqualTo(map("ads", List.of(), "asOf",
                CLOCK.instant().toString(), "more", false));
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards WHERE kind = 'NEXT_VISIT'", UUID.class);
        for (Reply gone : List.of(get("/featured/" + card, asha), post("/featured/" + card + "/report", map("reason", "NOT_RIGHT"),
                asha))) {
            assertThat(gone.status()).isEqualTo(404);
            assertThat(field(gone.body(), "code")).isEqualTo("CARD_NOT_FOUND");
        }
        assertThat(post("/featured/seen", Map.of("cards", List.of(Map.of("id", card.toString(), "what", "SHOWN"))), asha).status())
                .isEqualTo(204);
        assertThat(ok(put("/featured/hidden/" + salon, null, asha))).isEqualTo(Map.of("hidden", true));
        assertThat(ok(call(HttpMethod.DELETE, "/featured/hidden/" + salon, null, asha))).isEqualTo(Map.of("hidden", false));
        assertThat(count("salon_ad_seen")).isZero();
        assertThat(count("salon_ad_hides")).isZero();
        assertThat(get("/featured?lat=17.465&lng=78.364", null).status()).isEqualTo(401);
        // The card for new people: not a kind any more, nor from a server of the version before
        plan("PRO");
        assertThat(put("/salon/cards/NEW_PEOPLE", map("design", 20, "line", "NEW_HERE"), owner).status()).isEqualTo(400);
        assertThat(((List<?>) field(ok(get("/salon/cards", owner)), "cards")).stream().map(c -> field(c, "kind")))
                .containsExactly("NEXT_VISIT", "BIRTHDAY");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("UPDATE salon_cards SET kind = 'NEW_PEOPLE' WHERE id = ?", card))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    /** The new app doesn't ask it with the card any more: what he said before stays. */
    @Test
    void aCardSavedWithoutSayingKeepsTheNumbersSwitch() {
        ok(save("NEXT_VISIT", poster()));
        ok(save("NEXT_VISIT", map("design", 2, "line", "SOON")));
        assertThat(field(field(card(ok(get("/salon/cards", owner)), "NEXT_VISIT"), "card"), "showPhone")).isEqualTo(true);
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isEqualTo(phone(owner));
        ok(save("NEXT_VISIT", map("design", 2, "line", "CHAIR", "showPhone", false)));
        ok(save("NEXT_VISIT", map("design", 2, "line", "SOON")));
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isNull();
    }

    @Test
    void onlyTheOwnerOfThisSalon() {
        ok(save("NEXT_VISIT", poster()));
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        for (Reply r : List.of(get("/salon/cards", helper), put("/salon/cards/NEXT_VISIT", poster(), helper),
                put("/salon/cards/NEXT_VISIT/on", Map.of("on", false), helper),
                call(HttpMethod.DELETE, "/salon/cards/NEXT_VISIT", null, helper))) {
            assertThat(r.status()).isEqualTo(403);
            assertThat(field(r.body(), "code")).isEqualTo("OWNER_ONLY");
        }
        assertThat(get("/salon/cards", asha).status()).isEqualTo(404);
        assertThat(get("/salon/cards", null).status()).isEqualTo(401);
        UUID other = person();
        salonOf(other, "Glow");
        assertThat(state(ok(get("/salon/cards", other)), "NEXT_VISIT")).isEqualTo("NONE");
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("ON");
    }

    @Test
    void ofTwoPhonesAtOnceOneCardStaysWhole() throws Exception {
        for (int i = 0; i < 8; i++) {
            List<Integer> two = both(() -> save("NEXT_VISIT", poster()),
                    () -> save("NEXT_VISIT", map("design", 2, "line", "SOON", "showPhone", false)));
            assertThat(two).containsExactly(200, 200);
            Map<String, Object> row = jdbc.queryForMap("SELECT design, line, words FROM salon_cards WHERE "
                    + "is_current AND is_on");
            assertThat(row.toString()).isIn("{design=1, line=CHAIR, words=null}", "{design=2, line=SOON, words=null}");
        }
    }

    // ---------- the plan ----------

    @Test
    void onStartACardStaysSavedAndGoesAgainByItselfWithGrow() {
        ok(save("NEXT_VISIT", poster()));
        plan(null);
        Object mine = ok(get("/salon/cards", owner));
        assertThat(state(mine, "NEXT_VISIT")).isEqualTo("PLAN");
        assertThat(field(mine, "sends")).isEqualTo(false);
        assertThat(field(mine, "canChoose")).isEqualTo(false);
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isNull();
        refused("NEXT_VISIT", with(poster(), "line", "SOON"), 409, "PLAN_FEATURE", null);
        assertThat(remind(asha)).as("no reminder at all on Start").isNull();
        assertThat(count("salon_card_sends")).isZero();

        // Stopping works on any plan, turning it on doesn't
        assertThat(state(ok(turn(false)), "NEXT_VISIT")).isEqualTo("OFF");
        assertThat(field(turn(true).body(), "code")).isEqualTo("PLAN_FEATURE");
        plan("GROW");
        ok(turn(true));
        CLOCK.advance(Duration.ofDays(1));
        assertThat(remind(asha)).isNotNull();
        plan("PRO");
        CLOCK.advance(Duration.ofDays(1));
        assertThat(remind(customer())).isNotNull();
    }

    @Test
    void theStateSaysWhyACardIsNotGoingOut() {
        ok(save("NEXT_VISIT", poster()));
        ok(save("BIRTHDAY", map("design", 6, "line", "WARM")));
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(states()).containsExactly("OFF_THE_APP", "OFF_THE_APP");
        ok(save("BIRTHDAY", map("design", 6, "line", "YEAR")));   // he may still change it
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        jdbc.update("UPDATE salon_services SET return_after_days = 0");
        assertThat(states()).containsExactly("REMINDERS_OFF", "ON");
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).as("no card goes out, so no number either").isNull();
        // Never approved, no plan yet: he may choose, without a photo nobody has looked at
        plan(null);
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT', ever_approved = false WHERE id = ?", salon);
        assertThat(field(ok(get("/salon/cards", owner)), "canChoose")).isEqualTo(true);
        refused("NEXT_VISIT", poster(), 400, "PHOTO_NOT_APPROVED", null);
        ok(save("NEXT_VISIT", map("design", 2, "line", "CHAIR")));
        assertThat(states()).containsExactly("NOT_LIVE", "NOT_LIVE");
        // Taken away on any plan; there is nothing to turn on then
        call(HttpMethod.DELETE, "/salon/cards/NEXT_VISIT", null, owner);
        assertThat(states()).containsExactly("NONE", "NOT_LIVE");
        assertThat(turn(true).status()).isEqualTo(404);
    }

    // ---------- with a message ----------

    @Test
    void aReminderCarriesTheCardAsItWasAndAnOlderAppReadsTheWholeMessage() {
        jdbc.update("INSERT INTO salon_message_lines (shop_id, kind, line, updated_at) VALUES (?, 'COME_BACK', "
                + "'Ask for Ravi', now())", salon);
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        assertThat(id).isNotNull();
        Map<String, Object> job = jdbc.queryForMap("SELECT title, body, url FROM notification_jobs WHERE user_id = ?", asha);
        assertThat(job).containsEntry("title", "Time for your next Haircut?").containsEntry("body", PLAIN)
                .containsEntry("url", "/salons/" + salon + "?services=" + haircut + "&card=" + id);
        assertThat(job.get("url").toString().length()).isLessThan(300);

        Object item = messages(asha).get(0);
        assertThat(field(item, "body")).isEqualTo(PLAIN);
        Object c = field(item, "card");
        assertThat(field(c, "id")).isEqualTo(id.toString());
        assertThat(field(c, "available")).isEqualTo(true);
        assertThat(field(c, "design")).isEqualTo(1);
        assertThat(field(c, "line")).isEqualTo("CHAIR");
        assertThat(field(c, "photoUrl").toString()).contains("http");
        assertThat(field(c, "salon")).isEqualTo(Map.of("id", salon.toString(), "name", "New Look", "area", "Kondapur",
                "city", "Hyderabad"));
        Object open = ok(get("/me/cards/" + id, asha));
        assertThat(field(open, "link")).isNull();
        assertThat(field(open, "phone")).as("on the salon's page, never on a card").isNull();
        assertThat(field(open, "reported")).isEqualTo(false);
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isEqualTo(phone(owner));

        // He changes everything: hers stays as it was, but his number leaves the salon's page at once
        ok(save("NEXT_VISIT", map("design", 2, "words", "New chairs!", "photoFileId", inside.toString(), "showPhone", false)));
        assertThat(field(messages(asha).get(0), "card")).isEqualTo(c);
        Object later = ok(get("/me/cards/" + id, asha));
        assertThat(later).isEqualTo(open);
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isNull();
        // The next message has the new one
        UUID ben = customer();
        assertThat(field(ok(get("/me/cards/" + remind(ben), ben)), "words")).isEqualTo("New chairs!");

        // Stopped: words only, with his line again
        ok(turn(false));
        UUID cara = customer();
        assertThat(remind(cara)).isNull();
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE user_id = ?", String.class, cara))
                .isEqualTo(PLAIN + " Ask for Ravi");
        assertThat(((Map<?, ?>) messages(cara).get(0)).containsKey("card")).isTrue();
        assertThat(field(messages(cara).get(0), "card")).isNull();
        assertThat(field(messages(asha).get(0), "card")).as("a stopped card stays where it was sent").isEqualTo(c);
    }

    @Test
    void aWishCarriesTheBirthdayCardWithoutLinkOrNumber() {
        ok(save("NEXT_VISIT", poster()));
        ok(save("BIRTHDAY", map("design", 9, "line", "YEAR")));
        put("/me/birthday", Map.of("month", 12, "day", 16), asha);
        completedVisit(asha);
        assertThat(birthdays.runOnce()).isEqualTo(1);
        queue.runOnce();
        UUID id = cardOf(asha);
        assertThat(jdbc.queryForObject("SELECT url FROM notification_jobs WHERE user_id = ?", String.class, asha))
                .isEqualTo("/salons/" + salon + "?card=" + id);
        Object open = ok(get("/me/cards/" + id, asha));
        assertThat(field(open, "kind")).isEqualTo("BIRTHDAY");
        assertThat(field(open, "design")).isEqualTo(9);
        assertThat(field(open, "link")).isNull();
        assertThat(field(open, "phone")).isNull();
        assertThat(count("whatsapp_messages WHERE status = 'SENT'")).as("never on WhatsApp").isZero();
    }

    @Test
    void aCustomerWhoStopsTheSalonGetsNeitherTheReminderNorItsCard() {
        ok(save("NEXT_VISIT", poster()));
        // Before it is made: no card is written
        ok(put("/salons/" + salon + "/messages", Map.of("on", false), asha));
        assertThat(remind(asha)).isNull();
        assertThat(count("salon_card_sends")).isZero();
        assertThat(count("notification_jobs WHERE user_id = '" + asha + "' AND type = 'BOOKING_COME_BACK'")).isZero();
        // Made, with its card, and not pushed yet: cancelled
        UUID ben = customer();
        RecordingPushes.PUSHED.clear();
        RecordingPushes.devices(jdbc, ben, "ben");
        assertThat(remind(ben)).isNotNull();
        ok(put("/salons/" + salon + "/messages", Map.of("on", false), ben));
        CLOCK.advance(Duration.ofMinutes(1));
        sender.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM notification_jobs WHERE user_id = ? AND type = 'BOOKING_COME_BACK'",
                String.class, ben)).isEqualTo("CANCELLED");
        assertThat(RecordingPushes.PUSHED).isEmpty();
    }

    @Test
    void aPhotoOurTeamSentBackShowsOnNoCard() {
        ok(save("NEXT_VISIT", with(poster(), "photoFileId", inside.toString())));
        UUID hers = remind(asha);
        assertThat(field(ok(get("/me/cards/" + hers, asha)), "photoUrl").toString()).contains(inside.toString());
        jdbc.update("UPDATE shop_photos SET shown = false, state = 'SENT_BACK' WHERE file_id = ?", inside);
        assertThat(field(ok(get("/me/cards/" + hers, asha)), "photoUrl")).isNull();
        UUID ben = customer();
        assertThat(field(ok(get("/me/cards/" + remind(ben), ben)), "photoUrl").toString()).contains(front.toString());
    }

    @Test
    void theFrontPhotoInAnothersPlaceSaysItWasMadeWithAi() {
        ok(save("BIRTHDAY", map("design", 6, "line", "WARM", "photoFileId", front.toString(), "madeWithAi", true)));
        ok(save("NEXT_VISIT", with(poster(), "photoFileId", inside.toString())));
        assertThat(field(ok(get("/me/cards/" + remind(asha), asha)), "madeWithAi")).isEqualTo(false);
        jdbc.update("DELETE FROM shop_photos WHERE file_id = ?", inside);
        UUID ben = customer();
        assertThat(field(ok(get("/me/cards/" + remind(ben), ben)), "madeWithAi")).isEqualTo(true);
        assertThat(field(field(card(ok(get("/salon/cards", owner)), "NEXT_VISIT"), "card"), "madeWithAi")).isEqualTo(true);
    }

    @Test
    void whatWasTrueWhenChosenIsPutRightWhenItGoes() {
        kind("BEAUTY_PARLOUR", null);
        UUID facial = service("Facial", 0, 0, null);
        ok(save("NEXT_VISIT", map("design", 3, "line", "SERVICES", "photoFileId", inside.toString(), "madeWithAi", true)));
        UUID first = remind(asha);
        Object c = ok(get("/me/cards/" + first, asha));
        assertThat(field(c, "services")).isEqualTo(List.of("Facial", "Haircut"));
        assertThat(field(c, "madeWithAi")).isEqualTo(true);
        String url = field(c, "photoUrl").toString();
        assertThat(url).contains(inside.toString());

        // The facial and that photo go
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", facial);
        jdbc.update("DELETE FROM shop_photos WHERE file_id = ?", inside);
        Object mine = field(card(ok(get("/salon/cards", owner)), "NEXT_VISIT"), "card");
        assertThat(field(mine, "photoGone")).isEqualTo(true);
        assertThat(field(mine, "photoUrl").toString()).contains(front.toString());
        UUID ben = customer();
        Object next = ok(get("/me/cards/" + remind(ben), ben));
        assertThat(field(next, "line")).isEqualTo("FRESH");
        assertThat(field(next, "services")).isEqualTo(List.of());
        assertThat(field(next, "photoUrl").toString()).as("the front one instead").contains(front.toString());
        assertThat(field(next, "madeWithAi")).as("his tick was of the other photo").isEqualTo(false);
        // Already sent: the services as they were, a photo customers may not see any more isn't shown
        Object old = ok(get("/me/cards/" + first, asha));
        assertThat(field(old, "services")).isEqualTo(List.of("Facial", "Haircut"));
        assertThat(field(old, "photoUrl")).isNull();
        assertThat(field(old, "madeWithAi")).isEqualTo(false);
        assertThat(field(old, "available")).isEqualTo(true);
    }

    @Test
    void nobodyElsesCard() {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        UUID ben = customer();
        for (Reply r : List.of(get("/me/cards/" + id, ben), get("/me/cards/" + id, owner),
                post("/me/cards/" + id + "/report", Map.of("reason", "NOT_RIGHT"), ben),
                get("/me/cards/" + UUID.randomUUID(), asha))) {
            assertThat(r.status()).isEqualTo(404);
            assertThat(field(r.body(), "code")).isEqualTo("CARD_NOT_FOUND");
        }
        assertThat(seen(ben, id, "CALL").status()).isEqualTo(204);
        assertThat(count("salon_card_sends WHERE shown_at IS NOT NULL")).as("nobody can invent a view").isZero();
        assertThat(get("/me/cards/" + id, null).status()).isEqualTo(401);
    }

    // ---------- counting ----------

    @Test
    void eachStepCountsOnceAndTheOwnerSeesRoundedTotals() throws Exception {
        ok(save("NEXT_VISIT", poster()));
        List<UUID> people = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            people.add(customer());
        }
        Map<UUID, UUID> cards = remindAll(people);
        assertThat(totals()).isEqualTo(List.of("few", "few", "few"));
        for (int i = 0; i < 4; i++) {
            seen(people.get(i), cards.get(people.get(i)), "SHOWN");
        }
        assertThat(totals()).as("4: no number").isEqualTo(List.of("few", "few", "few"));
        // From two phones at once, and again: once
        UUID fifth = people.get(4);
        assertThat(both(() -> seen(fifth, cards.get(fifth), "CALL"), () -> seen(fifth, cards.get(fifth), "LINK")))
                .containsExactly(204, 204);
        Map<String, Object> row = jdbc.queryForMap("SELECT shown_at, opened_at FROM salon_card_sends WHERE user_id = ?", fifth);
        assertThat(row.values()).doesNotContainNull();
        CLOCK.advance(Duration.ofHours(1));
        for (String again : List.of("SHOWN", "OPENED", "LINK", "CALL")) {
            seen(fifth, cards.get(fifth), again);
        }
        assertThat(jdbc.queryForMap("SELECT shown_at, opened_at FROM salon_card_sends WHERE user_id = ?", fifth)).isEqualTo(row);
        assertThat(count("salon_card_sends WHERE link_at IS NOT NULL OR called_at IS NOT NULL")).as("no card has them").isZero();
        assertThat(field(field(card(ok(get("/salon/cards", owner)), "NEXT_VISIT"), "last30Days"), "tappedCall")).isNull();
        assertThat(totalsNow()).as("not today's: he saw who was there today").isEqualTo(List.of("few", "few", "few"));
        assertThat(totals()).isEqualTo(List.of("5", "few", "few"));

        for (UUID who : people) {
            seen(who, cards.get(who), "OPENED");
        }
        // His own people don't count: he would know who the fifth is
        for (int i = 8; i < 12; i++) {
            TestData.member(jdbc, salon, people.get(i), "HELPER");
        }
        assertThat(totals()).as("12, of them 4 his own").isEqualTo(List.of("5", "5", "few"));
        jdbc.update("DELETE FROM shop_members WHERE role = 'HELPER'");
        // Booked after seeing it: within 14 days, at this salon, not cancelled
        for (int i = 0; i < 5; i++) {
            booking(people.get(i), salon, CLOCK.instant(), "CONFIRMED");
        }
        assertThat(totalsNow().get(2)).as("booked today").isEqualTo("few");
        assertThat(totals()).isEqualTo(List.of("10", "10", "5"));
        jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_CUSTOMER', updated_at = ? WHERE customer_id = ? "
                + "AND status = 'CONFIRMED'", Timestamp.from(CLOCK.instant()), people.get(0));
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(totalsNow().get(2)).as("cancelled today").isEqualTo("5");
        booking(people.get(5), salon, CLOCK.instant().plus(Duration.ofDays(14)), "CONFIRMED");
        booking(people.get(6), salon, NOW.minus(Duration.ofDays(1)), "CONFIRMED");
        CLOCK.advance(Duration.ofDays(15));
        assertThat(totals()).as("cancelled, too late, and before it").isEqualTo(List.of("10", "10", "few"));
        // The salon cancelled the first one's: still not. She came late to it and was added as a walk-in: she came
        jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_SALON' WHERE customer_id = ?", people.get(0));
        assertThat(totals().get(2)).isEqualTo("few");
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, created_at, "
                + "updated_at, late_booking_id) SELECT gen_random_uuid(), shop_id, staff_id, 'WALK_IN', starts_at, ends_at, 'COMPLETED', "
                + "created_by, created_at, updated_at, id FROM appointments WHERE customer_id = ?", people.get(0));
        assertThat(totals().get(2)).isEqualTo("5");

        // 30 days later nothing of it is counted
        CLOCK.advance(Duration.ofDays(31));
        assertThat(totals()).isEqualTo(List.of("few", "few", "few"));
    }

    @Test
    void aBatchOfCountsIsCheckedAndLimited() {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        Map<String, Object> one = Map.of("id", id, "what", "SHOWN");
        assertThat(post("/me/cards/seen", Map.of("cards", List.of()), asha).status()).isEqualTo(400);
        assertThat(post("/me/cards/seen", Map.of("cards", java.util.Collections.nCopies(51, one)), asha).status())
                .isEqualTo(400);
        assertThat(post("/me/cards/seen", Map.of("cards", List.of(Map.of("id", id, "what", "BOOKED"))), asha).status())
                .isEqualTo(400);
        for (int i = 0; i < 60; i++) {
            assertThat(seen(asha, id, "SHOWN").status()).isEqualTo(204);
        }
        assertThat(seen(asha, id, "SHOWN").status()).isEqualTo(429);
    }

    // ---------- tell us, and our team ----------

    @Test
    void tellUsIsOneMessageInHerChatAndTheSalonIsntTold() throws Exception {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        int before = count("notification_jobs WHERE user_id = '" + owner + "'");
        assertThat(both(() -> report(asha, id, "NOT_RIGHT", "The video\nhas a film song"),
                () -> report(asha, id, "NOT_RIGHT", "The video\nhas a film song"))).containsExactly(200, 200);
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages", String.class)).containsExactly(
                "About the card from New Look: This card isn't right to show.\nThe video has a film song");
        assertThat(field(ok(get("/me/cards/" + id, asha)), "reported")).isEqualTo(true);
        assertThat(count("notification_jobs WHERE user_id = '" + owner + "'")).isEqualTo(before);

        Object listed = ((List<?>) ok(get("/admin/salon-cards/reported", support()))).get(0);
        assertThat(field(listed, "reports")).isEqualTo(1);
        assertThat(field(listed, "salonName")).isEqualTo("New Look");
        assertThat(listed.toString()).doesNotContain(asha.toString()).doesNotContain(phone(asha));
    }

    /** She chose the wrong reason first, or has more to say. */
    @Test
    void sheCanTellUsAgainAndItsHourGoesOnFromTheFirstTime() {
        ok(save("NEXT_VISIT", worded()));
        UUID id = remind(asha);
        ok(report(asha, id, "SOMETHING_ELSE", "Look at this"));
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).isEqualTo(true);
        CLOCK.advance(Duration.ofSeconds(10));
        ok(report(asha, id, "NOT_RIGHT", "It is a picture of me"));
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).as("gone for her").isEqualTo(false);
        Instant said = CLOCK.instant();
        jdbc.update("UPDATE salon_card_sends SET report_told_at = ?", Timestamp.from(said));
        CLOCK.advance(Duration.ofMinutes(50));
        ok(report(asha, id, "SOMETHING_ELSE", "Is somebody there?"));
        CLOCK.advance(Duration.ofSeconds(1));
        ok(report(asha, id, "SOMETHING_ELSE", "Is somebody there?"));   // a second tap
        assertThat(count("ticket_messages")).isEqualTo(3);
        assertThat(count("salon_card_sends WHERE report_reason = 'NOT_RIGHT' AND reported_at = '" + said
                + "' AND report_told_at IS NULL")).as("the reason and its hour stay; our team is told").isEqualTo(1);
        assertThat(field(((List<?>) ok(get("/admin/salon-cards/reported", support()))).get(0), "reports")).as("one person")
                .isEqualTo(1);
        // Each counts among the ten a day
        for (int i = 0; i < 7; i++) {
            CLOCK.advance(Duration.ofMinutes(2));
            ok(report(asha, id, "NOT_RIGHT", "Please " + i));
        }
        CLOCK.advance(Duration.ofMinutes(2));
        assertThat(report(asha, id, "NOT_RIGHT", null).status()).isEqualTo(429);
        assertThat(count("ticket_messages")).isEqualTo(10);
        // Two days later she writes once more: that is one today, not eleven
        CLOCK.advance(Duration.ofDays(2));
        ok(report(asha, id, "NOT_RIGHT", null));
        CLOCK.advance(Duration.ofMinutes(2));
        ok(report(asha, id, "NOT_RIGHT", null));
    }

    @Test
    void aReportedCardThatIsFineLeavesTheListUntilSomebodyTellsUsAgain() {
        ok(save("NEXT_VISIT", worded()));
        UUID ravi = customer();
        UUID first = remind(asha);
        UUID second = remind(ravi);
        ok(report(asha, first, "NOT_RIGHT", null));
        UUID support = support();
        Object listed = ((List<?>) ok(get("/admin/salon-cards/reported", support))).get(0);
        String path = "/admin/salon-cards/" + field(listed, "id") + "/fine";
        Map<String, Object> looked = Map.of("lastReportAt", field(listed, "lastReportAt"));
        for (UUID who : List.of(owner, asha, agent())) {
            assertThat(post(path, looked, who).status()).isIn(403, 404);
        }
        assertThat(post(path, Map.of(), support).status()).isEqualTo(400);
        assertThat(post("/admin/salon-cards/" + UUID.randomUUID() + "/fine", looked, support).status()).isEqualTo(404);

        Object fine = ok(post(path, looked, support));
        assertThat(field(fine, "fineAt")).isNotNull();
        assertThat(field(fine, "takenOff")).isNull();
        assertThat((List<?>) ok(get("/admin/salon-cards/reported", support))).isEmpty();
        assertThat(count("salon_cards WHERE fine_by = '" + support + "'")).as("who did it").isEqualTo(1);
        assertThat(field(ok(get("/me/cards/" + first, asha)), "available")).as("she told us: not for her").isEqualTo(false);
        assertThat(field(ok(get("/me/cards/" + second, ravi)), "available")).isEqualTo(true);

        // Told again: back, with both; "fine" for the first report alone doesn't put the new one away
        CLOCK.advance(Duration.ofMinutes(10));
        ok(report(ravi, second, "NOT_RIGHT", null));
        UUID colleague = support();
        ok(post(path, looked, colleague));
        Object again = ((List<?>) ok(get("/admin/salon-cards/reported", support))).get(0);
        assertThat(field(again, "reports")).isEqualTo(2);
        assertThat(field(again, "fineAt")).as("looked at before").isEqualTo(field(fine, "fineAt"));
        assertThat(count("salon_cards WHERE fine_by = '" + colleague + "'")).as("nothing new was looked at").isZero();
        // A time still to come puts away only what there is
        ok(post(path, Map.of("lastReportAt", CLOCK.instant().plus(Duration.ofDays(9)).toString()), colleague));
        assertThat((List<?>) ok(get("/admin/salon-cards/reported", support))).isEmpty();
        assertThat(count("salon_cards c WHERE fine_by = '" + colleague + "' AND fine_to = (SELECT max(reported_at) FROM "
                + "salon_card_sends d WHERE d.card_id = c.id)")).isEqualTo(1);
    }

    @Test
    void whoeverToldUsDoesntSeeItAnyMoreAtOnce() {
        ok(save("NEXT_VISIT", worded()));
        UUID ravi = customer();
        Map<UUID, UUID> cards = remindAll(List.of(asha, ravi));
        String etag = etag(asha);
        ok(report(ravi, cards.get(ravi), "SOMETHING_ELSE", null));
        assertThat(field(ok(get("/me/cards/" + cards.get(ravi), ravi)), "available")).as("something else").isEqualTo(true);
        ok(report(asha, cards.get(asha), "NOT_RIGHT", null));
        assertThat(status(asha, etag)).as("her list says so").isEqualTo(200);
        Object hers = ok(get("/me/cards/" + cards.get(asha), asha));
        assertThat(field(hers, "available")).isEqualTo(false);
        assertThat(field(hers, "reported")).isEqualTo(true);
        assertThat(field(hers, "link")).isNull();
        // Nor when it comes again, on another drawing
        ok(save("NEXT_VISIT", with(worded(), "design", 2)));
        CLOCK.advance(Duration.ofDays(1));
        assertThat(field(ok(get("/me/cards/" + remind(asha), asha)), "available")).isEqualTo(false);
        assertThat(field(ok(get("/me/cards/" + remind(ravi), ravi)), "available")).isEqualTo(true);
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("one of them").isEqualTo("ON");
    }

    @Test
    void threeDifferentCustomersHideACardUntilOurTeamHasLooked() {
        ok(save("NEXT_VISIT", worded()));
        List<UUID> people = java.util.stream.IntStream.range(0, 7).mapToObj(i -> customer()).toList();
        Map<UUID, UUID> cards = remindAll(people);
        ok(report(people.get(0), cards.get(people.get(0)), "NOT_RIGHT", null));
        ok(report(people.get(1), cards.get(people.get(1)), "NOT_RIGHT", null));
        ok(report(people.get(2), cards.get(people.get(2)), "SOMETHING_ELSE", null));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("two of them").isEqualTo("ON");
        CLOCK.advance(Duration.ofMinutes(1));
        ok(report(people.get(3), cards.get(people.get(3)), "NOT_RIGHT", null));
        UUID last = people.get(6);
        String etag = etag(last);
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("HIDDEN");
        assertThat(status(last, etag)).isEqualTo(200);
        assertThat(field(ok(get("/me/cards/" + cards.get(last), last)), "available")).isEqualTo(false);
        assertThat(field(ok(get("/salons/" + salon, last)), "phone")).isNull();
        assertThat(remind(asha)).as("the reminder goes with words only").isNull();
        // Another drawing, the same words: still hidden. Without what may be wrong: seen
        assertThat(state(ok(save("NEXT_VISIT", with(worded(), "design", 2))), "NEXT_VISIT")).isEqualTo("HIDDEN");
        assertThat(state(ok(save("NEXT_VISIT", poster())), "NEXT_VISIT")).isEqualTo("ON");
        ok(save("NEXT_VISIT", worded()));

        // The hidden one first in our team's list, though another was told of later. "It's fine": seen again
        CLOCK.advance(Duration.ofMinutes(1));
        UUID glow = salonOf(person(), "Glow");
        UUID other = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_cards (id, shop_id, kind, owner_id, design, made_with_ai, show_phone, is_current, is_on, "
                + "on_since, created_at) SELECT ?, shop_id, 'BIRTHDAY', user_id, 6, false, false, true, true, now(), now() "
                + "FROM shop_members WHERE shop_id = ?", other, glow);
        for (UUID who : people.subList(0, 3)) {
            jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at, reported_at, report_reason) "
                    + "VALUES (gen_random_uuid(), ?, ?, ?, 'BIRTHDAY', ?, ?, 'NOT_RIGHT')", other, who, glow,
                    Timestamp.from(CLOCK.instant()), Timestamp.from(CLOCK.instant()));
        }
        reports.hide();
        assertThat(count("salon_cards WHERE hidden_at IS NOT NULL AND shop_id = '" + glow + "'")).as("a ready card is ours")
                .isZero();
        UUID support = support();
        List<?> listed = (List<?>) ok(get("/admin/salon-cards/reported", support));
        assertThat(listed.stream().map(c -> field(c, "salonName"))).containsExactly("New Look", "Glow");
        assertThat(field(listed.get(0), "hiddenAt")).isNotNull();
        ok(post("/admin/salon-cards/" + field(listed.get(0), "id") + "/fine", Map.of("lastReportAt",
                field(listed.get(0), "lastReportAt")), support));
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("ON");
        assertThat(field(ok(get("/me/cards/" + cards.get(last), last)), "available")).isEqualTo(true);

        // The count starts anew, and those three can't do it twice
        CLOCK.advance(Duration.ofDays(1));
        ok(report(people.get(4), cards.get(people.get(4)), "NOT_RIGHT", null));
        ok(report(people.get(5), cards.get(people.get(5)), "NOT_RIGHT", null));
        UUID again = remind(people.get(0));
        ok(report(people.get(0), again, "NOT_RIGHT", null));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("ON");
        ok(report(last, cards.get(last), "NOT_RIGHT", null));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("HIDDEN");
        // It stays so, however old the reports are that hid it
        CLOCK.advance(Duration.ofDays(40));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("HIDDEN");
    }

    @Test
    void onePersonThreeTimesHidesNothing() {
        ok(save("NEXT_VISIT", worded()));
        UUID ben = customer();
        for (int i = 0; i < 3; i++) {
            ok(report(ben, given(ben), "NOT_RIGHT", null));
            CLOCK.advance(Duration.ofMinutes(1));
        }
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("one person, three reminders").isEqualTo("ON");
    }

    @Test
    void threeOverTwoMonthsHideNothing() {
        ok(save("NEXT_VISIT", worded()));
        UUID ben = customer();
        ok(report(ben, given(ben), "NOT_RIGHT", null));
        ok(report(asha, given(asha), "NOT_RIGHT", null));
        CLOCK.advance(Duration.ofDays(31));
        UUID third = customer();
        ok(report(third, given(third), "NOT_RIGHT", null));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("two of them a month ago").isEqualTo("ON");
        for (int i = 0; i < 2; i++) {
            UUID more = customer();
            ok(report(more, given(more), "NOT_RIGHT", null));
        }
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("HIDDEN");
    }

    /** She told us of two reminders with one card, and one tap said it was fine: that is one mistake, not two. */
    @Test
    void oneFineIsOneMistakeHoweverManyRemindersSheHad() {
        ok(save("NEXT_VISIT", worded()));
        ok(report(asha, given(asha), "NOT_RIGHT", null));
        CLOCK.advance(Duration.ofMinutes(1));
        ok(report(asha, given(asha), "NOT_RIGHT", null));
        Object listed = ((List<?>) ok(get("/admin/salon-cards/reported", support()))).get(0);
        ok(post("/admin/salon-cards/" + field(listed, "id") + "/fine", Map.of("lastReportAt", field(listed, "lastReportAt")),
                support()));
        assertThat(count("salon_card_sends WHERE found_fine_at IS NOT NULL")).isEqualTo(2);
        ok(save("NEXT_VISIT", with(worded(), "words", "New chairs!")));
        List<UUID> people = List.of(asha, customer(), customer());
        people.forEach(who -> ok(report(who, given(who), "NOT_RIGHT", null)));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("her word counts for another card").isEqualTo("HIDDEN");
    }

    /** Three rivals, or three new numbers, can't take a card away from everybody. Our team hears of each. */
    @Test
    void whoseWordHidesACard() {
        ok(save("NEXT_VISIT", worded()));
        List<UUID> people = java.util.stream.IntStream.range(0, 8).mapToObj(i -> customer()).toList();
        Map<UUID, UUID> cards = remindAll(people);
        UUID rival = people.get(0);
        salonOf(rival, "Glow");
        UUID helper = people.get(1);
        TestData.member(jdbc, salonOf(person(), "Shine"), helper, "HELPER");
        UUID wrongTwice = people.get(2);
        UUID other = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_cards (id, shop_id, kind, owner_id, design, made_with_ai, show_phone, is_current, is_on, "
                + "on_since, created_at) VALUES (?, ?, 'BIRTHDAY', ?, 6, false, false, true, true, now(), now())", other, salon,
                owner);
        for (int i = 0; i < 2; i++) {
            jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at, reported_at, report_reason, "
                    + "found_fine_at) VALUES (gen_random_uuid(), ?, ?, ?, 'BIRTHDAY', ?, ?, 'NOT_RIGHT', ?)", other, wrongTwice, salon,
                    Timestamp.from(NOW.minus(Duration.ofDays(1))), Timestamp.from(NOW.minus(Duration.ofDays(1))),
                    Timestamp.from(NOW.minus(Duration.ofHours(i))));
        }
        // New here, and never came: the visits are taken away again
        List<UUID> fresh = people.subList(3, 5);
        for (UUID who : fresh) {
            jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(6))), who);
            jdbc.update("UPDATE appointments SET status = 'NO_SHOW' WHERE customer_id = ?", who);
        }
        for (UUID who : people.subList(0, 5)) {
            ok(report(who, cards.get(who), "NOT_RIGHT", null));
        }
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("none of the five counts").isEqualTo("ON");
        assertThat(field(((List<?>) ok(get("/admin/salon-cards/reported", support()))).get(0), "reports")).isEqualTo(5);
        assertThat(field(ok(get("/me/cards/" + cards.get(rival), rival)), "available")).as("gone for him all the same")
                .isEqualTo(false);
        ok(report(people.get(5), cards.get(people.get(5)), "NOT_RIGHT", null));
        ok(report(people.get(6), cards.get(people.get(6)), "NOT_RIGHT", null));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).as("two").isEqualTo("ON");
        // One of the new ones came to a salon and was served
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE customer_id = ?", fresh.get(0));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("HIDDEN");
    }

    @Test
    void theOwnerIsToldOnceThatWeCheckItUnlessHeCouldGuessWho() {
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", owner);
        ok(save("NEXT_VISIT", worded()));
        List<UUID> people = java.util.stream.IntStream.range(0, 4).mapToObj(i -> customer()).toList();
        Map<UUID, UUID> cards = remindAll(people);
        for (UUID who : people.subList(0, 3)) {
            ok(report(who, cards.get(who), "NOT_RIGHT", null));
        }
        reports.hide();
        Object mine = card(ok(get("/salon/cards", owner)), "NEXT_VISIT");
        assertThat(field(mine, "state")).as("four people have it").isEqualTo("HIDDEN");
        assertThat(count("notification_jobs WHERE type = 'SALON_CARD_HIDDEN'")).isZero();
        jdbc.update("UPDATE salon_cards SET hidden_at = NULL");
        remind(customer());
        reports.hide();
        reports.hide();
        assertThat(jdbc.queryForList("SELECT title || '|' || body FROM notification_jobs WHERE type = 'SALON_CARD_HIDDEN' "
                + "AND channel = 'PUSH' AND user_id = '" + owner + "'", String.class)).singleElement().asString()
                .startsWith("हम आपका कार्ड देख रहे हैं|").contains("हमें लिखें").doesNotContainPattern("[0-9]");
    }

    /** Whoever told us may delete the account, and a report isn't kept for ever: a hidden card stays on our team's list. */
    @Test
    void aHiddenCardStaysOnTheListWithoutItsReports() {
        ok(save("NEXT_VISIT", worded()));
        List<UUID> people = java.util.stream.IntStream.range(0, 3).mapToObj(i -> customer()).toList();
        Map<UUID, UUID> cards = remindAll(people);
        CLOCK.advance(Duration.ofDays(80));
        people.forEach(who -> ok(report(who, cards.get(who), "NOT_RIGHT", null)));
        reports.hide();
        CLOCK.advance(Duration.ofDays(11));
        cleanup.runOnce();
        assertThat(count("salon_card_sends WHERE reported_at IS NOT NULL")).as("90 days from the report, not from the message")
                .isEqualTo(3);
        // Whoever told us is gone; somebody else has it, who told us nothing
        given(customer());
        jdbc.update("DELETE FROM salon_card_sends WHERE reported_at IS NOT NULL");
        UUID support = support();
        Object listed = ((List<?>) ok(get("/admin/salon-cards/reported", support))).get(0);
        assertThat(field(listed, "reports")).isEqualTo(0);
        assertThat(field(listed, "lastReportAt")).isNull();
        assertThat(field(listed, "hiddenAt")).isNotNull();
        assertThat(reports.waiting(new in.apnidukan.common.notify.TeamWork.Team(java.util.Set.of(support), java.util.Set.of()),
                CLOCK.instant())).hasSize(1);
        ok(post("/admin/salon-cards/" + field(listed, "id") + "/fine", map("lastReportAt", null), support));
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("ON");
        assertThat((List<?>) ok(get("/admin/salon-cards/reported", support))).isEmpty();
        ok(save("NEXT_VISIT", with(worded(), "design", 2)));
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("ON");
    }

    @Test
    void whatWePutBackIsntHiddenAgainByTheSameReports() {
        ok(save("NEXT_VISIT", worded()));
        List<UUID> people = java.util.stream.IntStream.range(0, 3).mapToObj(i -> customer()).toList();
        Map<UUID, UUID> cards = remindAll(people);
        people.forEach(who -> ok(report(who, cards.get(who), "NOT_RIGHT", null)));
        reports.hide();
        UUID support = support();
        String path = "/admin/salon-cards/" + jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        ok(post(path + "/take-off", Map.of("reason", "WORDS"), support));
        ok(post(path + "/put-back", null, support));
        ok(turn(true));
        reports.hide();
        assertThat(state(ok(get("/salon/cards", owner)), "NEXT_VISIT")).isEqualTo("ON");
        assertThat((List<?>) ok(get("/admin/salon-cards/reported", support))).isEmpty();
    }

    /** False reports can't push a real one off the first page. */
    @Test
    void ourTeamsListHasPagesTheOnesNobodyLookedAtFirst() {
        UUID glow = salonOf(person(), "Glow");
        jdbc.update("INSERT INTO salon_cards (id, shop_id, kind, owner_id, design, words, made_with_ai, show_phone, is_current, "
                + "is_on, created_at, replaced_at, hidden_at) SELECT gen_random_uuid(), shop_id, 'BIRTHDAY', user_id, 6, 'Words ' || n, "
                + "false, false, false, false, now(), now(), ? FROM shop_members, generate_series(1, 60) n WHERE shop_id = ?",
                Timestamp.from(NOW), glow);
        jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at, reported_at, report_reason) "
                + "SELECT gen_random_uuid(), id, ?, shop_id, 'BIRTHDAY', ?, ?, 'SOMETHING_ELSE' FROM salon_cards", asha,
                Timestamp.from(NOW), Timestamp.from(NOW));
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        ok(report(asha, id, "NOT_RIGHT", null));
        UUID support = support();
        Object first = ok(get("/admin/salon-cards/waiting", support));
        assertThat(field(first, "total")).isEqualTo(61);
        assertThat(field(first, "perPage")).isEqualTo(50);
        assertThat(field(((List<?>) field(first, "cards")).get(0), "salonName")).as("not hidden, but not looked at")
                .isEqualTo("New Look");
        List<Object> second = new ArrayList<>((List<?>) field(ok(get("/admin/salon-cards/waiting?page=2", support)), "cards"));
        assertThat(second).hasSize(11).doesNotContainAnyElementsOf((List<?>) field(first, "cards"));
        assertThat(get("/admin/salon-cards/waiting?page=0", support).status()).isEqualTo(400);
        for (UUID who : List.of(owner, asha, agent())) {
            assertThat(get("/admin/salon-cards/waiting", who).status()).isIn(403, 404);
        }
        assertThat(reports.waiting(new in.apnidukan.common.notify.TeamWork.Team(java.util.Set.of(support), java.util.Set.of()),
                CLOCK.instant())).as("told of all, not of the first page").hasSize(61);
    }

    @Test
    void onlyTheNumberChanges() {
        assertThat(put("/salon/cards/NEXT_VISIT/phone", Map.of("showPhone", false), owner).status()).as("no card").isEqualTo(404);
        ok(save("NEXT_VISIT", poster()));
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isEqualTo(phone(owner));
        ok(put("/salon/cards/NEXT_VISIT", with(poster(), "line", null, "words", "Come and see"), owner));   // is being checked
        Object off = card(ok(put("/salon/cards/NEXT_VISIT/phone", Map.of("showPhone", false), owner)), "NEXT_VISIT");
        assertThat(field(field(off, "card"), "showPhone")).isEqualTo(false);
        assertThat(field(field(off, "card"), "line")).isEqualTo("CHAIR");
        assertThat(field(field(off, "next"), "state")).as("goes on being checked").isEqualTo("CHECKING");
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).as("gone from the page").isNull();
        checks.runOnce();
        Object passed = card(ok(get("/salon/cards", owner)), "NEXT_VISIT");
        assertThat(field(field(passed, "card"), "words")).isEqualTo("Come and see");
        assertThat(field(field(passed, "card"), "showPhone")).as("it doesn't come back with it").isEqualTo(false);
        plan("START");
        assertThat(field(put("/salon/cards/NEXT_VISIT/phone", Map.of("showPhone", true), owner).body(), "code"))
                .isEqualTo("PLAN_FEATURE");
        ok(put("/salon/cards/NEXT_VISIT/phone", Map.of("showPhone", false), owner));
        plan("GROW");
        Object on = card(ok(put("/salon/cards/NEXT_VISIT/phone", Map.of("showPhone", true), owner)), "NEXT_VISIT");
        assertThat(field(field(on, "card"), "showPhone")).isEqualTo(true);
        assertThat(put("/salon/cards/BIRTHDAY/phone", Map.of("showPhone", true), owner).status()).isEqualTo(400);
        assertThat(put("/salon/cards/NEXT_VISIT/phone", Map.of("showPhone", true), asha).status()).isIn(403, 404);
    }

    @Test
    void whatWeTookOffIsListedForThirtyDaysToUndo() {
        ok(save("NEXT_VISIT", worded()));
        remind(asha);
        ok(save("NEXT_VISIT", with(worded(), "design", 2)));   // the same words: one take-off, two versions
        UUID now = jdbc.queryForObject("SELECT id FROM salon_cards WHERE is_current", UUID.class);
        UUID old = jdbc.queryForObject("SELECT id FROM salon_cards WHERE NOT is_current", UUID.class);
        UUID support = support();
        assertThat((List<?>) ok(get("/admin/salon-cards/taken-off", support))).isEmpty();
        ok(post("/admin/salon-cards/" + old + "/take-off", Map.of("reason", "WORDS"), support));
        for (UUID who : List.of(owner, asha, agent())) {
            assertThat(get("/admin/salon-cards/taken-off", who).status()).isIn(403, 404);
        }
        List<?> off = (List<?>) ok(get("/admin/salon-cards/taken-off", support));
        assertThat(off).hasSize(1);
        assertThat(field(off.get(0), "id")).as("the salon's card now").isEqualTo(now.toString());
        CLOCK.advance(Duration.ofDays(29));
        assertThat((List<?>) ok(get("/admin/salon-cards/taken-off", support))).hasSize(1);
        CLOCK.advance(Duration.ofDays(2));
        assertThat((List<?>) ok(get("/admin/salon-cards/taken-off", support))).isEmpty();
        CLOCK.set(NOW);
        ok(post("/admin/salon-cards/" + now + "/put-back", null, support));
        assertThat(count("salon_cards WHERE taken_off_at IS NOT NULL")).as("both").isZero();
        assertThat((List<?>) ok(get("/admin/salon-cards/taken-off", support))).isEmpty();
    }

    @Test
    void tenReportsADay() {
        ok(save("NEXT_VISIT", poster()));
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        List<UUID> sends = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            UUID id = UUID.randomUUID();
            jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at) VALUES (?, ?, ?, ?, "
                    + "'NEXT_VISIT', ?)", id, card, asha, salon, Timestamp.from(NOW));
            sends.add(id);
        }
        for (int i = 0; i < 10; i++) {
            ok(report(asha, sends.get(i), "SOMETHING_ELSE", null));
        }
        Reply over = report(asha, sends.get(10), "SOMETHING_ELSE", null);
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_REPORTS");
        assertThat(count("ticket_messages")).isEqualTo(10);
        ok(report(asha, sends.get(0), "SOMETHING_ELSE", null));   // told already: still fine
        CLOCK.advance(Duration.ofHours(25));
        ok(report(asha, sends.get(10), "SOMETHING_ELSE", null));
    }

    @Test
    void ourTeamTakesACardOffAtOnceEverywhereAndTheOwnerIsToldWhyInHisLanguage() {
        ok(save("NEXT_VISIT", worded()));
        UUID first = remind(asha);
        UUID other = customer();
        ok(save("NEXT_VISIT", with(worded(), "design", 2)));   // the same words on another drawing
        UUID second = remind(other);
        messages(asha);
        String etag = etag(asha);
        assertThat(status(asha, etag)).isEqualTo(304);
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", owner);
        UUID card = jdbc.queryForObject("SELECT card_id FROM salon_card_sends WHERE id = ?", UUID.class, first);

        for (UUID who : List.of(owner, asha, agent())) {
            assertThat(post("/admin/salon-cards/" + card + "/take-off", Map.of("reason", "WORDS"), who).status())
                    .isIn(403, 404);
            assertThat(get("/admin/salon-cards/reported", who).status()).isIn(403, 404);
        }
        UUID support = support();
        assertThat(((List<?>) ok(get("/admin/salon-cards?shopId=" + salon, support)))).hasSize(2);
        Long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        assertThat(ok(get("/admin/salon-cards?shopCode=" + code, support))).as("as a caller says it")
                .isEqualTo(ok(get("/admin/salon-cards?shopId=" + salon, support)));
        assertThat(get("/admin/salon-cards?shopCode=99999999", support).status()).isEqualTo(404);
        assertThat(get("/admin/salon-cards", support).status()).isEqualTo(400);
        assertThat(get("/admin/salon-cards?shopCode=" + code, owner).status()).isIn(403, 404);
        Object off = ok(post("/admin/salon-cards/" + card + "/take-off", Map.of("reason", "WORDS"), support));
        assertThat(field(field(off, "takenOff"), "reason")).isEqualTo("WORDS");

        // Gone for both, whichever version they got; the list says so though nothing was written into it
        assertThat(status(asha, etag)).as("not 304").isEqualTo(200);
        for (Map.Entry<UUID, UUID> e : Map.of(asha, first, other, second).entrySet()) {
            Object seen = ok(get("/me/cards/" + e.getValue(), e.getKey()));
            assertThat(field(seen, "available")).isEqualTo(false);
            for (String nothing : List.of("design", "line", "words", "photoUrl", "link", "phone")) {
                assertThat(field(seen, nothing)).as(nothing).isNull();
            }
            Object item = messages(e.getKey()).get(0);
            assertThat(field(item, "body")).as("the message stays").isEqualTo(PLAIN);
            assertThat(field(field(item, "card"), "available")).isEqualTo(false);
        }
        assertThat(remind(customer())).as("goes with nothing").isNull();
        Object mine = card(ok(get("/salon/cards", owner)), "NEXT_VISIT");
        assertThat(field(mine, "state")).isEqualTo("TAKEN_OFF");
        assertThat(field(field(mine, "takenOff"), "reason")).isEqualTo("WORDS");

        // He is told once, in Hindi
        ok(post("/admin/salon-cards/" + card + "/take-off", Map.of("reason", "RULES"), support));
        List<Map<String, Object>> told = jdbc.queryForList("SELECT title, body, url FROM notification_jobs WHERE type = "
                + "'SALON_CARD_OFF'");
        assertThat(told).hasSize(1);
        assertThat(told.get(0)).containsEntry("title", "हमने आपका कार्ड हटा दिया").containsEntry("url", "/salon/cards");
        assertThat(told.get(0).get("body").toString()).startsWith("अगली विज़िट वाला आपका कार्ड").contains("शब्द")
                .doesNotContain("{");

        // The same words can't come back, on this card or by turning it on; another can
        assertThat(field(turn(true).body(), "code")).isEqualTo("CARD_TAKEN_OFF");
        refused("NEXT_VISIT", with(worded(), "design", 3), 409, "CARD_TAKEN_OFF", null);
        assertThat(state(ok(save("NEXT_VISIT", poster())), "NEXT_VISIT")).isEqualTo("ON");
        assertThat(field(ok(get("/me/cards/" + first, asha)), "available")).as("the old one stays gone").isEqualTo(false);

        // A wrong take-off undone: seen again
        ok(post("/admin/salon-cards/" + card + "/put-back", null, support));
        assertThat(field(ok(get("/me/cards/" + first, asha)), "words")).isEqualTo("Come and see");
        assertThat(field(ok(get("/me/cards/" + second, other)), "available")).isEqualTo(true);
        ok(save("NEXT_VISIT", worded()));
    }

    @Test
    void aReasonTheCardDoesntHaveIsRefused() {
        ok(save("NEXT_VISIT", map("design", 2, "line", "CHAIR")));
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards", UUID.class);
        UUID support = support();
        for (String reason : List.of("PICTURE", "WORDS", "LINK")) {
            assertThat(post("/admin/salon-cards/" + card + "/take-off", Map.of("reason", reason), support).status())
                    .as(reason).isEqualTo(400);
        }
        assertThat(post("/admin/salon-cards/" + UUID.randomUUID() + "/take-off", Map.of("reason", "RULES"), support)
                .status()).isEqualTo(404);
        ok(post("/admin/salon-cards/" + card + "/take-off", Map.of("reason", "RULES"), support));
        refused("NEXT_VISIT", map("design", 2, "line", "CHAIR"), 409, "CARD_TAKEN_OFF", null);
        ok(save("NEXT_VISIT", map("design", 2, "line", "SOON")));
    }

    // ---------- what ends them ----------

    @Test
    void aSuspendedSalonsCardsAreHiddenUntilItIsBack() {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).isEqualTo(false);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).isEqualTo(true);
    }

    @Test
    void aClosedSalonsCardsEndAndGoIntoTheLockedCopy() {
        ok(save("NEXT_VISIT", with(poster(), "line", null, "words", "Come and see")));
        UUID id = remind(asha);
        TestData.unlockEditing(jdbc, redis);
        ok(post("/shops/me/close", Map.of("version", shopVersion()), owner));
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).isEqualTo(false);
        assertThat(count("salon_cards WHERE is_current OR words IS NOT NULL OR link IS NOT NULL OR show_phone")).isZero();
        assertThat(LockedCopies.one(jdbc, cipher, "SHOP", salon.toString(), "SHOP_CLOSED").data().get("cards").toString())
                .contains("Come and see");
    }

    @Test
    void theNextOwnerStartsFresh() {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        seen(asha, id, "CALL");
        TestData.unlockEditing(jdbc, redis);
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(post("/shops/me/handover", Map.of("phone", phone(helper), "version", shopVersion()), owner).status())
                .isEqualTo(202);
        Object request = ((List<?>) ok(get("/me/handover", helper))).get(0);
        ok(post("/me/handover/" + field(request, "id") + "/accept", null, helper));
        assertThat(state(ok(get("/salon/cards", helper)), "NEXT_VISIT")).isEqualTo("NONE");
        Object hers = ok(get("/me/cards/" + id, asha));
        assertThat(field(hers, "available")).isEqualTo(false);
        assertThat(field(hers, "phone")).as("neither owner's").isNull();
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isNull();
        ok(put("/salon/cards/NEXT_VISIT", poster(), helper));
        assertThat(field(ok(get("/salons/" + salon, asha)), "phone")).isEqualTo(phone(helper));
    }

    @Test
    void aCardAnOlderServerLeftBehindIsNeverTheNextOwners() {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        UUID next = person();
        jdbc.update("UPDATE shop_members SET user_id = ? WHERE shop_id = ? AND role = 'OWNER'", next, salon);
        assertThat(count("salon_cards WHERE is_current")).isEqualTo(1);
        assertThat(state(ok(get("/salon/cards", next)), "NEXT_VISIT")).isEqualTo("NONE");
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).isEqualTo(false);
        assertThat(remind(customer())).isNull();
        ok(put("/salon/cards/NEXT_VISIT", poster(), next));
        assertThat(count("salon_cards WHERE is_current")).isEqualTo(1);
    }

    @Test
    void aDeletedAccountLeavesNothing() {
        ok(save("NEXT_VISIT", poster()));
        UUID ben = customer();
        Map<UUID, UUID> cards = remindAll(List.of(asha, ben));
        seen(asha, cards.get(asha), "CALL");
        new TransactionTemplate(transactions).executeWithoutResult(
                t -> deletions.forEach(l -> l.accountDeleted(asha, CLOCK.instant())));
        assertThat(jdbc.queryForList("SELECT user_id FROM salon_card_sends", UUID.class)).containsExactly(ben);
    }

    @Test
    void afterNinetyDaysTheCardGoesWithTheMessageAndThenTheUnusedVersions() {
        ok(save("NEXT_VISIT", poster()));
        UUID id = remind(asha);
        ok(save("NEXT_VISIT", with(poster(), "line", "SOON")));
        CLOCK.set(NOW.plus(Duration.ofDays(89)));
        assertThat(cleanup.runOnce()).isZero();
        assertThat(field(ok(get("/me/cards/" + id, asha)), "available")).isEqualTo(true);
        CLOCK.set(NOW.plus(Duration.ofDays(91)));
        assertThat(get("/me/cards/" + id, asha).status()).as("gone before the job runs too").isEqualTo(404);
        assertThat(cleanup.runOnce()).isEqualTo(2);
        assertThat(count("salon_card_sends")).isZero();
        assertThat(jdbc.queryForList("SELECT line FROM salon_cards", String.class)).as("his card now stays")
                .containsExactly("SOON");
        assertThat(cleanup.runOnce()).isZero();
    }

    // ---------- helpers ----------

    private Map<String, Object> poster() {
        return map("design", 1, "line", "CHAIR", "photoFileId", front.toString(), "showPhone", true);
    }

    /** With words of his own: only such a card, or one with his own picture, can be hidden or have something wrong with it. */
    private Map<String, Object> worded() {
        return with(poster(), "line", null, "words", "Come and see");
    }

    private static Map<String, Object> map(Object... pairs) {
        return with(Map.of(), pairs);
    }

    private static Map<String, Object> with(Map<String, Object> base, Object... pairs) {
        Map<String, Object> out = new HashMap<>(base);
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private Reply save(String kind, Map<String, Object> body) {
        Reply r = put("/salon/cards/" + kind, body, owner);
        // Own words are checked first
        return r.status() == 200 && checks.runOnce() > 0 ? get("/salon/cards", owner) : r;
    }

    private Reply turn(boolean on) {
        return put("/salon/cards/NEXT_VISIT/on", Map.of("on", on), owner);
    }

    private void refused(String kind, Map<String, Object> body, int status, String code, String detail) {
        Reply r = save(kind, body);
        assertThat(r.status()).as(body + " " + r.text()).isEqualTo(status);
        assertThat(field(r.body(), "code")).as(body.toString()).isEqualTo(code);
        if (detail != null) {
            assertThat(((Map<?, ?>) field(r.body(), "details")).containsKey(detail)).as(r.text()).isTrue();
        }
    }

    private static Object card(Object cards, String kind) {
        return ((List<?>) field(cards, "cards")).stream().filter(c -> kind.equals(field(c, "kind"))).findFirst()
                .orElseThrow();
    }

    private static Object state(Object cards, String kind) {
        return field(card(cards, kind), "state");
    }

    private List<Object> states() {
        Object mine = ok(get("/salon/cards", owner));
        return List.of(state(mine, "NEXT_VISIT"), state(mine, "BIRTHDAY"));
    }

    /** The three totals: "few" or the number. */
    private List<String> totals() {
        CLOCK.advance(Duration.ofDays(1));   // counted up to the last midnight
        return totalsNow();
    }

    private List<String> totalsNow() {
        Object t = field(card(ok(get("/salon/cards", owner)), "NEXT_VISIT"), "last30Days");
        return java.util.stream.Stream.of("shownTo", "opened", "booked")
                .map(n -> field(t, n)).map(n -> Boolean.TRUE.equals(field(n, "fewerThan5")) ? "few"
                        : field(n, "count").toString()).toList();
    }

    private void plan(String plan) {
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        if (plan != null) {
            jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now())", salon, plan);
        }
    }

    private void kind(String category, String level) {
        jdbc.update("UPDATE shops SET category = ?, level = ? WHERE id = ?", category, level, salon);
    }

    /** The come-back reminder of a visit 21 days ago goes to them now; returns its card's id, or null. */
    private UUID remind(UUID who) {
        return remindAll(List.of(who)).get(who);
    }

    /** The salon's reminder card in their messages, without the message. */
    private UUID given(UUID who) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_card_sends (id, card_id, user_id, shop_id, kind, sent_at) SELECT ?, id, ?, shop_id, kind, ? "
                + "FROM salon_cards WHERE is_current AND kind = 'NEXT_VISIT' AND shop_id = ?", id, who, Timestamp.from(CLOCK.instant()),
                salon);
        return id;
    }

    private Map<UUID, UUID> remindAll(List<UUID> people) {
        for (UUID who : people) {
            UUID visit = completedVisit(who);
            jdbc.update("INSERT INTO visit_follow_ups (appointment_id, customer_id, shop_id, completed_at, remind_at) "
                    + "SELECT id, customer_id, shop_id, ends_at, ? FROM appointments WHERE id = ?",
                    Timestamp.from(CLOCK.instant()), visit);
        }
        followUps.runOnce();
        queue.runOnce();
        Map<UUID, UUID> out = new HashMap<>();
        people.forEach(who -> out.put(who, cardOf(who)));
        return out;
    }

    /** The card of their newest message. */
    private UUID cardOf(UUID who) {
        return jdbc.queryForList("SELECT url FROM notification_jobs WHERE user_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, who).stream().findFirst().filter(u -> u.contains("card="))
                .map(u -> UUID.fromString(u.substring(u.indexOf("card=") + 5))).orElse(null);
    }

    private UUID completedVisit(UUID who) {
        Instant at = CLOCK.instant().minus(Duration.ofDays(21)).minus(Duration.ofMinutes(40L * ++visits));
        return appointment(who, salon, at, at, "COMPLETED");
    }

    private void booking(UUID who, UUID shop, Instant made, String status) {
        appointment(who, shop, made.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(40L * ++visits)), made, status);
    }

    private UUID appointment(UUID who, UUID shop, Instant at, Instant made, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, "
                        + "ends_at, status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, "
                        + "?, ?, ?, ?, ?)", id, shop, ravi, who, String.format("OC%06d", ++visits), Timestamp.from(at),
                Timestamp.from(at.plus(Duration.ofMinutes(30))), status, who, Timestamp.from(made), Timestamp.from(made));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 20000, false)", id, haircut);
        return id;
    }

    private UUID service(String name, int order, int returnAfter, String icon) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, "
                + "sort_order, return_after_days, icon, version, created_at, updated_at) VALUES (?, ?, ?, 30, 20000, false, "
                + "true, ?, ?, ?, 0, now(), now())", id, salon, name, order, returnAfter, icon);
        return id;
    }

    private UUID salonOf(UUID who, String name) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, who);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = ?, category = 'MENS_SALON' "
                + "WHERE id = ?", name, id);
        return id;
    }

    private UUID photo(UUID shop, String kind, boolean shown) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, "
                + "created_at) VALUES (?, ?, 'SHOP_PHOTO', ?, 'image/jpeg', 10, ?, ?, now())", id, shop, "test/" + id
                + ".jpg", id.toString().replace("-", "") + "0".repeat(32), owner);
        jdbc.update("INSERT INTO shop_photos (shop_id, kind, file_id, position, state, in_use, shown, added_at) VALUES (?, "
                + "?, ?, 0, ?, true, ?, now())", shop, kind, id, shown ? "OK" : "CHECKING", shown);
        return id;
    }

    private List<?> messages(UUID who) {
        return (List<?>) field(ok(get("/me/notifications?app=customer", who)), "items");
    }

    private String etag(UUID who) {
        return http.get().uri("/me/notifications?app=customer").headers(h -> h.setBearerAuth(token(who)))
                .exchange((rq, res) -> res.getHeaders().getETag());
    }

    private int status(UUID who, String etag) {
        return http.get().uri("/me/notifications?app=customer").headers(h -> {
            h.setBearerAuth(token(who));
            h.setIfNoneMatch(etag);
        }).exchange((rq, res) -> res.getStatusCode().value());
    }

    private Reply seen(UUID who, UUID card, String what) {
        return post("/me/cards/seen", Map.of("cards", List.of(Map.of("id", card, "what", what))), who);
    }

    private Reply report(UUID who, UUID card, String reason, String message) {
        return post("/me/cards/" + card + "/report", map("reason", reason, "message", message), who);
    }

    private long shopVersion() {
        Long v = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
        return v == null ? 0 : v;
    }

    private UUID support() {
        UUID id = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", id);
        return id;
    }

    private UUID agent() {
        UUID id = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", id);
        return id;
    }

    /** Somebody whose account is older than every visit here. */
    private UUID customer() {
        UUID id = person();
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(400))), id);
        return id;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "93" + String.format("%08d", ++phones));
        return id;
    }

    private String phone(UUID who) {
        return jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, who);
    }

    private static Object ok(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r.body();
    }

    private static List<Integer> both(Callable<Reply> a, Callable<Reply> b) throws Exception {
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<Reply> x = two.submit(a);
            Future<Reply> y = two.submit(b);
            return List.of(x.get().status(), y.get().status());
        } finally {
            two.shutdownNow();
        }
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

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private record Reply(int status, Object body, String text) {
    }
}
