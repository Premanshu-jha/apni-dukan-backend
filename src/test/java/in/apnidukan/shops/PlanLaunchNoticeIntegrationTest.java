package in.apnidukan.shops;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.common.notify.Notifications.Day;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.shops.service.PlanLaunchNoticeJob;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The one-time plans notice (Pooja's F5, G2; PlanLaunchNoticeJob, V230) with real Postgres. "Now" is Friday 18 Dec 2026,
 * 11:00 India time. Salons "before the release" have created_at in January 2026 (before release_marks' moment, when
 * the migrations ran); a salon made now is after it.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, PlanLaunchNoticeIntegrationTest.Fakes.class})
class PlanLaunchNoticeIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-18T05:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String BODY = "Clozest now has three plans: Clozest Start ₹499, Clozest Grow ₹999 and Clozest Pro "
            + "₹1,999 a month. Your salon has everything in Clozest Pro, at no extra cost, for at least 30 days from "
            + "17 Dec 2026, with up to 150 WhatsApp messages a month. See what each plan gives and pick yours in Subscription before then. Our terms, "
            + "refund policy and privacy policy changed on 17 Dec 2026: read them.";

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

    @Autowired JdbcTemplate jdbc;
    @Autowired PlanLaunchNoticeJob job;
    @Autowired in.apnidukan.shops.service.SubscriptionService subscriptions;

    int phones;

    @BeforeEach
    void setUp() {
        TestData.clean(jdbc);
        CLOCK.set(NOW);
        phones = 0;
        enforcementStarted();
    }

    /** As the first server with payments set up does (SubscriptionService.beginEnforcement): the trials moved. */
    private void enforcementStarted() {
        jdbc.update("INSERT INTO subscription_enforcement (id, started_at) VALUES (1, now()) "
                + "ON CONFLICT (id) DO NOTHING");
    }

    @Test
    void notSentUntilTheTrialsHaveMovedOnAServerWithPaymentsSetUp() {
        jdbc.update("DELETE FROM subscription_enforcement");
        salon(person(), true, "APPROVED");
        // No payments here: beginEnforcement writes nothing, so the notice never goes
        subscriptions.beginEnforcement();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM subscription_enforcement", Integer.class)).isZero();
        assertThat(job.runOnce()).isZero();
        assertThat(count()).isZero();
        // A row from before the release (an old switch-on) moved no trial in this release: still nothing
        jdbc.update("INSERT INTO subscription_enforcement (id, started_at) SELECT 1, at - INTERVAL '1 day' "
                + "FROM release_marks WHERE name = 'plans-launch'");
        assertThat(job.runOnce()).isZero();
        jdbc.update("DELETE FROM subscription_enforcement");
        // A server with payments set up starts: the trials count from then, and now the notice goes
        enforcementStarted();
        assertThat(job.runOnce()).isEqualTo(1);
    }

    @Test
    void eachSalonFromBeforeTheReleaseIsToldOnceWithTheReleaseDate() {
        UUID owner = person();
        UUID salon = salon(owner, true, "APPROVED");
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");

        assertThat(job.runOnce()).isEqualTo(1);
        List<Map<String, Object>> sent = jdbc.queryForList("SELECT user_id, title, body, url, channel FROM "
                + "notification_jobs WHERE type = ?", PlanLaunchNoticeJob.TYPE);
        assertThat(sent).as("the owner only, in the app and as a push (no SMS)").singleElement().satisfies(n -> {
            assertThat(n.get("user_id")).isEqualTo(owner);
            assertThat(n.get("title")).isEqualTo("New plans");
            assertThat(n.get("body")).isEqualTo(BODY);
            assertThat(n.get("url")).isEqualTo("/terms");
            assertThat(n.get("channel")).isEqualTo("PUSH");
        });
        assertThat(PlanLaunchNoticeJob.TYPE.length()).isLessThanOrEqualTo(30);
        // Once only: again, and after a restart (the marker is in the database)
        assertThat(job.runOnce()).isZero();
        CLOCK.set(NOW.plusSeconds(86_400));
        assertThat(job.runOnce()).isZero();
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void newSalonsAndSalonsNotLiveArentTold() {
        salon(person(), false, "APPROVED");          // made after the release
        salon(person(), true, "PENDING_VISIT");       // never approved: no trial yet
        salon(person(), true, "SUSPENDED");
        UUID noRow = UUID.randomUUID();               // approved but without a subscription row
        TestData.salon(jdbc, noRow, person());
        jdbc.update("UPDATE shops SET status = 'APPROVED', created_at = ? WHERE id = ?",
                Timestamp.from(Instant.parse("2026-01-05T05:30:00Z")), noRow);
        assertThat(job.runOnce()).isZero();
        assertThat(count()).isZero();
    }

    @Test
    void onlySalonsWhoseTrialIsInEffectAreToldTheyHavePro() {
        // Neha's 1a: the notice promises Pro; a salon paid past its trial's end is still in its trial (told), one
        // whose trial is over isn't
        UUID paidAhead = salon(person(), true, "APPROVED");
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, bookable_until = ? WHERE shop_id = ?",
                Timestamp.from(NOW.plusSeconds(86_400L * 40)), Timestamp.from(NOW.plusSeconds(86_400L * 44)),
                paidAhead);
        UUID over = salon(person(), true, "APPROVED");
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, paid_until = ?, bookable_until = ? "
                        + "WHERE shop_id = ?", Timestamp.from(NOW.minusSeconds(60)),
                Timestamp.from(NOW.plusSeconds(86_400L * 20)), Timestamp.from(NOW.plusSeconds(86_400L * 24)), over);
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT shop_id FROM plan_launch_notices", UUID.class))
                .containsExactly(paidAhead);
        assertThat(subscriptions.whatsAppCap(paidAhead)).as("the trial's").contains(150);
        assertThat(subscriptions.planInEffect(paidAhead)).contains(in.apnidukan.shops.domain.Plan.PRO);
    }

    @Test
    void noMessagesAtNight() {
        salon(person(), true, "APPROVED");
        CLOCK.set(LocalDate.of(2026, 12, 18).atTime(21, 30).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant());
        assertThat(job.runOnce()).isZero();
        CLOCK.set(LocalDate.of(2026, 12, 19).atTime(9, 0).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant());
        assertThat(job.runOnce()).isEqualTo(1);
    }

    @Test
    void twoServersAtOnceTellEachSalonOnceInBatches() throws Exception {
        int salons = 250;   // more than one batch of 200
        for (int i = 0; i < salons; i++) {
            salon(person(), true, "APPROVED");
        }
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> rounds = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                rounds.add(pool.submit(() -> {
                    go.await();
                    return job.runOnce();
                }));
            }
            go.countDown();
            int told = 0;
            for (Future<Integer> f : rounds) {
                told += f.get();
            }
            assertThat(told).isEqualTo(salons);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count()).isEqualTo(salons);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM notification_jobs WHERE type = ?",
                Integer.class, PlanLaunchNoticeJob.TYPE)).isEqualTo(salons);
        assertThat(job.runOnce()).isZero();
    }

    @Test
    void everyLanguageHasTheNoticeWithTheReleaseDate() {
        Text text = Text.of(PlanLaunchNoticeJob.TYPE, Map.of("day", new Day(LocalDate.of(2026, 12, 17), "d MMM yyyy")));
        assertThat(NoticeTexts.title(Language.EN, text)).contains("New plans");
        assertThat(NoticeTexts.body(Language.EN, text)).contains(BODY);
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.title(l, text)).as(l.code()).isPresent();
            assertThat(NoticeTexts.body(l, text)).as(l.code()).hasValueSatisfying(b -> {
                assertThat(b).contains("₹1,999").contains("2026").doesNotContain("{");
                assertThat(b.length()).as("fits notification_jobs.body").isLessThanOrEqualTo(500);
            });
        }
    }

    private int count() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE type = ?", Integer.class,
                PlanLaunchNoticeJob.TYPE);
        return n == null ? 0 : n;
    }

    /** A salon with its owner; before the release (created in January 2026) or now; with a subscription row. */
    private UUID salon(UUID owner, boolean beforeRelease, String status) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, owner);
        Instant created = beforeRelease ? Instant.parse("2026-01-05T05:30:00Z") : Instant.now();
        jdbc.update("UPDATE shops SET status = ?, created_at = ? WHERE id = ?", status, Timestamp.from(created), id);
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?)", id, Timestamp.from(NOW.plusSeconds(86_400L * 20)),
                Timestamp.from(NOW.plusSeconds(86_400L * 24)), Timestamp.from(created), Timestamp.from(created));
        return id;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "95" + String.format("%08d", ++phones));
        return id;
    }
}
