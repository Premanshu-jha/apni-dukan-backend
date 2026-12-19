package in.apnidukan.salon;

import in.apnidukan.common.notify.WhatsAppTemplates;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.helpdesk.service.TicketService;
import in.apnidukan.salon.service.BirthdayJob;
import in.apnidukan.salon.service.WalkInRetentionJob;
import in.apnidukan.salon.service.WalkInWhatsApp;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The walk-in WhatsApp and birthdays (Grow and Pro) end to end: real Postgres and Redis, the real sign-in tokens, a
 * clock the test moves, and a fake in place of the WhatsApp provider's templates (nothing leaves the test).
 *
 * "Now" is Wednesday 16 Dec 2026, 12:00 in India. Sharma Hair is on Grow (a salon_plans row: no subscription here).
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, WalkInWhatsAppIntegrationTest.Fakes.class})
class WalkInWhatsAppIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String PHONE = "9848012345";
    static final String WORDS = "2026-12-17";

    /** One template sent through the fake. */
    record Sent(String phone, WhatsAppTemplates.Kind kind, boolean first, String language, List<String> values) {
    }

    static final List<Sent> SENT = new CopyOnWriteArrayList<>();
    /** Plain texts sent through the fake: "phone text" (the STOP reply). */
    static final List<String> TEXTS = new CopyOnWriteArrayList<>();
    static volatile boolean ready = true;
    /** Templates the fake says aren't named (Sneha's A5b: the reminder's named, the come-back's not). */
    static final java.util.Set<WhatsAppTemplates.Kind> NOT_NAMED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** The STOP reply's template (T5) named and approved in the number's language: off unless a test says so. */
    static volatile boolean stopTemplate = false;
    /** What the fake throws instead of sending (null: it sends). */
    static volatile WhatsAppTemplates.Failed failWith = null;
    /** Run once while the fake provider is being asked (something happening during the call), then cleared. */
    static volatile Runnable duringSend = null;
    /** Run once when the sender next asks whether a template is ready (after its claim check, before it asks). */
    static volatile Runnable onReady = null;

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        WhatsAppTemplates fakeTemplates() {
            return new WhatsAppTemplates() {
                @Override
                public boolean ready(Kind kind, boolean first) {
                    Runnable hook = onReady;
                    if (hook != null) {
                        onReady = null;
                        hook.run();
                    }
                    return ready && !NOT_NAMED.contains(kind) && (kind != Kind.STOPPED || stopTemplate);
                }

                @Override
                public String send(String phone, Kind kind, boolean first, String language, List<String> values) {
                    if (failWith != null) {
                        throw failWith;
                    }
                    Runnable meanwhile = duringSend;
                    if (meanwhile != null) {
                        duringSend = null;
                        meanwhile.run();
                    }
                    SENT.add(new Sent(phone, kind, first, language, List.copyOf(values)));
                    return "wamid.T" + SENT.size();
                }

                @Override
                public boolean textReady() {
                    return ready;
                }

                @Override
                public String sendText(String phone, String text) {
                    TEXTS.add(phone + " " + text);
                    return "wamid.X" + TEXTS.size();
                }
            };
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
    @Autowired WalkInWhatsApp whatsApp;
    @Autowired in.apnidukan.salon.repo.WalkInWhatsAppStore store;
    @Autowired BirthdayJob birthdayJob;
    @Autowired WalkInRetentionJob retention;
    @Autowired TicketService tickets;
    @Autowired in.apnidukan.helpdesk.service.TicketAssigner assigner;
    @Autowired in.apnidukan.helpdesk.repo.TicketStore ticketStore;
    @Autowired in.apnidukan.helpdesk.repo.WhatsAppStore helpdeskWhatsApp;
    @Autowired org.springframework.transaction.support.TransactionOperations ticketTransactions;
    @Autowired java.util.List<in.apnidukan.common.context.AccountDeletionListener> deletions;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID ravi;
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
        SENT.clear();
        TEXTS.clear();
        ready = true;
        NOT_NAMED.clear();
        failWith = null;
        duringSend = null;
        onReady = null;
        stopTemplate = false;
        phones = 0;
        owner = person("Owner");
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Sharma Hair' WHERE id = ?", salon);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        haircut = id(post("/salon/services", service("Haircut", 30, 15000, 21), owner));
        Reply hours = put("/salon/hours", Map.of("days", week()), owner);
        assertThat(hours.status()).as(hours.text()).isEqualTo(200);
        ravi = barber("Ravi");
    }

    // ---------- the tick, the number's state, a kept time's reminder ----------

    @Test
    void aKeptTimeWithAYesGetsItsReminderAnHourBeforeWithTheNoticeOnTheFirstMessage() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        Instant at = NOW.plus(Duration.ofHours(3));   // 3:00 PM
        Reply kept = walkIn(Map.of("phone", "+91 98480 12345", "whatsappOk", true, "waWords", WORDS,
                "name", "Venu", "startAt", at.toString(), "birthdayMonth", 12, "birthdayDay", 20));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        assertThat(Instant.parse((String) map(kept.body()).get("whatsAppReminderAt")))
                .isEqualTo(at.minus(Duration.ofHours(1)));

        Map<String, Object> state = state(PHONE);
        assertThat(state).containsEntry("whatsApp", "YES").containsEntry("available", true)
                .containsEntry("capUsedUp", false);
        assertThat(map(state.get("birthday"))).containsEntry("month", 12).containsEntry("day", 20);
        assertThat(Instant.parse((String) state.get("since"))).isEqualTo(NOW);

        assertThat(whatsApp.runOnce()).isZero();   // not due yet
        CLOCK.set(at.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        // The first message names the salon's page and the walk-in privacy notice (A1)
        assertThat(SENT).containsExactly(new Sent(PHONE, WhatsAppTemplates.Kind.REMINDER, true, "en",
                List.of("Sharma Hair", "3:00 PM", "Ravi", "clozest.in/?from=" + shopCode(),
                        "clozest.in/privacy?lang=en#walk-in")));
        assertThat(count("whatsapp_noticed WHERE phone = '" + PHONE + "'")).isEqualTo(1);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 1)
                .containsEntry("cap", 150);
        assertThat(whatsApp.runOnce()).as("sent once").isZero();
    }

    @Test
    void aTimeKeptWithin75MinutesOrCancelledGetsNoReminder() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        Reply soon = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS,
                "startAt", NOW.plus(Duration.ofMinutes(60)).toString()));
        assertThat(soon.status()).as(soon.text()).isBetween(200, 201);
        assertThat(map(soon.body()).get("whatsAppReminderAt")).isNull();

        Instant at = NOW.plus(Duration.ofHours(4));
        Reply later = walkIn(Map.of("phone", PHONE, "startAt", at.toString()));   // the yes carried over
        assertThat(later.status()).as(later.text()).isBetween(200, 201);
        assertThat(map(later.body()).get("whatsAppReminderAt")).isNotNull();
        Reply cancelled = post("/salon/appointments/" + id(later) + "/cancel", Map.of("reason", "Not coming"),
                owner);
        assertThat(cancelled.status()).as(cancelled.text()).isEqualTo(200);
        CLOCK.set(at.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'CANCELLED'")).isEqualTo(1);
    }

    @Test
    void aYesStaysUntilAnUntickAndTheFirstWordsCoverRemindersOnly() {
        // P5: a new yes needs the current words: none (an older app) or the first words are refused
        for (Map<String, Object> old : List.<Map<String, Object>>of(Map.of("phone", PHONE, "whatsappOk", true),
                Map.of("phone", PHONE, "whatsappOk", true, "waWords", "V1"))) {
            Reply refused = walkIn(old);
            assertThat(refused.status()).as(refused.text()).isEqualTo(400);
            assertThat(refused.code()).isEqualTo("VALIDATION_FAILED");
            assertThat(map(map(refused.body()).get("details"))).containsKey("waWords");
        }
        assertThat(count("appointments WHERE kind = 'WALK_IN'")).as("nothing added").isZero();
        // A yes kept before under the first words keeps working: reminders only, so no birthday with it
        assertThat(walkIn(Map.of("phone", PHONE)).status()).isBetween(200, 201);
        jdbc.update("UPDATE walk_in_contacts SET whatsapp_ok = true, whatsapp_ok_at = now(), whatsapp_ok_by = ?, "
                + "wa_words = 'V1', wa_language = 'en' WHERE phone = ?", owner, PHONE);
        assertThat(state(PHONE)).containsEntry("whatsApp", "YES_OLD_WORDS");
        assertThat(walkIn(Map.of("phone", PHONE)).status()).isBetween(200, 201);
        assertThat(state(PHONE)).as("carried to the next walk-in").containsEntry("whatsApp", "YES_OLD_WORDS");
        // Ticked again under the new words; a later walk-in without the tick keeps it
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        walkIn(Map.of("phone", PHONE));
        assertThat(state(PHONE)).containsEntry("whatsApp", "YES");
        // An explicit no ends it
        walkIn(Map.of("phone", PHONE, "whatsappOk", false));
        assertThat(state(PHONE)).containsEntry("whatsApp", "NO");
        assertThat(walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", "2099-01-01")).status())
                .isEqualTo(400);
    }

    @Test
    void onStartNothingIsQueuedAndTheTickIsNotOffered() {
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS,
                "startAt", NOW.plus(Duration.ofHours(3)).toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        assertThat(map(kept.body()).get("whatsAppReminderAt")).isNull();
        assertThat(state(PHONE)).containsEntry("available", false).containsEntry("capUsedUp", null);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("cap", 0);
    }

    @Test
    void theCapStopsMessagesUntilTheFirstOfNextMonth() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        Instant at = NOW.plus(Duration.ofHours(3));
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        assertThat(state(PHONE)).containsEntry("capUsedUp", true);
        CLOCK.set(at.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'CAP'")).isEqualTo(1);
    }

    /**
     * The salon's plan from a subscription row instead of salon_plans: in its Pro trial to {@code trialEnds} (paid:
     * null), or a paid Pro month to {@code paidUntil}.
     */
    private void subscription(Instant trialEnds, Instant paidUntil) {
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        Instant access = paidUntil != null && paidUntil.isAfter(trialEnds) ? paidUntil : trialEnds;
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, paid_until, paid_plan, plan, "
                        + "bookable_until, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, now(), now())", salon,
                Timestamp.from(trialEnds), paidUntil == null ? null : Timestamp.from(paidUntil),
                paidUntil == null ? null : "PRO", paidUntil == null ? null : "PRO",
                Timestamp.from(access.plus(Duration.ofDays(4))));
    }

    @Test
    void aTrialSalonAt150IsSkippedForTheCapOnTheSendPath() {
        // Neha's 5a: the free trial has Pro's features and Grow's 150 a month, checked again just before sending
        cameBefore(PHONE);
        Instant due = keptTime();
        subscription(NOW.plus(Duration.ofDays(20)), null);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("cap", 150);
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'CAP'")).isEqualTo(1);
    }

    @Test
    void aPaidProSalonAt150StillSends() {
        // A paid Pro month: 300 a month, so the 151st goes
        cameBefore(PHONE);
        Instant due = keptTime();
        subscription(NOW.minus(Duration.ofDays(10)), NOW.plus(Duration.ofDays(20)));
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("cap", 300);
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT sent FROM whatsapp_month_counts WHERE shop_id = ? "
                + "AND month = DATE '2026-12-01'", Integer.class, salon)).isEqualTo(151);
    }

    @Test
    void aTrialSalonsMonthStartsAgainAtMidnightIndiaTimeOnTheFirstOnTheSendPath() {
        cameBefore(PHONE);
        keptTime();
        subscription(Instant.parse("2027-01-20T04:30:00Z"), null);
        String id = jdbc.queryForObject("SELECT ref_id::text FROM whatsapp_messages WHERE kind = 'REMINDER'",
                String.class);
        // The kept time moved to 1:01 AM on 1 Jan, India time (still 31 Dec in UTC): its reminder at 12:01 AM
        Instant start = Instant.parse("2026-12-31T19:31:00Z");
        jdbc.update("UPDATE appointments SET starts_at = ?, ends_at = ? WHERE id = ?::uuid", Timestamp.from(start),
                Timestamp.from(start.plus(Duration.ofMinutes(30))), id);
        jdbc.update("UPDATE whatsapp_messages SET send_at = ? WHERE kind = 'REMINDER'",
                Timestamp.from(start.minus(Duration.ofHours(1))));
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        // 11:59 PM on 31 Dec India time: December's 150 of the trial's 150 used
        CLOCK.set(Instant.parse("2026-12-31T18:29:00Z"));
        assertThat(whatsApp.month(salon)).isEqualTo(new WalkInWhatsApp.MonthView(150, 150,
                java.time.LocalDate.of(2026, 12, 1), true));
        // 12:01 AM on 1 Jan India time: January's month, from none; the reminder goes and counts there
        CLOCK.set(Instant.parse("2026-12-31T18:31:00Z"));
        assertThat(whatsApp.month(salon)).isEqualTo(new WalkInWhatsApp.MonthView(0, 150,
                java.time.LocalDate.of(2027, 1, 1), true));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sent FROM whatsapp_month_counts WHERE shop_id = ? "
                + "AND month = DATE '2027-01-01'", Integer.class, salon)).isEqualTo(1);
    }

    // ---------- Sneha's QA review (fix/full-review-qa) ----------

    @Test
    void aReassignedKeptWalkInsReminderNamesTheNewBarber() {
        // A1: the barber is named when the reminder goes, not when it was queued
        cameBefore(PHONE);
        Instant due = keptTime();   // with Ravi
        UUID imran = barber("Imran");
        String id = jdbc.queryForObject("SELECT ref_id::text FROM whatsapp_messages WHERE kind = 'REMINDER'",
                String.class);
        Reply moved = post("/salon/appointments/" + id + "/reassign", Map.of("staffId", imran.toString()), owner);
        assertThat(moved.status()).as(moved.text()).isEqualTo(200);
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).singleElement().satisfies(m -> assertThat(m.values().get(2)).isEqualTo("Imran"));
    }

    @Test
    void aSalonPastItsTrialWithProAutoPayOnItsWayIsSkippedAt150() {
        // A2: one rule (PlanRules.whatsAppCap): Pro's features from the AutoPay on its way, the trial's 150 until a
        // paid month is recorded, on the send path too
        cameBefore(PHONE);
        Instant due = keptTime();
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        Instant trialEnd = NOW.minus(Duration.ofHours(2));
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, plan, "
                        + "razorpay_subscription_id, razorpay_status, subscription_made_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'PRO', 'sub_ONITSWAY', 'AUTHENTICATED', ?, now(), now())", salon,
                Timestamp.from(trialEnd), Timestamp.from(trialEnd.plus(Duration.ofDays(4))),
                Timestamp.from(NOW.minus(Duration.ofDays(10))));
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("cap", 150);
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'CAP'")).isEqualTo(1);
    }

    @Test
    void aNumberMessagedTodayHasNoReminderLineAndIsNotCountedUntilTheNextIndiaDay() {
        // Sneha's A5a: wouldGo's 1-an-India-day check, for Due's count, the kept time's line and the send itself
        dueComeBack();
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).containsEntry("auto", 1);
        // A message went to the number an hour ago (11 AM India time, the same India day)
        sentEarlier("COME_BACK", NOW.minus(Duration.ofHours(1)));
        CLOCK.advance(Duration.ofMinutes(6));   // past the Dashboard's 5 minutes kept
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).as("1 a day: not counted")
                .containsEntry("auto", 0);
        // 00:01 India time the next day: counted again
        CLOCK.set(india("2026-12-17T00:01"));
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).containsEntry("auto", 1);
        // A kept time later that first day (3 PM; its reminder at 2 PM): no line while the day's message is there
        CLOCK.set(NOW.plus(Duration.ofMinutes(7)));
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        String id = (String) map(kept.body()).get("id");
        UUID walkIn = UUID.fromString(id);
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND status = 'WAITING'")).isEqualTo(1);
        assertThat(reminderLine(id)).as("1 a day: no line").isNull();
        // ...back at 00:01 India time the next day (read as the screens do)
        CLOCK.set(india("2026-12-17T00:01"));
        assertThat(whatsApp.remindersFor(List.of(walkIn))).containsKey(walkIn);
        // At its send time on the day of that message: skipped, LIMIT
        CLOCK.set(at.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND status = 'SKIPPED' AND reason = 'LIMIT'"))
                .isEqualTo(1);
        assertThat(SENT).isEmpty();
    }

    @Test
    void dueCountsNoWalkInWhileTheComeBackTemplateIsntNamed() {
        // Sneha's A5b: the reminder's templates named (WhatsApp live) but not the come-back's: decide() would refuse
        // the come-back as NOT_SET_UP, so Due doesn't count it
        dueComeBack();
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).containsEntry("auto", 1);
        NOT_NAMED.add(WhatsAppTemplates.Kind.COME_BACK);
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(whatsApp.live()).isTrue();
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).containsEntry("auto", 0);
        // ...and when it is due, decide() refuses it the same way
        waiting(PHONE, "COME_BACK", List.of("Haircut", "Sharma Hair"), CLOCK.instant());
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE kind = 'COME_BACK' AND status = 'SKIPPED' AND reason = 'NOT_SET_UP'"))
                .isEqualTo(1);
        // Named: counted again
        NOT_NAMED.clear();
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).containsEntry("auto", 1);
    }

    /** A walk-in of the number 18 days ago (Haircut, 21 days): its come-back due in 3 days, on Due. */
    private void dueComeBack() {
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(18)));
        UUID visit = jdbc.queryForObject("SELECT appointment_id FROM walk_in_contacts WHERE phone = ? "
                + "ORDER BY created_at DESC LIMIT 1", UUID.class, PHONE);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "VALUES (?, ?, ?, ?, ?)", visit, salon, PHONE, Timestamp.from(NOW.minus(Duration.ofDays(18))),
                Timestamp.from(NOW.plus(Duration.ofDays(3))));
    }

    @Test
    void theDashboardsRemindCountLeavesOutWalkInsWhenTheMonthIsUsedUp() {
        // A5: the Dashboard's "Clozest reminds" counts only walk-ins a message would really go to (the sending rule)
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(18)));   // Haircut, 21 days: due in 3 days
        UUID visit = jdbc.queryForObject("SELECT appointment_id FROM walk_in_contacts WHERE phone = ? "
                + "ORDER BY created_at DESC LIMIT 1", UUID.class, PHONE);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "VALUES (?, ?, ?, ?, ?)", visit, salon, PHONE, Timestamp.from(NOW.minus(Duration.ofDays(18))),
                Timestamp.from(NOW.plus(Duration.ofDays(3))));
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).containsEntry("auto", 1);
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        CLOCK.advance(Duration.ofMinutes(6));   // past the Dashboard's 5 minutes kept
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).as("the month used up")
                .containsEntry("auto", 0);
        // ...and a number at its 4 messages this month is left out the same way
        jdbc.update("DELETE FROM whatsapp_month_counts");
        for (String at : List.of("2026-12-02T05:00:00Z", "2026-12-05T05:00:00Z", "2026-12-08T05:00:00Z",
                "2026-12-11T05:00:00Z")) {
            sentEarlier("COME_BACK", Instant.parse(at));
        }
        CLOCK.advance(Duration.ofMinutes(6));
        assertThat(map(map(get("/salon/dashboard", owner).body()).get("due"))).as("4 this month")
                .containsEntry("auto", 0);
    }

    @Test
    void aTimeKeptExactly75MinutesAheadGetsNoReminderAndOneKept75MinutesAndASecondAheadDoes() {
        // A3: only kept MORE than 75 minutes ahead (REMIND_IF_AHEAD)
        String other = "9848012346";
        cameBefore(PHONE);
        cameBefore(other);
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS,
                "startAt", NOW.plus(Duration.ofMinutes(75)).toString()));
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER'")).as("75:00 ahead").isZero();
        Instant start = NOW.plus(Duration.ofMinutes(105));
        CLOCK.set(start.minus(Duration.ofMinutes(75)).minusSeconds(1));
        walkIn(Map.of("phone", other, "whatsappOk", true, "waWords", WORDS, "startAt", start.toString()));
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND phone = '" + other + "'"))
                .as("75:01 ahead").isEqualTo(1);
    }

    @Test
    void aKeptWalkInStartedEarlyIsChangedAndOneDueAfterItsStartIsLate() {
        // A4: started early (in the chair before its reminder): SKIPPED CHANGED
        cameBefore(PHONE);
        Instant due = keptTime();
        jdbc.update("UPDATE appointments SET status = 'IN_SERVICE', started_at = ? WHERE id = (SELECT ref_id FROM "
                + "whatsapp_messages WHERE kind = 'REMINDER')", Timestamp.from(NOW));
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'CHANGED'")).isEqualTo(1);
        // The LATE check: a reminder still waiting at its walk-in's start time (the job was down) never goes
        jdbc.update("DELETE FROM whatsapp_messages");
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE status = 'IN_SERVICE'");
        String other = "9848012346";
        cameBefore(other);
        CLOCK.set(NOW);
        Instant otherDue = keptTimeFor(other, NOW.plus(Duration.ofHours(4)));
        CLOCK.set(otherDue.plus(Duration.ofHours(1)));   // the walk-in's own start
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'LATE'")).isEqualTo(1);
        assertThat(SENT).isEmpty();
    }

    @Test
    void comeBacksGoUntil2059ThenWaitForTenTheNextDayAndAWishAfter2059IsLate() {
        // A4: the sending hours end at 21:00 India time
        List<String> numbers = List.of("9848012346", "9848012347", "9848012348", "9848012349");
        numbers.forEach(this::cameBefore);
        Instant at2059 = india("2026-12-16T20:59");
        Instant at2100 = india("2026-12-16T21:00");
        waiting(numbers.get(0), "COME_BACK", List.of("Haircut", "Sharma Hair"), at2059);
        waiting(numbers.get(2), "BIRTHDAY", List.of("Venu", "Sharma Hair"), india("2026-12-16T10:00"));
        CLOCK.set(at2059);
        assertThat(whatsApp.runOnce()).as("20:59: the come-back and the wish").isEqualTo(2);
        waiting(numbers.get(1), "COME_BACK", List.of("Haircut", "Sharma Hair"), at2059);
        waiting(numbers.get(3), "BIRTHDAY", List.of("Venu", "Sharma Hair"), india("2026-12-16T10:00"));
        CLOCK.set(at2100);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(jdbc.queryForMap("SELECT status, send_at FROM whatsapp_messages WHERE phone = ?", numbers.get(1)))
                .containsEntry("status", "WAITING")
                .containsEntry("send_at", Timestamp.from(india("2026-12-17T10:00")));
        assertThat(jdbc.queryForMap("SELECT status, reason FROM whatsapp_messages WHERE phone = ?", numbers.get(3)))
                .containsEntry("status", "SKIPPED").containsEntry("reason", "LATE");
    }

    @Test
    void messagesGoAfter90DaysComeBacksAfter12MonthsAndWishesBeforeLastYear() {
        // B1: WalkInRetentionJob's three lines, each a day either side
        cameBefore(PHONE);
        for (int days : new int[] {89, 91}) {
            jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                            + "status, created_at, updated_at) VALUES (?, ?, ?, 'COME_BACK', ?, 'en', "
                            + "ARRAY['Haircut', 'Sharma Hair'], ?, 'SENT', ?, ?)", UUID.randomUUID(), salon, PHONE,
                    UUID.randomUUID(), Timestamp.from(NOW.minus(Duration.ofDays(days))),
                    Timestamp.from(NOW.minus(Duration.ofDays(days))), Timestamp.from(NOW.minus(Duration.ofDays(days))));
        }
        UUID kept = UUID.randomUUID();
        UUID gone = UUID.randomUUID();
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at) VALUES (?, ?, ?, ?), "
                        + "(?, ?, ?, ?)", kept, salon, PHONE, Timestamp.from(NOW.minus(Duration.ofDays(364))), gone,
                salon, PHONE, Timestamp.from(NOW.minus(Duration.ofDays(366))));
        jdbc.update("INSERT INTO birthday_sent (shop_id, who, year, sent_at) VALUES (?, ?, 2025, ?), (?, ?, 2024, ?)",
                salon, "P" + PHONE, Timestamp.from(NOW.minus(Duration.ofDays(300))), salon, "P" + PHONE,
                Timestamp.from(NOW.minus(Duration.ofDays(700))));
        retention.runOnce();
        assertThat(jdbc.queryForList("SELECT created_at FROM whatsapp_messages", Timestamp.class))
                .containsExactly(Timestamp.from(NOW.minus(Duration.ofDays(89))));
        assertThat(jdbc.queryForList("SELECT appointment_id FROM walk_in_follow_ups", UUID.class)).containsExactly(kept);
        assertThat(jdbc.queryForList("SELECT year FROM birthday_sent", Integer.class)).as("last year's stays")
                .containsExactly(2025);
    }

    @Test
    void aNumberGoesExactlyTwelveMonthsAfterItsLastVisit() {
        // B2: 364 days and 23 hours after its last visit it stays; 365 days and a second after, it goes
        String stays = "9848012346";
        String goes = "9848012347";
        pastWalkIn(stays, NOW.minus(Duration.ofDays(364)).minus(Duration.ofHours(23)));
        pastWalkIn(goes, NOW.minus(Duration.ofDays(365)).minusSeconds(1));
        retention.runOnce();
        assertThat(count("walk_in_contacts WHERE phone = '" + stays + "'")).isEqualTo(1);
        assertThat(count("walk_in_contacts WHERE phone = '" + goes + "'")).isZero();
    }

    @Test
    void theHourOfNumbersStartsAtTheFirstAndLaterNumbersDontStretchIt() {
        // H1: the set's hour runs from its first number (PEXPIRE only when it has none), never pushed on
        assertThat(post("/salon/walk-ins/number", Map.of("phone", number(1)), owner).status()).isEqualTo(200);
        String key = "rl:number-set:" + owner;
        Long first = redis.getExpire(key);
        assertThat(first).isBetween(3590L, 3600L);
        redis.expire(key, Duration.ofSeconds(100));   // as if most of the hour had gone
        assertThat(post("/salon/walk-ins/number", Map.of("phone", number(2)), owner).status()).isEqualTo(200);
        assertThat(redis.getExpire(key)).as("a later number keeps the first's hour").isBetween(1L, 100L);
        assertThat(redis.opsForSet().size(key)).isEqualTo(2L);
    }

    /** A walk-in of {@code phone} kept for {@code start} with Ravi, with its yes; returns when its reminder is due. */
    private Instant keptTimeFor(String phone, Instant start) {
        Reply kept = walkIn(Map.of("phone", phone, "whatsappOk", true, "waWords", WORDS, "startAt", start.toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        return start.minus(Duration.ofHours(1));
    }

    /** A message waiting to go to {@code phone} at {@code sendAt} (as the jobs queue them). */
    private void waiting(String phone, String kind, List<String> params, Instant sendAt) {
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, status, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'en', ?::text[], ?, 'WAITING', ?, ?)",
                UUID.randomUUID(), salon, phone, kind, "COME_BACK".equals(kind) ? UUID.randomUUID() : null,
                "{" + String.join(",", params.stream().map(v -> "\"" + v + "\"").toList()) + "}",
                Timestamp.from(sendAt), Timestamp.from(sendAt), Timestamp.from(sendAt));
    }

    private static Instant india(String localTime) {
        return java.time.LocalDateTime.parse(localTime).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant();
    }

    @Test
    void theReminderLineShowsOnlyWhileTheReminderWouldGo() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        assertThat(map(kept.body()).get("whatsAppReminderAt")).isNotNull();
        String id = (String) map(kept.body()).get("id");
        assertThat(reminderLine(id)).isNotNull();
        long seq = changeSeq(id);
        // The month used up by other messages: the line goes (it wouldn't be sent)
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        assertThat(reminderLine(id)).isNull();
        jdbc.update("DELETE FROM whatsapp_month_counts");
        assertThat(reminderLine(id)).isNotNull();
        // STOP: cancelled, and the walk-in's row moved so the day screens' deltas show it again without the line
        stopOrStart("STOP");
        assertThat(reminderLine(id)).isNull();
        assertThat(changeSeq(id)).isGreaterThan(seq);
        // A new kept time for a STOPPED number: nothing queued, no line
        Reply later = walkIn(Map.of("phone", PHONE, "startAt", at.plus(Duration.ofHours(1)).toString()));
        assertThat(later.status()).as(later.text()).isBetween(200, 201);
        assertThat(map(later.body()).get("whatsAppReminderAt")).isNull();
        assertThat(count("whatsapp_messages WHERE status = 'WAITING' AND kind <> 'STOPPED'")).isZero();
    }

    @Test
    void theOneMessageThatUsesTheMonthUpMovesTheSalonsWaitingReminders() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        cameBefore("9848099999");
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply first = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        Reply second = walkIn(Map.of("phone", "9848099999", "whatsappOk", true, "waWords", WORDS,
                "startAt", at.plus(Duration.ofHours(2)).toString()));
        String waiting = (String) map(second.body()).get("id");
        long seq = changeSeq(waiting);
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 149)",
                salon);
        CLOCK.set(at.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isEqualTo(1);   // the first: the 150th of the month
        assertThat(map(first.body()).get("whatsAppReminderAt")).isNotNull();
        assertThat(changeSeq(waiting)).isGreaterThan(seq);
        assertThat(reminderLine(waiting)).isNull();
    }

    @Test
    void untickingAtALaterWalkInTakesTheKeptTimesReminderLineAway() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        String id = (String) map(kept.body()).get("id");
        long seq = changeSeq(id);
        walkIn(Map.of("phone", PHONE, "whatsappOk", false));
        assertThat(reminderLine(id)).isNull();
        assertThat(changeSeq(id)).isGreaterThan(seq);
        CLOCK.set(at.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NO_YES'")).isEqualTo(1);
    }

    /** The walk-in's whatsAppReminderAt as the salon's screens get it now. */
    private Object reminderLine(String walkInId) {
        Reply up = get("/salon/upcoming", owner);
        assertThat(up.status()).as(up.text()).isEqualTo(200);
        Object items = up.body() instanceof Map<?, ?> m ? m.get("items") : up.body();
        return ((List<?>) items).stream().map(WalkInWhatsAppIntegrationTest::map)
                .filter(a -> walkInId.equals(a.get("id"))).findFirst()
                .orElseThrow(() -> new AssertionError("not on Upcoming: " + up.text())).get("whatsAppReminderAt");
    }

    private long changeSeq(String id) {
        Long n = jdbc.queryForObject("SELECT change_seq FROM appointments WHERE id = ?::uuid", Long.class, id);
        return n == null ? 0 : n;
    }

    @Test
    void notSetUpYetNoWhatsAppIsPromisedNothingIsSentAndNothingFails() {
        // Deepak 3: no provider or templates yet (application.properties' walk-in templates empty)
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        ready = false;
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        assertThat(map(kept.body()).get("whatsAppReminderAt")).as("no reminder promised").isNull();
        assertThat(count("whatsapp_messages")).as("nothing queued").isZero();
        assertThat(state(PHONE)).as("the tick and its lines hidden").containsEntry("available", false);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("live", false);
        UUID support = supportPerson();
        Reply system = send(HttpMethod.GET, "/admin/system/whatsapp", null, token(support, true), null);
        assertThat(system.status()).as(system.text()).isEqualTo(200);
        assertThat(map(system.body())).containsOnlyKeys("live").containsEntry("live", false);
        assertThat(send(HttpMethod.GET, "/admin/system/whatsapp", null, token(owner, false), null).status())
                .as("the team's only").isEqualTo(403);

        // Set up: the same screens say it goes
        ready = true;
        assertThat(state(PHONE)).containsEntry("available", true);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("live", true);
        assertThat(map(send(HttpMethod.GET, "/admin/system/whatsapp", null, token(support, true), null).body()))
                .containsEntry("live", true);
        Instant later = NOW.plus(Duration.ofHours(5));
        Reply second = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt",
                later.toString()));
        String id = (String) map(second.body()).get("id");
        assertThat(map(second.body()).get("whatsAppReminderAt")).isNotNull();

        // Taken off again (a template pulled): the waiting reminder's line goes, and when due it is skipped
        ready = false;
        assertThat(reminderLine(id)).isNull();
        CLOCK.set(later.minus(Duration.ofHours(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NOT_SET_UP'")).isEqualTo(1);
        assertThat(count("whatsapp_month_counts WHERE sent > 0")).isZero();
        assertThat(SENT).isEmpty();
    }

    // ---------- STOP and START ----------

    @Test
    void stopCancelsWaitingMessagesAndDeletesBirthdaysAtEverySalonAndStartBringsTheYesBack() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        Instant at = NOW.plus(Duration.ofHours(3));
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString(),
                "birthdayMonth", 7, "birthdayDay", 14));
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 1, 1, ?, now())", UUID.randomUUID(), PHONE, owner);   // another salon's
        stopOrStart("STOP");
        assertThat(count("walk_in_birthdays")).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'CANCELLED' AND reason = 'STOPPED'")).isEqualTo(1);
        assertThat(state(PHONE)).containsEntry("whatsApp", "STOPPED");
        assertThat(count("tickets")).as("never a support question").isZero();

        stopOrStart("start.");
        assertThat(state(PHONE)).containsEntry("whatsApp", "YES");
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).extracting(Sent::kind).containsExactly(WhatsAppTemplates.Kind.STARTED);
        // T4 once (21.8); the STOP reply not sent once they started again (it would be wrong now)
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).hasSize(1);
        assertThat(count("whatsapp_messages WHERE kind = 'STARTED'")).isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE kind = 'STOPPED' AND status = 'SKIPPED' AND reason = 'STARTED'"))
                .isEqualTo(1);
        assertThat(TEXTS).isEmpty();
        assertThat(count("tickets")).isZero();
    }

    // ---------- the backend review panel (Arjun's department) ----------

    /** A kept time at 3:00 PM with the number's yes; returns when its reminder is due. */
    private Instant keptTime() {
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        return at.minus(Duration.ofHours(1));
    }

    @Test
    void aSendWithNoAnswerIsNeverSentAgainAndKeepsItsCountWhileAClearRefusalIsTriedAgain() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        CLOCK.set(keptTime());
        // N4: the provider never answered: it may have gone, so it is never sent again and the month keeps it
        failWith = new WhatsAppTemplates.Failed("NO_ANSWER", true, true);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'UNKNOWN' AND reason = 'NO_ANSWER'")).isEqualTo(1);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 1);
        failWith = null;
        CLOCK.advance(Duration.ofMinutes(30));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();

        // A clear answer (busy): tried again later, and not counted meanwhile
        waitingAgain();
        jdbc.update("DELETE FROM whatsapp_month_counts");
        failWith = new WhatsAppTemplates.Failed("HTTP_503", true);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'WAITING' AND tries = 1")).isEqualTo(1);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 0);
    }

    @Test
    void aServerWhoseClaimWasTakenOverCarriesOnButNeverSends() {
        // Sneha's S1: this server claimed the reminder and checked its claim; then (a long pause) the claim ran out
        // and another server took the message over. Carrying on, this server must not send it, nor count it.
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        CLOCK.set(keptTime());
        Instant otherServersClaim = CLOCK.instant().plusSeconds(7);
        onReady = () -> {
            // the other server, in its own transaction (its own thread), as on another machine
            Thread other = new Thread(() -> jdbc.update("UPDATE whatsapp_messages SET claimed_at = ? "
                    + "WHERE status = 'SENDING'", Timestamp.from(otherServersClaim)));
            other.start();
            try {
                other.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(onReady).as("the sender got as far as the hook").isNull();
        assertThat(SENT).as("asking() saw the claim wasn't ours any more").isEmpty();
        assertThat(jdbc.queryForObject("SELECT status || ' ' || (claimed_at = ?) || ' ' || (asked_at IS NULL) "
                + "FROM whatsapp_messages", String.class, Timestamp.from(otherServersClaim)))
                .as("left to the other server, untouched").isEqualTo("SENDING true true");
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 0);

        // And the claim check itself: a claim taken over is no longer this server's, to check or to ask with
        jdbc.update("UPDATE whatsapp_messages SET status = 'WAITING', claimed_at = NULL, send_at = ?",
                Timestamp.from(CLOCK.instant()));
        List<in.apnidukan.salon.repo.WalkInWhatsAppStore.Message> mine = store.claimDue(CLOCK.instant(), 10);
        assertThat(mine).hasSize(1);
        UUID id = mine.get(0).id();
        assertThat(store.stillClaimed(id, CLOCK.instant())).isTrue();
        jdbc.update("UPDATE whatsapp_messages SET claimed_at = ? WHERE id = ?", Timestamp.from(otherServersClaim), id);
        assertThat(store.stillClaimed(id, CLOCK.instant())).isFalse();
        assertThat(store.asking(id, CLOCK.instant(), CLOCK.instant())).isFalse();
        assertThat(SENT).isEmpty();
    }

    @Test
    void theStartAndStopRepliesAreOneANumberADayEvenWhenTwoArriveAtOnce() {
        // Neha's L3: both servers passed the "already today?" check; the day's unique key lets one in
        java.time.LocalDate today = java.time.LocalDate.of(2026, 12, 17);
        for (String kind : List.of("STARTED", "STOPPED")) {
            assertThat(store.queueOncePerDay(UUID.randomUUID(), PHONE, kind, "en", today, NOW)).isTrue();
            assertThat(store.queueOncePerDay(UUID.randomUUID(), PHONE, kind, "en", today, NOW)).as(kind).isFalse();
            assertThat(store.queueOncePerDay(UUID.randomUUID(), PHONE, kind, "en", today.plusDays(1), NOW)).isTrue();
        }
        assertThat(count("whatsapp_messages WHERE kind = 'STARTED'")).isEqualTo(2);
        // A cancelled one (a STOP cancelled the START's reply) doesn't hold the day
        jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED' WHERE kind = 'STARTED' AND answer_day = ?",
                today);
        assertThat(store.queueOncePerDay(UUID.randomUUID(), PHONE, "STARTED", "en", today, NOW)).isTrue();
        // Two at once, really: one row
        String other = "9848011111";
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Boolean>> both = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                both.add(two.submit(() -> {
                    go.await();
                    return store.queueOncePerDay(UUID.randomUUID(), other, "STARTED", "en", today, NOW);
                }));
            }
            go.countDown();
            List<Boolean> results = new ArrayList<>();
            for (java.util.concurrent.Future<Boolean> f : both) {
                results.add(f.get(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(results).containsExactlyInAnyOrder(true, false);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            two.shutdownNow();
        }
        assertThat(count("whatsapp_messages WHERE phone = '" + other + "'")).isEqualTo(1);
    }

    @Test
    void aBatchStillBeingSentIsNotTakenAgainByAnotherServer() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        CLOCK.set(keptTime());
        // Another server claimed it a minute ago and is asking the provider now (a slow answer)
        jdbc.update("UPDATE whatsapp_messages SET status = 'SENDING', claimed_at = ?, asked_at = ?",
                Timestamp.from(CLOCK.instant().minus(Duration.ofMinutes(1))),
                Timestamp.from(CLOCK.instant().minus(Duration.ofMinutes(1))));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SENDING'")).isEqualTo(1);
        // Its claim runs out with the provider asked: UNKNOWN, never sent by this server either
        CLOCK.advance(Duration.ofMinutes(10));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'UNKNOWN'")).isEqualTo(1);
    }

    @Test
    void aMessageClaimedByAStoppedServerGoesOnceAfterTenMinutesNotBefore() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        CLOCK.set(keptTime().plus(Duration.ofMinutes(1)));
        // A server claimed it and stopped before asking the provider
        jdbc.update("UPDATE whatsapp_messages SET status = 'SENDING', claimed_at = ?",
                Timestamp.from(CLOCK.instant().minus(Duration.ofMinutes(5))));
        assertThat(whatsApp.runOnce()).isZero();
        CLOCK.advance(Duration.ofMinutes(6));   // claimed 11 minutes ago
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).hasSize(1);
    }

    @Test
    void aStopAfterTheMessageWasClaimedStillStopsIt() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        CLOCK.set(keptTime());
        // Claimed (by a server that then stopped), not asked: a STOP cancels only waiting ones...
        jdbc.update("UPDATE whatsapp_messages SET status = 'SENDING', claimed_at = ?",
                Timestamp.from(CLOCK.instant().minus(Duration.ofMinutes(11))));
        stopOrStart("STOP");
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND status = 'SENDING'")).isEqualTo(1);
        // ...and the check just before it goes stops it
        whatsApp.runOnce();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND status = 'SKIPPED' AND reason = 'STOPPED'"))
                .isEqualTo(1);
    }

    @Test
    void aStopGetsItsPlainReplyOnceNeverCountedAndOneStartAnswerAnIndiaDayInTheYesLanguage() {
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        jdbc.update("UPDATE walk_in_contacts SET wa_language = 'te' WHERE phone = ?", PHONE);
        stopOrStart("STOP");
        stopOrStart("STOP");   // again the same day: one reply
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(TEXTS).containsExactly(PHONE + " Done. You won't get WhatsApp messages from Clozest any more. "
                + "To get them again, send START to this number.");
        assertThat(count("whatsapp_month_counts WHERE sent > 0")).as("never a salon's").isZero();
        // START, STOP, START the same India day: one T4, in the language of the number's latest yes (A6)
        stopOrStart("START");
        stopOrStart("STOP");
        stopOrStart("START");
        whatsApp.runOnce();
        assertThat(SENT).containsExactly(new Sent(PHONE, WhatsAppTemplates.Kind.STARTED, true, "te", List.of()));
        assertThat(count("whatsapp_messages WHERE kind = 'STARTED' AND status = 'SENT'")).isEqualTo(1);
        stopOrStart("STOP");
        stopOrStart("START");
        assertThat(count("whatsapp_messages WHERE kind = 'STARTED' AND status <> 'CANCELLED'")).as("one a day")
                .isEqualTo(1);
        // The next India day (midnight in India): STOP and START are answered again
        CLOCK.set(Instant.parse("2026-12-16T18:31:00Z"));
        stopOrStart("STOP");
        stopOrStart("START");
        assertThat(count("whatsapp_messages WHERE kind = 'STARTED' AND status <> 'CANCELLED'")).isEqualTo(2);
        assertThat(count("whatsapp_messages WHERE kind = 'STOPPED'")).isEqualTo(2);
    }

    @Test
    void theStopReplyGoesInTheYesLanguageWhenItsTemplateIsThereAndStartWorksInThatLanguage() {
        // Deepak 9/10: the number said yes in Telugu; T5's template is approved in Telugu
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        jdbc.update("UPDATE walk_in_contacts SET wa_language = 'te' WHERE phone = ?", PHONE);
        stopTemplate = true;
        stopOrStart("ఆపు");
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).containsExactly(new Sent(PHONE, WhatsAppTemplates.Kind.STOPPED, false, "te", List.of()));
        assertThat(TEXTS).isEmpty();
        assertThat(count("whatsapp_month_counts WHERE sent > 0")).as("never a salon's").isZero();
        // START in Telugu: WhatsApp from the salons again, and T4 in Telugu
        stopOrStart("ప్రారంభించండి");
        assertThat(state(PHONE)).containsEntry("whatsApp", "YES");
        whatsApp.runOnce();
        assertThat(SENT).extracting(Sent::kind).containsExactly(WhatsAppTemplates.Kind.STOPPED,
                WhatsAppTemplates.Kind.STARTED);
        // A number whose yes is in English: the plain English reply, as before, even with the template there
        String other = "9848012399";
        walkIn(Map.of("phone", other, "whatsappOk", true, "waWords", WORDS));
        jdbc.update("UPDATE walk_in_contacts SET wa_language = 'en' WHERE phone = ?", other);
        stopOrStart(other, "STOP");
        whatsApp.runOnce();
        assertThat(TEXTS).singleElement().asString().startsWith(other + " Done. You won't get WhatsApp messages");
    }

    @Test
    void aSalonSendsOneNumberAtMostOneMessageADayAndFourAMonth() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        Instant due = keptTime();
        // Already one today from this salon to this number (T1 to T3 together)
        sentEarlier("COME_BACK", NOW.minus(Duration.ofHours(1)));
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'LIMIT'")).isEqualTo(1);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 0);

        // Four this month on earlier days: skipped too
        jdbc.update("DELETE FROM whatsapp_messages WHERE kind <> 'REMINDER'");
        for (int d = 2; d <= 5; d++) {
            sentEarlier("BIRTHDAY", Instant.parse("2026-12-0" + d + "T06:30:00Z"));
        }
        waitingAgain();
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'LIMIT'")).isEqualTo(1);
        // Three this month: it goes
        jdbc.update("DELETE FROM whatsapp_messages WHERE kind = 'BIRTHDAY' AND updated_at < '2026-12-03'");
        waitingAgain();
        assertThat(whatsApp.runOnce()).isEqualTo(1);
    }

    @Test
    void theStopCheckComesBeforeTheNumbersLimit() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        Instant due = keptTime();
        sentEarlier("COME_BACK", NOW.minus(Duration.ofHours(1)));
        CLOCK.set(due);
        // Claimed by a server that stopped (so the STOP doesn't cancel it), then STOP: over the limit and stopped
        jdbc.update("UPDATE whatsapp_messages SET status = 'SENDING', claimed_at = ? WHERE kind = 'REMINDER'",
                Timestamp.from(due.minus(Duration.ofMinutes(11))));
        stopOrStart("STOP");
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND reason = 'STOPPED'")).isEqualTo(1);
    }

    @Test
    void aMessageWhoseSalonRowIsGoneIsSkippedNeverSentWithFromZero() {
        // A waiting come-back for a salon id no shop row has (the first message to the number: it would carry the
        // salon's link): skipped, nothing sent, nothing counted, never a "?from=0"
        UUID gone = UUID.randomUUID();
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                        + "status, created_at, updated_at) VALUES (?, ?, ?, 'COME_BACK', ?, 'en', "
                        + "ARRAY['Haircut', 'Old Salon'], ?, 'WAITING', ?, ?)", UUID.randomUUID(), gone, PHONE,
                UUID.randomUUID(), Timestamp.from(NOW), Timestamp.from(NOW), Timestamp.from(NOW));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NO_SALON'")).isEqualTo(1);
        assertThat(count("whatsapp_month_counts")).isZero();
    }

    @Test
    void theMonthsCountStartsAgainAtMidnightIndiaTimeOnTheFirst() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        CLOCK.set(Instant.parse("2026-12-31T18:29:00Z"));   // 11:59 PM on 31 Dec, India time
        assertThat(whatsApp.month(salon)).isEqualTo(new WalkInWhatsApp.MonthView(150, 150,
                java.time.LocalDate.of(2026, 12, 1), true));
        CLOCK.set(Instant.parse("2026-12-31T18:31:00Z"));   // 12:01 AM on 1 Jan
        assertThat(whatsApp.month(salon)).isEqualTo(new WalkInWhatsApp.MonthView(0, 150,
                java.time.LocalDate.of(2027, 1, 1), true));
    }

    @Test
    void supportsDontWhatsAppDoesWhatStopDoesWithoutTheReplyAndStopBeatsTheHourlyLimit() {
        cameBefore(PHONE);   // messages go only to numbers with a completed walk-in here (F2)
        keptTime();
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 1, 1, ?, now())", UUID.randomUUID(), PHONE, owner);
        // A ticket from when WhatsApp messages made them; support marks it "Don't WhatsApp"
        in.apnidukan.helpdesk.service.WhatsAppTickets.open(ticketStore, helpdeskWhatsApp, assigner, ticketTransactions,
                null, in.apnidukan.common.notify.Language.EN, new TicketService.WhatsAppIn("91" + PHONE, "Venu",
                        "wamid.Q1", CLOCK.instant(), "Please stop the salon's messages"), CLOCK.instant());
        UUID ticket = jdbc.queryForObject("SELECT id FROM tickets", UUID.class);
        UUID boss = person("Boss");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        tickets.setWhatsAppOptOut(boss, ticket, true);
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND status = 'CANCELLED' AND reason = 'STOPPED'"))
                .isEqualTo(1);
        assertThat(count("walk_in_birthdays")).isZero();
        assertThat(count("whatsapp_messages WHERE kind = 'STOPPED'")).as("they didn't write STOP").isZero();

        // A number past 30 messages in an hour still stops with STOP
        tickets.setWhatsAppOptOut(boss, ticket, false);
        for (int i = 0; i < 31; i++) {
            tickets.receiveWhatsApp(new TicketService.WhatsAppIn("91" + PHONE, "Venu", "wamid.F" + i,
                    CLOCK.instant(), "hello " + i), List.of(), null);
        }
        stopOrStart("STOP");
        assertThat(state(PHONE)).containsEntry("whatsApp", "STOPPED");
    }

    /** The kept time's reminder waiting again (as before it was decided). */
    private void waitingAgain() {
        jdbc.update("UPDATE whatsapp_messages SET status = 'WAITING', reason = NULL, claimed_at = NULL, "
                + "asked_at = NULL WHERE kind = 'REMINDER'");
    }

    private void sentEarlier(String kind, Instant at) {
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                        + "status, created_at, updated_at) VALUES (?, ?, ?, ?, NULL, 'en', ARRAY['x'], ?, 'SENT', ?, ?)",
                UUID.randomUUID(), salon, PHONE, kind, Timestamp.from(at), Timestamp.from(at), Timestamp.from(at));
    }

    private long shopCode() {
        Long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        return code == null ? 0 : code;
    }

    // ---------- birthdays ----------

    @Test
    void birthdaysAreWishedOnceAtTenOnTheDayOnWhatsAppForWalkInsAndInTheAppForCustomers() {
        cameBefore(PHONE);   // a regular: messages go only to numbers with a completed walk-in here (F2)
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "name", "Venu", "birthdayMonth", 12,
                "birthdayDay", 20));
        // The name in a wish comes only from a completed visit (F2): this one is done
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE status = 'IN_SERVICE'");
        UUID customer = person("Asha");
        Reply set = put("/me/birthday", Map.of("month", 12, "day", 20), customer);
        assertThat(set.status()).as(set.text()).isEqualTo(200);
        completedBooking(customer, NOW.minus(Duration.ofDays(40)));
        assertThat(map(get("/me/birthday", customer).body())).containsEntry("month", 12).containsEntry("day", 20);

        Instant birthday = Instant.parse("2026-12-20T04:00:00Z");   // 9:30 AM India time: not yet
        CLOCK.set(birthday);
        assertThat(birthdayJob.runOnce()).isZero();
        CLOCK.set(birthday.plus(Duration.ofMinutes(45)));   // 10:15 AM
        assertThat(birthdayJob.runOnce()).isEqualTo(2);
        assertThat(birthdayJob.runOnce()).as("once a year").isZero();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_BIRTHDAY' AND user_id = '" + customer + "'"))
                .isPositive();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_BIRTHDAY' AND title = 'Happy birthday!' "
                + "AND body = 'Wishes from Sharma Hair, on Clozest.'")).isPositive();
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).containsExactly(new Sent(PHONE, WhatsAppTemplates.Kind.BIRTHDAY, true, "en",
                List.of("Venu", "Sharma Hair", "clozest.in/?from=" + shopCode(),
                        "clozest.in/privacy?lang=en#walk-in")));
        Map<String, Object> rows = map(get("/salon/customers/" + walkInCustomerId() + "/whatsapp", owner).body());
        assertThat(rows).containsEntry("whatsApp", "YES").containsEntry("canAddBirthday", false);
        assertThat(rows.get("wishedOn")).isNotNull();
    }

    @Test
    void aBirthdayOnTheCustomersPageNeedsTheYesAndCanBeRemoved() {
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        String id = walkInCustomerId();
        assertThat(map(get("/salon/customers/" + id + "/whatsapp", owner).body()))
                .containsEntry("canAddBirthday", true);
        assertThat(put("/salon/customers/" + id + "/birthday", Map.of("month", 2, "day", 30), owner).status())
                .isEqualTo(400);
        Reply added = put("/salon/customers/" + id + "/birthday", Map.of("month", 2, "day", 29), owner);
        assertThat(added.status()).as(added.text()).isEqualTo(200);
        assertThat(map(map(added.body()).get("birthday"))).containsEntry("month", 2).containsEntry("day", 29);
        Reply removed = call(HttpMethod.DELETE, "/salon/customers/" + id + "/birthday", null, owner, null);
        assertThat(removed.status()).as(removed.text()).isEqualTo(200);
        assertThat(map(removed.body()).get("birthday")).isNull();
        walkIn(Map.of("phone", PHONE, "whatsappOk", false));
        Reply noYes = put("/salon/customers/" + id + "/birthday", Map.of("month", 2, "day", 29), owner);
        assertThat(noYes.status()).isEqualTo(409);
        assertThat(noYes.code()).isEqualTo("BIRTHDAY_NEEDS_YES");
    }

    // ---------- come back: the customer's own gap (Grow) ----------

    @Test
    void aRegularIsRemindedAfterTheirOwnGapOnGrowAndOnTheServicesDaysOnStart() {
        // Two earlier visits 10 days apart, then today's: their own gap is 10 days (the service says 21)
        pastWalkIn(NOW.minus(Duration.ofDays(20)));
        pastWalkIn(NOW.minus(Duration.ofDays(10)));
        Reply today = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        assertThat(post("/salon/appointments/" + id(today) + "/finish", Map.of(), owner).status()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap("SELECT remind_at, own_gap_at FROM walk_in_follow_ups "
                + "WHERE appointment_id = ?", id(today));
        Instant ownGap = Instant.parse("2026-12-26T04:30:00Z");   // 10:00 India time, 10 days on
        assertThat(((Timestamp) row.get("own_gap_at")).toInstant()).isEqualTo(ownGap);
        assertThat(((Timestamp) row.get("remind_at")).toInstant()).isEqualTo(Instant.parse("2027-01-06T04:30:00Z"));

        CLOCK.set(ownGap.plus(Duration.ofMinutes(5)));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).containsExactly(new Sent(PHONE, WhatsAppTemplates.Kind.COME_BACK, true, "en",
                List.of("Haircut", "Sharma Hair", "clozest.in/?from=" + shopCode(),
                        "clozest.in/privacy?lang=en#walk-in")));
        assertThat(count("walk_in_follow_ups WHERE remind_at IS NOT NULL OR own_gap_at IS NOT NULL")).isZero();
    }

    @Test
    void onStartTheOwnGapIsNotUsedAndNoWhatsAppGoes() {
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        pastWalkIn(NOW.minus(Duration.ofDays(20)));
        pastWalkIn(NOW.minus(Duration.ofDays(10)));
        Reply today = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        post("/salon/appointments/" + id(today) + "/finish", Map.of(), owner);
        CLOCK.set(Instant.parse("2026-12-26T04:35:00Z"));
        assertThat(whatsApp.runOnce()).isZero();
        // The own-gap time is dropped on Start; the services' time stays for later
        assertThat(count("walk_in_follow_ups WHERE own_gap_at IS NULL AND remind_at IS NOT NULL")).isEqualTo(1);
        CLOCK.set(Instant.parse("2027-01-06T04:35:00Z"));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
    }

    // ---------- keeping (M5, M10, M11) ----------

    @Test
    void aNumberGoes12MonthsAfterItsLastVisitWithItsBirthdayAndSupportCanDeleteOneSooner() {
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "birthdayMonth", 5, "birthdayDay", 6));
        walkIn(Map.of("phone", "9848099999", "whatsappOk", true, "waWords", WORDS, "birthdayMonth", 5,
                "birthdayDay", 6));
        jdbc.update("UPDATE walk_in_contacts SET created_at = created_at - interval '366 days' WHERE phone = ?",
                PHONE);
        jdbc.update("UPDATE appointments SET guest_name = 'Venu' WHERE kind = 'WALK_IN'");
        jdbc.update("INSERT INTO birthday_sent (shop_id, who, year, sent_at) VALUES (?, 'P" + PHONE + "', 2026, ?)",
                salon, Timestamp.from(NOW));
        assertThat(retention.runOnce()).isGreaterThanOrEqualTo(2);
        assertThat(count("walk_in_contacts WHERE phone = '" + PHONE + "'")).isZero();
        // ...with the walk-in's name on those visits, and when it was wished (Pooja's P1, P2)
        assertThat(count("appointments WHERE kind = 'WALK_IN' AND guest_name IS NOT NULL")).as("only the other "
                + "number's visit keeps its name").isEqualTo(1);
        assertThat(count("birthday_sent")).isZero();
        assertThat(count("walk_in_birthdays WHERE phone = '" + PHONE + "'")).isZero();
        assertThat(count("walk_in_birthdays WHERE phone = '9848099999'")).isEqualTo(1);

        // The second number's come-back row and a message waiting for it (M11 takes them too)
        UUID visit = UUID.randomUUID();
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "VALUES (?, ?, '9848099999', ?, ?)", visit, salon, Timestamp.from(NOW),
                Timestamp.from(NOW.plus(Duration.ofDays(21))));
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                + "status, created_at, updated_at) VALUES (?, ?, '9848099999', 'COME_BACK', ?, 'en', "
                + "ARRAY['Haircut', 'Sharma Hair'], ?, 'WAITING', ?, ?)", UUID.randomUUID(), salon, visit,
                Timestamp.from(NOW.plus(Duration.ofDays(21))), Timestamp.from(NOW), Timestamp.from(NOW));
        // ...a message already sent (its values hold the name), one being sent now, its wish record, its first notice
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                + "status, created_at, updated_at) VALUES (?, ?, '9848099999', 'BIRTHDAY', NULL, 'en', "
                + "ARRAY['Venu', 'Sharma Hair'], ?, 'SENT', ?, ?)", UUID.randomUUID(), salon, Timestamp.from(NOW),
                Timestamp.from(NOW), Timestamp.from(NOW));
        UUID sending = UUID.randomUUID();
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                + "status, claimed_at, created_at, updated_at) VALUES (?, ?, '9848099999', 'BIRTHDAY', NULL, 'en', "
                + "ARRAY['Venu', 'Sharma Hair'], ?, 'SENDING', ?, ?, ?)", sending, salon, Timestamp.from(NOW),
                Timestamp.from(NOW), Timestamp.from(NOW), Timestamp.from(NOW));
        jdbc.update("INSERT INTO birthday_sent (shop_id, who, year, sent_at) VALUES (?, 'P9848099999', 2026, ?)",
                salon, Timestamp.from(NOW));
        jdbc.update("INSERT INTO whatsapp_noticed (phone, noticed_at) VALUES ('9848099999', ?)", Timestamp.from(NOW));
        // ...and its loyalty at this salon: a counted visit, an earned reward, a reward given (C's tables)
        jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at) "
                + "VALUES (?, ?, 'P9848099999', DATE '2026-12-10', ?)", UUID.randomUUID(), salon, Timestamp.from(NOW));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) "
                + "VALUES (?, ?, 'P9848099999', 50, 'EARNED', ?)", UUID.randomUUID(), salon, Timestamp.from(NOW));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at, appointment_id, "
                + "off_paise, used_at) VALUES (?, ?, 'P9848099999', 50, 'USED', ?, ?, 7500, ?)", UUID.randomUUID(),
                salon, Timestamp.from(NOW), UUID.randomUUID(), Timestamp.from(NOW));
        UUID support = person("Support");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", support);
        Reply gone = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                "phone", "98480 99999"), support);
        assertThat(gone.status()).as(gone.text()).isEqualTo(200);
        assertThat(map(gone.body())).containsEntry("walkIns", 1).containsEntry("birthday", true);
        assertThat(count("walk_in_contacts")).isZero();
        assertThat(count("walk_in_birthdays")).isZero();
        assertThat(count("walk_in_follow_ups")).isZero();
        // Every message of the number at this salon goes; the one being sent is kept only as CANCELLED, emptied
        assertThat(count("whatsapp_messages WHERE phone = '9848099999'")).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT status, reason, cardinality(params) AS n FROM whatsapp_messages "
                + "WHERE id = ?", sending)).containsEntry("status", "CANCELLED").containsEntry("reason", "DELETED")
                .containsEntry("n", 0);
        assertThat(count("birthday_sent")).isZero();
        assertThat(count("whatsapp_noticed WHERE phone = '9848099999'")).as("no salon holds it now").isZero();
        assertThat(count("appointments WHERE kind = 'WALK_IN' AND guest_name IS NOT NULL")).isZero();
        // The team's change log says who, at which salon and how much; never the number
        String logged = jdbc.queryForObject("SELECT detail FROM admin_events WHERE event = 'WALK_IN_NUMBER_DELETED'",
                String.class);
        assertThat(logged).contains(salon.toString()).doesNotContain("9848099999").doesNotContain("98480 99999");
        assertThat(count("loyalty_visits")).isZero();
        assertThat(count("loyalty_rewards WHERE who = 'P9848099999'")).isZero();
        assertThat(count("loyalty_rewards WHERE status = 'USED' AND who LIKE 'D%'")).as("rewards given stay, "
                + "without the number").isEqualTo(1);
    }

    // ---------- the panel's review (17 Dec 2026): who gets messages, what a number tells ----------

    @Test
    void aFirstTimeWalkInKeptForLaterGetsNoReminderUntilItsNumberHasAVisitHere() {
        // A number never seen completed at this salon (a walk-in added and cancelled feeds nothing): no reminder
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS,
                "startAt", NOW.plus(Duration.ofHours(3)).toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        assertThat(map(kept.body()).get("whatsAppReminderAt")).isNull();
        assertThat(count("whatsapp_messages")).isZero();
        // Once it came (a completed walk-in), its next kept time gets one
        cameBefore(PHONE);
        Reply again = walkIn(Map.of("phone", PHONE, "startAt", NOW.plus(Duration.ofHours(5)).toString()));
        assertThat(map(again.body()).get("whatsAppReminderAt")).isNotNull();
        // A message already queued for a number whose only visit is gone is skipped when it is due
        jdbc.update("UPDATE appointments SET status = 'NO_SHOW' WHERE status = 'COMPLETED'");
        CLOCK.set(NOW.plus(Duration.ofHours(4)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NO_VISIT'")).isEqualTo(1);
    }

    @Test
    void aStopShowsOnlyAtASalonThatHoldsTheNumberAndNumbersAreLimitedPerHour() {
        stopOrStart("9848077777", "STOP");
        // Never a walk-in here: NO, with no date (typing numbers never tells who stopped WhatsApp)
        assertThat(state("9848077777")).containsEntry("whatsApp", "NO").containsEntry("since", null);
        // N5: a walk-in added with the number (and cancelled later, or never finished) tells nothing either
        walkIn(Map.of("phone", "9848077777"));
        assertThat(state("9848077777")).containsEntry("whatsApp", "NO").containsEntry("since", null);
        jdbc.update("UPDATE appointments SET status = 'CANCELLED_BY_SALON' WHERE status = 'IN_SERVICE'");
        assertThat(state("9848077777")).containsEntry("whatsApp", "NO").containsEntry("since", null);
        // Where the number really came (a completed walk-in here): STOPPED, since the STOP
        cameBefore("9848077777");
        assertThat(state("9848077777")).containsEntry("whatsApp", "STOPPED");
        // 120 distinct numbers an hour per person (this one was the 1st), then 429 with Retry-After
        for (int i = 1; i < 120; i++) {
            assertThat(post("/salon/walk-ins/number", Map.of("phone", number(i)), owner).status()).isEqualTo(200);
        }
        Reply over = post("/salon/walk-ins/number", Map.of("phone", number(120)), owner);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.code()).isEqualTo("TOO_MANY_REQUESTS");
    }

    @Test
    void anOnlineCustomersBirthdayIsShownToTheOwnerOnly() {
        UUID customer = person("Asha");
        put("/me/birthday", Map.of("month", 7, "day", 14), customer);
        completedBooking(customer, NOW.minus(Duration.ofDays(40)));
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        Reply list = get("/salon/customers", owner);
        String id = ((List<?>) map(list.body()).get("items")).stream().map(WalkInWhatsAppIntegrationTest::map)
                .filter(i -> "ONLINE".equals(i.get("kind"))).map(i -> (String) i.get("id")).findFirst().orElseThrow();
        assertThat(map(get("/salon/customers/" + id + "/whatsapp", owner).body()).get("birthday")).isNotNull();
        Reply asHelper = get("/salon/customers/" + id + "/whatsapp", helper);
        assertThat(asHelper.status()).as(asHelper.text()).isEqualTo(200);
        assertThat(map(asHelper.body())).containsEntry("birthday", null).containsEntry("online", false);
    }

    // ---------- keeping: the rules at their edges (Sneha's S5, S7) ----------

    @Test
    void aNumberWithAnOldAndARecentVisitIsKept() {
        pastWalkIn(NOW.minus(Duration.ofDays(400)));
        pastWalkIn(NOW.minus(Duration.ofDays(10)));
        retention.runOnce();
        // 12 months after the LAST visit: the old row stays with the recent one (all of a number's rows together)
        assertThat(count("walk_in_contacts WHERE phone = '" + PHONE + "'")).isEqualTo(2);
    }

    // ---------- the re-check panel (Arjun's part, 17 Dec 2026): N2, N4, N5, the lookups' count, F1, L1, L2 ----------

    @Test
    void aSalonThatIsNotLiveSendsNothingAndQueuesNothing() {
        cameBefore(PHONE);
        Instant due = keptTime();   // queued while the salon was live
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 12, 16, ?, ?)", salon, PHONE, owner, Timestamp.from(NOW));   // today
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        // N2: a kept time added now queues nothing and shows no reminder line
        Reply later = walkIn(Map.of("phone", PHONE, "startAt", NOW.plus(Duration.ofHours(5)).toString()));
        assertThat(later.status()).as(later.text()).isBetween(200, 201);
        assertThat(map(later.body()).get("whatsAppReminderAt")).isNull();
        assertThat(count("whatsapp_messages")).isEqualTo(1);
        // Today's birthday isn't queued, nor marked as wished
        assertThat(birthdayJob.runOnce()).isZero();
        assertThat(count("birthday_sent")).isZero();
        // The reminder queued while it was live is skipped when due: not sent, not counted
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'SALON_NOT_LIVE'")).isEqualTo(1);
        assertThat(count("whatsapp_month_counts WHERE sent > 0")).isZero();
        // Live again the same day: the wish goes
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
    }

    @Test
    void theTwelveMonthDeleteTakesTheFirstNoticeRecordOnceNoSalonHoldsTheNumber() {
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(400)));
        pastWalkIn("9848099999", NOW.minus(Duration.ofDays(400)));
        // Another salon still holds the second number (a recent walk-in there)
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, '9848099999', false, ?, ?)", UUID.randomUUID(), UUID.randomUUID(), owner,
                Timestamp.from(NOW.minus(Duration.ofDays(10))));
        // Both got their first message long ago (those messages went after 90 days)
        for (String n : List.of(PHONE, "9848099999")) {
            jdbc.update("INSERT INTO whatsapp_noticed (phone, noticed_at) VALUES (?, ?)", n,
                    Timestamp.from(NOW.minus(Duration.ofDays(380))));
        }
        retention.runOnce();
        assertThat(count("walk_in_contacts WHERE shop_id = '" + salon + "'")).isZero();
        // N4: no salon holds the first number now: its record goes; the other salon still needs the second's
        assertThat(count("whatsapp_noticed WHERE phone = '" + PHONE + "'")).isZero();
        assertThat(count("whatsapp_noticed WHERE phone = '9848099999'")).isEqualTo(1);
    }

    @Test
    void theTwelveMonthDeleteReadsOnlyTheRowsThatCrossedSinceItsLastRound() {
        assertThat(retention.runOnce()).isZero();   // its first round: everything read once, the mark set
        assertThat(jdbc.queryForObject("SELECT mark FROM job_marks WHERE name = 'walk-in-keep'", Timestamp.class)
                .toInstant()).isEqualTo(NOW.minus(Duration.ofDays(365)));
        // A visit just inside the 12 months, and (a state the mark says can't be there) one long past them
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(365)).plus(Duration.ofHours(1)));
        pastWalkIn("9848077777", NOW.minus(Duration.ofDays(400)));
        CLOCK.advance(Duration.ofHours(2));
        retention.runOnce();
        // F1: the one that crossed since the last round goes; the round never read back past its mark (a day
        // before it), so its last, empty round reads about an hour of rows, not every old row
        assertThat(count("walk_in_contacts WHERE phone = '" + PHONE + "'")).isZero();
        assertThat(count("walk_in_contacts WHERE phone = '9848077777'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT mark FROM job_marks WHERE name = 'walk-in-keep'", Timestamp.class)
                .toInstant()).isEqualTo(CLOCK.instant().minus(Duration.ofDays(365)));
    }

    @Test
    void aSendThatFinishesAfterSupportsDeleteLeavesNoFirstNoticeRecord() {
        cameBefore(PHONE);
        Instant due = keptTime();
        UUID support = person("Support");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", support);
        // M11 while the provider is being asked for the number's first message
        duringSend = () -> {
            Reply gone = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                    "phone", PHONE), support);
            assertThat(gone.status()).as(gone.text()).isEqualTo(200);
        };
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).as("the provider took it").isEqualTo(1);
        assertThat(SENT).singleElement().satisfies(m -> assertThat(m.first()).isTrue());
        // N4: the delete had the last word: the row is CANCELLED and emptied, and no first-notice record is written
        assertThat(jdbc.queryForMap("SELECT status, reason, cardinality(params) AS n FROM whatsapp_messages"))
                .containsEntry("status", "CANCELLED").containsEntry("reason", "DELETED").containsEntry("n", 0);
        assertThat(count("whatsapp_noticed")).isZero();
    }

    @Test
    void theCountersLookupsCountDistinctNumbersSoReReadingOneNumberIsFree() {
        // Sneha's F1: one typed number's state, loyalty and prices, and 60 minute refreshes of its prices: one number
        assertThat(post("/salon/walk-ins/number", Map.of("phone", PHONE), owner).status()).isEqualTo(200);
        assertThat(post("/salon/loyalty/number", Map.of("phone", "+91 98480 12345"), owner).status()).isEqualTo(200);
        for (int i = 0; i < 61; i++) {
            Reply priced = post("/salon/walk-ins/prices", Map.of("phone", PHONE), owner);
            assertThat(priced.status()).as(priced.text()).isEqualTo(200);
        }
        // 119 more distinct numbers, spread over the three lookups: still fine (120 in all)
        for (int i = 1; i < 120; i++) {
            String path = List.of("/salon/walk-ins/number", "/salon/loyalty/number", "/salon/walk-ins/prices")
                    .get(i % 3);
            Reply r = post(path, Map.of("phone", number(i)), owner);
            assertThat(r.status()).as(path + " " + r.text()).isEqualTo(200);
        }
        // The 121st distinct number, on any of them: 429 (Nikhil's F4 and R2: one count for all three)
        for (String path : List.of("/salon/walk-ins/number", "/salon/loyalty/number", "/salon/walk-ins/prices")) {
            Reply over = post(path, Map.of("phone", number(500)), owner);
            assertThat(over.status()).as(path).isEqualTo(429);
            assertThat(over.code()).isEqualTo("TOO_MANY_REQUESTS");
        }
        // A number already counted this hour is still free; the prices without a number never count
        assertThat(post("/salon/walk-ins/number", Map.of("phone", number(7)), owner).status()).isEqualTo(200);
        Reply plain = get("/salon/walk-ins/prices", owner);
        assertThat(plain.status()).as(plain.text()).isEqualTo(200);
        // Only keyed hashes are kept, never the number
        java.util.Set<String> kept = redis.opsForSet().members("rl:number-set:" + owner);
        assertThat(kept).hasSize(120).noneMatch(h -> h.contains("98480"));
    }

    /** A distinct valid mobile number for the n-th lookup (never PHONE). */
    private static String number(int n) {
        return "97000" + String.format("%05d", n);
    }

    @Test
    void aNumberKeptByANoShowAtItsRoundIsStillDeletedOnceThePurgeTakesThatRow() {
        // Its last visit two days past the 12 months, and a no-show walk-in with it today (its day not over yet)
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(367)));
        UUID noShow = UUID.randomUUID();
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) "
                + "VALUES (?, ?, ?, false, ?, ?)", noShow, salon, PHONE, owner,
                Timestamp.from(NOW.minus(Duration.ofHours(1))));
        retention.runOnce();
        assertThat(count("walk_in_contacts WHERE phone = '" + PHONE + "'")).as("kept by the newer row").isEqualTo(2);
        // WalkInContactPurgeJob takes the no-show's row once its day is over (here by hand), up to 3 days later
        jdbc.update("DELETE FROM walk_in_contacts WHERE appointment_id = ?", noShow);
        CLOCK.advance(Duration.ofDays(1));
        retention.runOnce();
        // Siddharth's re-check: the round reads 4 days back from its mark, so the last visit is still read
        assertThat(count("walk_in_contacts WHERE phone = '" + PHONE + "'")).isZero();
    }

    @Test
    void aWalkInsNameWithoutANumberGoes12MonthsAfterTheVisitAndOneWithItsNumberStaysWithIt() {
        // Pooja's G3: a walk-in with only a name 13 months ago, one 11 months ago, and the number's visit 13 months
        // ago that its recent visit keeps
        UUID old = UUID.randomUUID();
        UUID recent = UUID.randomUUID();
        for (UUID id : List.of(old, recent)) {
            Instant at = NOW.minus(Duration.ofDays(id.equals(old) ? 395 : 335)).plus(Duration.ofHours(2));
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, "
                            + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', 'Ramesh', ?, ?, ?, ?, ?, ?)",
                    id, salon, ravi, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))),
                    id.equals(old) ? "NO_SHOW" : "COMPLETED", owner, Timestamp.from(at), Timestamp.from(at));
        }
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(395)));
        pastWalkIn(PHONE, NOW.minus(Duration.ofDays(10)));
        jdbc.update("UPDATE appointments SET guest_name = 'Venu' WHERE id IN (SELECT appointment_id FROM "
                + "walk_in_contacts)");
        retention.runOnce();
        assertThat(jdbc.queryForObject("SELECT guest_name FROM appointments WHERE id = ?", String.class, old)).isNull();
        assertThat(jdbc.queryForObject("SELECT guest_name FROM appointments WHERE id = ?", String.class, recent))
                .isEqualTo("Ramesh");
        assertThat(count("appointments WHERE guest_name = 'Venu'")).as("the number's visits keep theirs").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT mark FROM job_marks WHERE name = 'walk-in-names'", Timestamp.class)
                .toInstant()).isEqualTo(NOW.minus(Duration.ofDays(365)));
    }

    @Test
    void firstNoticeRecordsOfNumbersNoSalonHoldsGoInTheHourlyRound() {
        cameBefore(PHONE);
        for (String n : List.of(PHONE, "9848033333")) {
            jdbc.update("INSERT INTO whatsapp_noticed (phone, noticed_at) VALUES (?, ?)", n, Timestamp.from(NOW));
        }
        // Sneha's re-check: however a record was left behind (21R.4's same-instant send, say), the round takes it
        retention.runOnce();
        assertThat(count("whatsapp_noticed WHERE phone = '9848033333'")).isZero();
        assertThat(count("whatsapp_noticed WHERE phone = '" + PHONE + "'")).as("a salon holds it").isEqualTo(1);
    }

    @Test
    void theIndiaMonthAndDayDecideTheCapAndTheNumbersLimitsOnTheSendPath() {
        cameBefore(PHONE);
        keptTime();
        String id = jdbc.queryForObject("SELECT ref_id::text FROM whatsapp_messages WHERE kind = 'REMINDER'",
                String.class);
        // The kept time moved to 1:01 AM on 1 Jan, India time (still 31 Dec in UTC): its reminder at 12:01 AM
        Instant start = Instant.parse("2026-12-31T19:31:00Z");
        jdbc.update("UPDATE appointments SET starts_at = ?, ends_at = ? WHERE id = ?::uuid", Timestamp.from(start),
                Timestamp.from(start.plus(Duration.ofMinutes(30))), id);
        jdbc.update("UPDATE whatsapp_messages SET send_at = ? WHERE kind = 'REMINDER'",
                Timestamp.from(start.minus(Duration.ofHours(1))));
        // December (India time) used up at this salon, and four messages to the number in December, the last at
        // 11:00 PM on the 31st (the same UTC day as the reminder)
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, DATE '2026-12-01', 150)",
                salon);
        for (String at : List.of("2026-12-02T05:00:00Z", "2026-12-09T05:00:00Z", "2026-12-23T05:00:00Z",
                "2026-12-31T17:30:00Z")) {
            sentEarlier("COME_BACK", Instant.parse(at));
        }
        // L1: 11:59 PM on 31 Dec India time: December's cap, so no reminder line (capUsedUp)
        CLOCK.set(Instant.parse("2026-12-31T18:29:00Z"));
        assertThat(reminderLine(id)).isNull();
        // 12:01 AM on 1 Jan India time: January's month and day, though UTC is still on 31 Dec
        CLOCK.set(Instant.parse("2026-12-31T18:31:00Z"));
        assertThat(reminderLine(id)).isNotNull();
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE kind = 'REMINDER' AND status = 'SENT'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sent FROM whatsapp_month_counts WHERE shop_id = ? "
                + "AND month = DATE '2027-01-01'", Integer.class, salon)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sent FROM whatsapp_month_counts WHERE shop_id = ? "
                + "AND month = DATE '2026-12-01'", Integer.class, salon)).isEqualTo(150);
    }

    @Test
    void aBirthdayOn29FebruaryIsWishedOnThe29thInALeapYearNotThe28th() {
        cameBefore(PHONE);
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 2, 29, ?, ?)", salon, PHONE, owner, Timestamp.from(NOW));
        CLOCK.set(Instant.parse("2028-02-28T05:00:00Z"));   // 10:30 India time; 2028 has a 29 February
        assertThat(birthdayJob.runOnce()).isZero();
        CLOCK.set(Instant.parse("2028-02-29T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        CLOCK.set(Instant.parse("2028-03-01T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isZero();
    }

    @Test
    void aDeletedAccountsBirthdayAndLoyaltyGoAtOnce() {
        UUID customer = person("Asha");
        put("/me/birthday", Map.of("month", 7, "day", 14), customer);
        jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at) "
                + "VALUES (?, ?, ?, DATE '2026-12-10', ?)", UUID.randomUUID(), salon, "U" + customer,
                Timestamp.from(NOW));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) "
                + "VALUES (?, ?, ?, 50, 'EARNED', ?)", UUID.randomUUID(), salon, "U" + customer, Timestamp.from(NOW));
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(t ->
                deletions.forEach(l -> l.accountDeleted(customer, NOW)));
        assertThat(count("user_birthdays")).isZero();
        assertThat(count("loyalty_visits")).isZero();
        assertThat(count("loyalty_rewards")).isZero();
    }

    @Test
    void aBirthdayOn29FebruaryIsWishedOn28FebruaryInACommonYear() {
        cameBefore(PHONE);
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 2, 29, ?, ?)", salon, PHONE, owner, Timestamp.from(NOW));
        CLOCK.set(Instant.parse("2027-02-28T05:00:00Z"));   // 10:30 India time, 2027 has no 29 February
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        CLOCK.set(Instant.parse("2027-03-01T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isZero();
    }

    @Test
    void aBirthdayIsWishedAgainTheNextYear() {
        cameBefore(PHONE);
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 12, 20, ?, ?)", salon, PHONE, owner, Timestamp.from(NOW));
        CLOCK.set(Instant.parse("2026-12-20T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        assertThat(birthdayJob.runOnce()).isZero();
        CLOCK.set(Instant.parse("2027-12-20T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).as("a new year").isEqualTo(1);
    }

    @Test
    void anAppCustomerWithoutAVisitInTwelveMonthsIsNotWished() {
        UUID customer = person("Asha");
        put("/me/birthday", Map.of("month", 12, "day", 20), customer);
        completedBooking(customer, NOW.minus(Duration.ofDays(400)));
        CLOCK.set(Instant.parse("2026-12-20T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isZero();
        completedBooking(customer, NOW.minus(Duration.ofDays(40)));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
    }

    // ---------- M11: support finds the salons holding a walk-in's number, and deletes it there ----------

    @Test
    void supportFindsEverySalonHoldingAWalkInsNumberAndOnlyThose() {
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "birthdayMonth", 5, "birthdayDay", 6));
        walkIn(Map.of("phone", PHONE));
        walkIn(Map.of("phone", "9848099999"));
        // Another salon with only a birthday left for the number (its walk-in rows already gone), and one without it
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, person("Other Owner"));
        jdbc.update("UPDATE shops SET name = 'Anand Salon' WHERE id = ?", other);
        UUID otherOwner = jdbc.queryForObject("SELECT user_id FROM shop_members WHERE shop_id = ?", UUID.class, other);
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 1, 2, ?, now())", other, PHONE, otherOwner);
        UUID third = UUID.randomUUID();
        TestData.salon(jdbc, third, person("Third Owner"));
        // A Pro salon holding the number only in its loyalty (a counted visit and a reward given)
        UUID zed = UUID.randomUUID();
        TestData.salon(jdbc, zed, person("Zed Owner"));
        jdbc.update("UPDATE shops SET name = 'Zed Barbers' WHERE id = ?", zed);
        jdbc.update("INSERT INTO loyalty_visits (appointment_id, shop_id, who, day, counted_at) "
                + "VALUES (?, ?, ?, DATE '2026-12-01', now())", UUID.randomUUID(), zed, "P" + PHONE);
        UUID support = supportPerson();

        Reply found = adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", "+91 98480 12345"), support);
        assertThat(found.status()).as(found.text()).isEqualTo(200);
        List<?> salons = (List<?>) found.body();
        assertThat(salons).hasSize(3);
        // By name: Anand Salon, Sharma Hair, Zed Barbers
        Map<String, Object> anand = map(salons.get(0));
        assertThat(anand).containsOnlyKeys("shopId", "shopCode", "salonName", "walkIns", "birthday", "loyalty")
                .containsEntry("shopId", other.toString()).containsEntry("salonName", "Anand Salon")
                .containsEntry("walkIns", 0).containsEntry("birthday", true).containsEntry("loyalty", false);
        assertThat(map(salons.get(2))).containsEntry("shopId", zed.toString()).containsEntry("walkIns", 0)
                .containsEntry("birthday", false).containsEntry("loyalty", true);
        assertThat(anand.get("shopCode")).isEqualTo(jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?",
                Integer.class, other));
        assertThat(map(salons.get(1))).containsEntry("shopId", salon.toString())
                .containsEntry("salonName", "Sharma Hair").containsEntry("walkIns", 2).containsEntry("birthday", true);
        // The other number isn't in the answer, nor is the number itself
        assertThat(found.text()).doesNotContain("9848099999").doesNotContain(PHONE).doesNotContain(third.toString());

        // Then support deletes it where the walk-in asked: that salon no longer holds it
        Reply gone = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                "phone", "098480-12345"), support);
        assertThat(map(gone.body())).as(gone.text()).containsEntry("walkIns", 2).containsEntry("birthday", true);
        List<?> after = (List<?>) adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), support)
                .body();
        assertThat(after).hasSize(2);
        assertThat(map(after.get(0))).containsEntry("shopId", other.toString());
        assertThat(map(after.get(1))).containsEntry("shopId", zed.toString());
        // A number no salon holds: an empty list
        Reply none = adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", "9876500000"), support);
        assertThat(none.status()).isEqualTo(200);
        assertThat((List<?>) none.body()).isEmpty();

        // Each lookup and the delete are in the team's change log: who, what, how many; never the number. A lookup
        // names no salon; a delete names the salon it was at (Nikhil's F5a: support can be asked which)
        assertThat(jdbc.queryForList("SELECT event || ' ' || detail FROM admin_events WHERE by_user = ? "
                + "ORDER BY at, event", String.class, support)).containsExactlyInAnyOrder(
                "WALK_IN_NUMBER_LOOKUP salons found: 3",
                "WALK_IN_NUMBER_DELETED salon: " + salon + ", walk-in rows: 2, birthday: yes",
                "WALK_IN_NUMBER_LOOKUP salons found: 2", "WALK_IN_NUMBER_LOOKUP salons found: 0");
        String logged = String.join(" ", jdbc.queryForList("SELECT event || coalesce(phone, '') || "
                + "coalesce(detail, '') FROM admin_events", String.class));
        assertThat(logged).doesNotContain(PHONE).doesNotContain("9876500000").doesNotContain("Sharma")
                .doesNotContain("Anand").doesNotContain(other.toString());
    }

    @Test
    void aSupportPersonDeletesAtMost30WalkInNumbersAnHour() {
        // Nikhil's F5a: deletes have their own hourly count, as lookups do; the 31st is refused and deletes nothing
        UUID support = supportPerson();
        for (int i = 0; i < 30; i++) {
            Reply r = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                    "phone", "98765" + String.format("%05d", i)), support);
            assertThat(r.status()).as(i + ": " + r.text()).isEqualTo(200);
        }
        walkIn(Map.of("phone", PHONE));
        int before = count("walk_in_contacts WHERE phone = '" + PHONE + "'");
        assertThat(before).isPositive();
        Reply over = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                "phone", PHONE), support);
        assertThat(over.status()).as(over.text()).isEqualTo(429);
        assertThat(map(over.body())).containsEntry("code", "TOO_MANY_REQUESTS");
        assertThat(count("walk_in_contacts WHERE phone = '" + PHONE + "'")).as("nothing deleted").isEqualTo(before);
        assertThat(count("admin_events WHERE event = 'WALK_IN_NUMBER_DELETED'")).isEqualTo(30);
        // Lookups are counted apart: still allowed
        assertThat(adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), support).status())
                .isEqualTo(200);
    }

    @Test
    void onlySupportAndSuperAdminsMayLookUpOrDeleteAWalkInsNumberAndBadInputIsRefused() {
        walkIn(Map.of("phone", PHONE));
        UUID fieldAgent = person("Field Agent");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?",
                fieldAgent);
        // A field agent (on the team, but not support): 403 SUPPORT_ONLY, nothing found or deleted
        for (UUID who : List.of(fieldAgent)) {
            Reply look = adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), who);
            assertThat(look.status()).as(look.text()).isEqualTo(403);
            assertThat(look.code()).isEqualTo("SUPPORT_ONLY");
            assertThat(look.text()).doesNotContain("Sharma Hair");
            Reply delete = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                    "phone", PHONE), who);
            assertThat(delete.status()).isEqualTo(403);
            assertThat(delete.code()).isEqualTo("SUPPORT_ONLY");
        }
        assertThat(count("walk_in_contacts")).isEqualTo(1);
        assertThat(count("admin_events WHERE event LIKE 'WALK_IN_NUMBER_%'")).as("refused: nothing done").isZero();
        // A super admin may look up too
        UUID boss = person("Boss");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        assertThat((List<?>) adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), boss).body())
                .hasSize(1);

        UUID support = supportPerson();
        // Not an Indian mobile number: 400 INVALID_PHONE, and the answer never repeats what was typed
        for (String wrong : List.of("12345", "0402345678", "5848012345")) {
            Reply look = adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", wrong), support);
            assertThat(look.code()).as(wrong).isEqualTo("INVALID_PHONE");
            assertThat(look.text()).doesNotContain(wrong);
            Reply delete = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                    "phone", wrong), support);
            assertThat(delete.code()).as(wrong).isEqualTo("INVALID_PHONE");
        }
        // A salon id that is no salon's
        Reply noShop = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId",
                UUID.randomUUID().toString(), "phone", PHONE), support);
        assertThat(noShop.status()).isEqualTo(404);
        assertThat(noShop.code()).isEqualTo("SHOP_NOT_FOUND");
        assertThat(count("walk_in_contacts")).isEqualTo(1);
    }

    @Test
    void lookupsAreLimitedPerSupportPerson() {
        UUID support = supportPerson();
        UUID colleague = supportPerson();
        for (int i = 0; i < 30; i++) {
            assertThat(adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), support).status())
                    .isEqualTo(200);
        }
        Reply over = adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), support);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.code()).isEqualTo("TOO_MANY_REQUESTS");
        // Each person has their own count
        assertThat(adminPost("/admin/salon/walk-in-numbers/lookup", Map.of("phone", PHONE), colleague).status())
                .isEqualTo(200);
    }

    // ---------- helpers ----------

    /** An admin whose designation is support (answers tickets only; can't open salon pages). */
    private UUID supportPerson() {
        UUID id = person("Support");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", id);
        return id;
    }

    /** A completed walk-in with the number at {@code at}, as the automatic end leaves it. */
    private void pastWalkIn(Instant at) {
        pastWalkIn(PHONE, at);
    }

    private void pastWalkIn(String phone, Instant at) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, starts_at, ends_at, status, created_by, "
                        + "created_at, updated_at) VALUES (?, ?, ?, 'WALK_IN', ?, ?, 'COMPLETED', ?, ?, ?)",
                id, salon, ravi, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), owner,
                Timestamp.from(at), Timestamp.from(at));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, "
                + "price_paise, price_is_from) VALUES (?, 0, ?, 'Haircut', 30, 15000, false)", id, haircut);
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, whatsapp_ok_at, "
                        + "whatsapp_ok_by, wa_words, wa_language, created_by, created_at) "
                        + "VALUES (?, ?, ?, true, ?, ?, ?, 'en', ?, ?)",
                id, salon, phone, Timestamp.from(at), owner, WORDS, owner, Timestamp.from(at));
    }

    /** A completed walk-in of this number 30 days ago, with its yes under the current words. */
    private void cameBefore(String phone) {
        pastWalkIn(phone, NOW.minus(Duration.ofDays(30)));
    }

    private void stopOrStart(String word) {
        stopOrStart(PHONE, word);
    }

    private void stopOrStart(String phone, String word) {
        tickets.receiveWhatsApp(new TicketService.WhatsAppIn("91" + phone, "Venu", "wamid." + UUID.randomUUID(),
                CLOCK.instant(), word), List.of(), null);
    }

    private Map<String, Object> state(String phone) {
        Reply r = post("/salon/walk-ins/number", Map.of("phone", phone), owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return map(r.body());
    }

    /** The walk-in customer's id on the Customers list (its walk-in in the chair finished first: completed visits). */
    private String walkInCustomerId() {
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE status = 'IN_SERVICE'");
        Reply list = get("/salon/customers", owner);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        List<?> items = (List<?>) map(list.body()).get("items");
        return items.stream().map(WalkInWhatsAppIntegrationTest::map)
                .filter(i -> "WALK_IN".equals(i.get("kind"))).map(i -> (String) i.get("id")).findFirst()
                .orElseThrow(() -> new AssertionError("no walk-in on the Customers list: " + list.text()));
    }

    private static final java.util.concurrent.atomic.AtomicInteger BOOKINGS =
            new java.util.concurrent.atomic.AtomicInteger();

    private void completedBooking(UUID customer, Instant at) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'COMPLETED', ?, ?, ?)",
                id, salon, ravi, customer, String.format("TB%06d", BOOKINGS.incrementAndGet()), Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))),
                customer, Timestamp.from(at), Timestamp.from(at));
    }

    private Reply walkIn(Map<String, Object> extra) {
        // Ravi is free now: each walk-in in the chair is finished before the next
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE status = 'IN_SERVICE'");
        Map<String, Object> body = new HashMap<>(extra);
        body.put("serviceIds", List.of(haircut));
        body.put("staffId", ravi.toString());
        Reply added = call(HttpMethod.POST, "/salon/walk-ins", body, owner, UUID.randomUUID());
        // A second on: each walk-in's row is later than the one before, as at a real counter (the latest row counts)
        CLOCK.advance(Duration.ofSeconds(1));
        return added;
    }

    private UUID person(String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "93" + String.format("%08d", ++phones));
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private UUID barber(String name) {
        UUID id = id(post("/salon/staff", Map.of("name", name), owner));
        Reply s = put("/salon/staff/" + id + "/services", Map.of("version", 0, "serviceIds", List.of(haircut)),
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

    private static Map<String, Object> service(String name, int minutes, long paise, Integer returnAfterDays) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("durationMinutes", minutes);
        body.put("pricePaise", paise);
        body.put("returnAfterDays", returnAfterDays);
        return body;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who, boolean admin) {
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

    private Reply adminPost(String path, Object body, UUID who) {
        return send(HttpMethod.POST, path, body, token(who, true), null);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who, UUID key) {
        return send(method, path, body, token(who, false), key);
    }

    private Reply send(HttpMethod method, String path, Object body, String token, UUID key) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path)).headers(h -> {
            h.setBearerAuth(token);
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
