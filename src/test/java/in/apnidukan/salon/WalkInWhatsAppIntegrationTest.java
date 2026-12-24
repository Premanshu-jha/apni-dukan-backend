package in.apnidukan.salon;

import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.common.notify.WhatsAppTemplates;
import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.helpdesk.service.TicketService;
import in.apnidukan.salon.service.BirthdayJob;
import in.apnidukan.salon.service.WalkInRetentionJob;
import in.apnidukan.salon.service.VisitFollowUpJob;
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
    static final String WORDS = "2026-12-21";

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

    /** The salons' approved names (the shops module's review history), as the fake gives them. */
    static final Map<UUID, String> APPROVED = new java.util.concurrent.ConcurrentHashMap<>();

    /** Whether payments are live (PaymentsReady), as the fake says: off unless a test says so. */
    static volatile boolean paymentsReady = false;

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        in.apnidukan.common.context.PaymentsReady paymentsReady() {
            return () -> paymentsReady;
        }

        @Bean
        @Primary
        in.apnidukan.common.context.ApprovedShopNames approvedNames() {
            return shopId -> java.util.Optional.ofNullable(APPROVED.get(shopId));
        }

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
    @Autowired VisitFollowUpJob followUps;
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
    UUID lastCustomer;
    /** The barber of each other salon (otherSalon), for its visits. */
    final Map<UUID, UUID> staffOf = new HashMap<>();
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
        APPROVED.clear();
        paymentsReady = false;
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
    void aYesStaysUntilAnUntickAndOnlyTodaysWordsCoverTheThankYou() {
        // P5: a new yes needs words the customer was shown: none (an older app) or the first words are refused
        for (Map<String, Object> old : List.<Map<String, Object>>of(Map.of("phone", PHONE, "whatsappOk", true),
                Map.of("phone", PHONE, "whatsappOk", true, "waWords", "V1"))) {
            Reply refused = walkIn(old);
            assertThat(refused.status()).as(refused.text()).isEqualTo(400);
            assertThat(refused.code()).isEqualTo("VALIDATION_FAILED");
            assertThat(map(map(refused.body()).get("details"))).containsKey("waWords");
        }
        assertThat(count("appointments WHERE kind = 'WALK_IN'")).as("nothing added").isZero();
        // Today's partner app still sends the words of 17 Dec: kept, but they cover nothing that goes on WhatsApp now
        Reply todaysApp = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", "2026-12-17"));
        assertThat(todaysApp.status()).as(todaysApp.text()).isBetween(200, 201);
        assertThat(state(PHONE)).containsEntry("whatsApp", "YES_OLD_WORDS");
        assertThat(count("whatsapp_messages")).as("no thank-you under them").isZero();
        assertThat(walkIn(Map.of("phone", PHONE)).status()).isBetween(200, 201);
        assertThat(state(PHONE)).as("carried to the next walk-in").containsEntry("whatsApp", "YES_OLD_WORDS");
        // Ticked again under today's words; a later walk-in without the tick keeps it
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        walkIn(Map.of("phone", PHONE));
        assertThat(state(PHONE)).containsEntry("whatsApp", "YES");
        // An explicit no ends it
        walkIn(Map.of("phone", PHONE, "whatsappOk", false));
        assertThat(state(PHONE)).containsEntry("whatsApp", "NO");
        assertThat(walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", "2099-01-01")).status())
                .isEqualTo(400);
        // A birthday an older app still sends is ignored, never kept, never refused
        Reply withBirthday = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "birthdayMonth", 5,
                "birthdayDay", 6));
        assertThat(withBirthday.status()).as(withBirthday.text()).isBetween(200, 201);
        assertThat(count("walk_in_birthdays")).isZero();
        assertThat(state(PHONE)).containsEntry("birthday", null);
    }

    // ---------- Sneha's QA review (fix/full-review-qa) ----------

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
    void notSetUpYetNoWhatsAppIsPromisedNothingIsSentAndNothingFails() {
        // Deepak 3: no provider or templates yet (application.properties' walk-in templates empty)
        ready = false;
        Reply now = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        assertThat(now.status()).as(now.text()).isBetween(200, 201);
        assertThat(state(PHONE)).as("the tick and its lines hidden").containsEntry("available", false);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("live", false).containsEntry("cap", 0);
        UUID support = supportPerson();
        Reply system = send(HttpMethod.GET, "/admin/system/whatsapp", null, token(support, true), null);
        assertThat(system.status()).as(system.text()).isEqualTo(200);
        assertThat(map(system.body())).containsOnlyKeys("live", "paused").containsEntry("live", false)
                .containsEntry("paused", false);
        assertThat(send(HttpMethod.GET, "/admin/system/whatsapp", null, token(owner, false), null).status())
                .as("the team's only").isEqualTo(403);
        // When due, the thank-you is skipped: not sent, not counted
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NOT_SET_UP'")).isEqualTo(1);
        assertThat(count("whatsapp_month_counts WHERE sent > 0")).isZero();
        assertThat(SENT).isEmpty();

        // Set up: the same screens say it goes
        ready = true;
        assertThat(state(PHONE)).containsEntry("available", true);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("live", true);
        assertThat(map(send(HttpMethod.GET, "/admin/system/whatsapp", null, token(support, true), null).body()))
                .containsEntry("live", true);
    }

    // ---------- STOP and START ----------

    @Test
    void stopCancelsTheWaitingThankYouAndStartBringsTheYesBack() {
        cameBefore(PHONE);   // a STOP shows only where the number really came (F4)
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 1, 1, ?, now())", UUID.randomUUID(), PHONE, owner);   // one left from before
        stopOrStart("STOP");
        assertThat(count("walk_in_birthdays")).isZero();
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU' AND status = 'CANCELLED' AND reason = 'STOPPED'"))
                .isEqualTo(1);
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

    /** A walk-in in the chair now with the number's yes (Haircut, 30 minutes); returns when its thank-you is due. */
    private Instant keptTime() {
        Reply now = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        assertThat(now.status()).as(now.text()).isBetween(200, 201);
        return jdbc.queryForObject("SELECT send_at FROM whatsapp_messages WHERE kind = 'THANK_YOU' AND ref_id = ?",
                java.sql.Timestamp.class, id(now)).toInstant();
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
        assertThat(count("whatsapp_messages WHERE status = 'READY' AND tries = 1")).isEqualTo(1);
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 0);
    }

    @Test
    void aServerWhoseClaimWasTakenOverCarriesOnButNeverSends() {
        // Sneha's S1: this server claimed the thank-you and checked its claim; then (a long pause) the claim ran out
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
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU' AND status = 'SENDING'")).isEqualTo(1);
        // ...and the check just before it goes stops it
        whatsApp.runOnce();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU' AND status = 'SKIPPED' AND reason = 'STOPPED'"))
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
    void aMessageWhoseSalonRowIsGoneIsSkippedNeverSentWithFromZero() {
        // A waiting thank-you for a salon id no shop row has (it would carry the salon's code): skipped, nothing
        // sent, nothing counted, never a "?from=0"
        UUID gone = UUID.randomUUID();
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                        + "status, created_at, updated_at) VALUES (?, ?, ?, 'THANK_YOU', ?, 'en', "
                        + "ARRAY['Old Salon'], ?, 'WAITING', ?, ?)", UUID.randomUUID(), gone, PHONE,
                UUID.randomUUID(), Timestamp.from(NOW), Timestamp.from(NOW), Timestamp.from(NOW));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NO_SALON'")).isEqualTo(1);
        assertThat(count("whatsapp_month_counts")).isZero();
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
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU' AND status = 'CANCELLED' AND reason = 'STOPPED'"))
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

    /** The thank-you waiting again (as before it was decided). */
    private void waitingAgain() {
        jdbc.update("UPDATE whatsapp_messages SET status = 'WAITING', reason = NULL, claimed_at = NULL, "
                + "asked_at = NULL WHERE kind = 'THANK_YOU'");
        jdbc.update("DELETE FROM whatsapp_thanked");   // as a fresh thank-you: its lasting mark too
    }

    private void linkCode(String code) {
        jdbc.update("UPDATE shops SET link_code = ? WHERE id = ?", code, salon);
    }

    // ---------- birthdays ----------

    @Test
    void aWalkInsBirthdayIsNotKeptAnyMore() {
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        String customer = walkInCustomerId();
        Reply add = put("/salon/customers/" + customer + "/birthday", Map.of("month", 5, "day", 6), owner);
        assertThat(add.status()).as(add.text()).isEqualTo(409);
        assertThat(add.code()).isEqualTo("BIRTHDAY_NOT_KEPT");
        assertThat(count("walk_in_birthdays")).isZero();
        Map<String, Object> rows = map(get("/salon/customers/" + customer + "/whatsapp", owner).body());
        assertThat(rows).containsEntry("whatsApp", "YES").containsEntry("birthday", null)
                .containsEntry("canAddBirthday", false);
        // Removing one left from before still works
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 5, 6, ?, now())", salon, PHONE, owner);
        assertThat(call(HttpMethod.DELETE, "/salon/customers/" + customer + "/birthday", null, owner, null).status())
                .isEqualTo(200);
        assertThat(count("walk_in_birthdays")).isZero();
    }

    // ---------- come back: the customer's own gap (Grow) ----------

    // ---------- keeping (M5, M10, M11) ----------

    @Test
    void aNumberGoes12MonthsAfterItsLastVisitWithItsBirthdayAndSupportCanDeleteOneSooner() {
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        walkIn(Map.of("phone", "9848099999", "whatsappOk", true, "waWords", WORDS));
        for (String p : List.of(PHONE, "9848099999")) {   // from before 21 Dec 2026, when they were kept
            jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                    + "VALUES (?, ?, 5, 6, ?, now())", salon, p, owner);
        }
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
        assertThat(count("walk_in_birthdays WHERE phone = '9848099999'"))
                .as("every walk-in birthday is erased now, an older server's too").isZero();
        // One an older server writes again meanwhile
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, '9848099999', 5, 6, ?, now())", salon, owner);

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
    void aSalonThatIsNotLiveSendsNothing() {
        Instant due = keptTime();   // queued while the salon was live
        UUID customer = appCustomerWithBirthday("Asha", 12, 16);   // today
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        // Today's birthday isn't queued, nor marked as wished
        assertThat(birthdayJob.runOnce()).isZero();
        assertThat(count("birthday_sent")).isZero();
        // The thank-you queued while it was live is skipped when due: not sent, not counted
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'SALON_NOT_LIVE'")).isEqualTo(1);
        assertThat(count("whatsapp_month_counts WHERE sent > 0")).isZero();
        // Live again the same day: the wish goes, in the app
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_BIRTHDAY' AND user_id = '" + customer + "'"))
                .isPositive();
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
        // M11 while the provider is being asked for the number's thank-you
        duringSend = () -> {
            Reply gone = adminPost("/admin/salon/walk-in-numbers/delete", Map.of("shopId", salon.toString(),
                    "phone", PHONE), support);
            assertThat(gone.status()).as(gone.text()).isEqualTo(200);
        };
        CLOCK.set(due);
        assertThat(whatsApp.runOnce()).as("the provider took it").isEqualTo(1);
        assertThat(SENT).singleElement().satisfies(m -> assertThat(m.kind()).isEqualTo(WhatsAppTemplates.Kind.THANK_YOU));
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
    void aBirthdayOn29FebruaryIsWishedOnThe29thInALeapYearNotThe28th() {
        appCustomerWithBirthday("Asha", 2, 29);
        CLOCK.set(Instant.parse("2028-02-28T05:00:00Z"));   // 10:30 India time; 2028 has a 29 February
        refreshVisit();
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
        appCustomerWithBirthday("Asha", 2, 29);
        CLOCK.set(Instant.parse("2027-02-28T05:00:00Z"));   // 10:30 India time, 2027 has no 29 February
        refreshVisit();
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        CLOCK.set(Instant.parse("2027-03-01T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isZero();
    }

    @Test
    void aBirthdayIsWishedAgainTheNextYear() {
        appCustomerWithBirthday("Asha", 12, 20);
        CLOCK.set(Instant.parse("2026-12-20T05:00:00Z"));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        assertThat(birthdayJob.runOnce()).isZero();
        CLOCK.set(Instant.parse("2027-12-20T05:00:00Z"));
        refreshVisit();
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
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        jdbc.update("INSERT INTO walk_in_birthdays (shop_id, phone, month, day, added_by, added_at) "
                + "VALUES (?, ?, 5, 6, ?, now())", salon, PHONE, owner);   // from before 21 Dec 2026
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

    // ---------- the thank-you, the only WhatsApp message to walk-ins (21 Dec 2026) ----------

    @Test
    void theThankYouGoesWhenTheServicesEndOnEveryPlanOncePerSalonEver() {
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);   // Start: it goes on every plan
        assertThat(state(PHONE)).containsEntry("available", true).containsEntry("capUsedUp", null);
        // An older partner app (it shows the words of 17 Dec, or none): no tick offered
        for (Map<String, Object> old : List.<Map<String, Object>>of(Map.of("phone", PHONE),
                Map.of("phone", PHONE, "waWords", "2026-12-17"))) {
            assertThat(map(post("/salon/walk-ins/number", old, owner).body())).containsEntry("available", false);
        }
        linkCode("87v5vig");
        Instant end = keptTime();
        assertThat(end).isEqualTo(NOW.plus(Duration.ofMinutes(30)));   // the start + Haircut's 30 minutes
        // Queued READY: a server from before this round claims only WAITING rows, so it can't skip it for good
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU' AND status = 'READY'")).isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE status = 'WAITING'")).isZero();
        CLOCK.set(end.minusSeconds(1));
        assertThat(whatsApp.runOnce()).isZero();
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT).containsExactly(new Sent(PHONE, WhatsAppTemplates.Kind.THANK_YOU, false, "en",
                List.of("Sharma Hair", "87v5vig")));   // https://clozest.in/?from=87v5vig
        assertThat(map(get("/salon/whatsapp/month", owner).body())).containsEntry("used", 1).containsEntry("cap", 0);
        // The next visit: this salon thanked the number already, ever
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'ALREADY_THANKED'")).isEqualTo(1);
        assertThat(SENT).hasSize(1);
    }

    /** Today's words and those of 21 Dec 2026 are the same yes; each is kept as it was given, never rewritten. */
    @Test
    void aYesUnderTodaysWordsAndOneOf21DecemberBothGetTheThankYou() {
        List<String> both = List.of(CustomerStore.WORDS_CURRENT, "2026-12-21");
        assertThat(CustomerStore.WORDS_CURRENT).isNotIn("V1", "2026-12-17", "2026-12-21");
        int i = 0;
        for (String words : both) {
            String phone = "984801240" + i++;
            assertThat(map(post("/salon/walk-ins/number", Map.of("phone", phone, "waWords", words), owner).body()))
                    .as(words).containsEntry("available", true);
            Reply w = walkIn(Map.of("phone", phone, "whatsappOk", true, "waWords", words));
            assertThat(w.status()).as(w.text()).isBetween(200, 201);
            CLOCK.advance(Duration.ofMinutes(31));
            assertThat(whatsApp.runOnce()).as(words).isEqualTo(1);
            // The next visit, no tick shown: the yes stays, under the words it was given
            walkIn(Map.of("phone", phone));
            CLOCK.advance(Duration.ofMinutes(31));
            whatsApp.runOnce();
            assertThat(jdbc.queryForList("SELECT DISTINCT wa_words FROM walk_in_contacts WHERE phone = ?", String.class, phone))
                    .containsExactly(words);
        }
        assertThat(SENT).extracting(Sent::phone).containsExactly("9848012400", "9848012401");
        // The words before the thank-you: no tick; a yes under those of 17 Dec is kept and gets none; V1 is refused
        for (String old : List.of("2026-12-17", "V1")) {
            assertThat(map(post("/salon/walk-ins/number", Map.of("phone", PHONE, "waWords", old), owner).body()))
                    .as(old).containsEntry("available", false);
        }
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", "2026-12-17"));
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).hasSize(2);
        assertThat(walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", "V1")).status()).isEqualTo(400);
    }

    /** The queue holds no code: a message queued by the server before this one gets the link when it goes. */
    @Test
    void aThankYouQueuedBeforeCarriesTheLinkOfItsOwnSalon() {
        linkCode("87v5vig");
        UUID other = UUID.randomUUID();
        TestData.salon(jdbc, other, person("Another owner"));
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Other', link_code = 'k7m2q9x' WHERE id = ?", other);
        Instant end = keptTime();
        assertThat(jdbc.queryForObject("SELECT array_to_string(params, '|') FROM whatsapp_messages WHERE kind = 'THANK_YOU'",
                String.class)).isEqualTo("Sharma Hair");
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT.get(0).values()).containsExactly("Sharma Hair", "87v5vig");
    }

    /** A code of digits only would be read as a number: such a salon's message carries its number, as before. */
    @Test
    void aSalonWhoseLinkCodeHasNoLetterSendsItsNumber() {
        linkCode("2345678");
        Long number = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        CLOCK.set(keptTime());
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT.get(0).values()).containsExactly("Sharma Hair", String.valueOf(number));
    }

    @Test
    void theThankYouNamesTheApprovedNameAndRefusesANameWithANumberOrALink() {
        // Renamed since its approval: the approved name goes, never the new one waiting for its check
        APPROVED.put(salon, "Sharma Hair");
        jdbc.update("UPDATE shops SET name = 'Sharma Hair 98480 12345' WHERE id = ?", salon);
        Instant end = keptTime();
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(SENT.get(0).values().get(0)).isEqualTo("Sharma Hair");
        // An approved name that itself holds a number, a link, a line break or a direction mark: not sent
        for (String bad : List.of("Sharma 98480 12345", "Sharma 98765/43210", "Sharma 98765X43210", "Sharma cheapdeals.in",
                "Sharma\nHair", "Sharma \u202eriaH")) {
            APPROVED.put(salon, bad);
            jdbc.update("DELETE FROM whatsapp_thanked");
            jdbc.update("DELETE FROM whatsapp_messages");
            walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
            CLOCK.advance(Duration.ofMinutes(31));
            assertThat(whatsApp.runOnce()).as(bad).isZero();
            assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'BAD_VALUE'")).as(bad).isEqualTo(1);
        }
        assertThat(SENT).hasSize(1);
    }

    @Test
    void moreThan50NewYesesInADayHoldTheSalonsThankYousUntilASuperAdminReleasesThem() {
        for (int i = 0; i < 50; i++) {
            pastWalkIn(String.format("98400%05d", i), CLOCK.instant().minus(Duration.ofMinutes(1)));
        }
        Instant end = keptTime();   // the 51st new yes today
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'READY' AND reason = 'HELD'")).isEqualTo(1);
        assertThat(count("whatsapp_salon_holds WHERE shop_id = '" + salon + "' AND yeses = 51")).isEqualTo(1);
        // Support can't release it; a super admin can
        UUID boss = person("Prem");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        UUID support = supportPerson();
        // The held list: super admins only
        assertThat(adminGet("/admin/whatsapp/holds", support).status()).isEqualTo(403);
        Reply holds = adminGet("/admin/whatsapp/holds", boss);
        assertThat(holds.status()).as(holds.text()).isEqualTo(200);
        assertThat((List<?>) holds.body()).hasSize(1);
        Map<?, ?> held = map(((List<?>) holds.body()).get(0));
        assertThat(held.get("shopId")).isEqualTo(salon.toString());
        assertThat(held.get("day")).isEqualTo(jdbc.queryForObject("SELECT day::text FROM whatsapp_salon_holds",
                String.class));
        assertThat(held.get("yeses")).isEqualTo(51);
        assertThat(held.get("heldAt")).isNotNull();
        assertThat(adminPost("/admin/whatsapp/holds/" + salon + "/release", Map.of(), support).status())
                .isEqualTo(403);
        Reply released = adminPost("/admin/whatsapp/holds/" + salon + "/release", Map.of(), boss);
        assertThat(released.status()).as(released.text()).isEqualTo(200);
        assertThat(map(released.body())).containsEntry("released", 1);
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat((List<?>) adminGet("/admin/whatsapp/holds", boss).body()).as("released: off the list").isEmpty();
    }

    @Test
    void exactly50NewYesesInADayDontSetOffTheBrake() {
        for (int i = 0; i < 49; i++) {
            pastWalkIn(String.format("98400%05d", i), CLOCK.instant().minus(Duration.ofMinutes(1)));
        }
        Instant end = keptTime();   // the 50th new yes today: still within the limit
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE reason = 'HELD'")).isZero();
        assertThat(count("whatsapp_salon_holds")).isZero();
    }

    @Test
    void aHoldStaysTheNextDayUntilReleasedAndLateYesesCountOnTheirOwnDay() {
        // 51 new yeses after 21:00: their thank-yous go the next morning, still judged by the day the yes was given
        CLOCK.set(india("2026-12-16T21:30"));
        for (int i = 0; i < 50; i++) {
            pastWalkIn(String.format("98400%05d", i), CLOCK.instant());
        }
        Reply late = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        assertThat(late.status()).as(late.text()).isBetween(200, 201);
        CLOCK.set(india("2026-12-17T10:00"));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE reason = 'HELD'")).isEqualTo(1);
        assertThat(count("whatsapp_salon_holds WHERE day = DATE '2026-12-16'")).isEqualTo(1);
        // The next day a single new walk-in: the hold stays until a super admin releases it
        CLOCK.set(india("2026-12-18T10:00"));
        walkIn(Map.of("phone", "9848012311", "whatsappOk", true, "waWords", WORDS));
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE reason = 'HELD'")).isEqualTo(2);
        assertThat(SENT).isEmpty();
        // Released: the answer counts the held thank-yous let go (2, from one hold), and they go now, not in 30 minutes
        UUID boss = person("Prem");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        Reply released = adminPost("/admin/whatsapp/holds/" + salon + "/release", Map.of(), boss);
        assertThat(released.status()).as(released.text()).isEqualTo(200);
        assertThat(map(released.body())).containsEntry("released", 2);
        assertThat(whatsApp.runOnce()).isEqualTo(2);
        // Nothing held any more: 0
        assertThat(map(adminPost("/admin/whatsapp/holds/" + salon + "/release", Map.of(), boss).body()))
                .containsEntry("released", 0);
    }

    @Test
    void regularsTickedAgainDontSetOffTheBrake() {
        // 60 regulars who said yes before, ticked again today
        for (int i = 0; i < 60; i++) {
            String phone = String.format("98400%05d", i);
            pastWalkIn(phone, CLOCK.instant().minus(Duration.ofDays(10)));
            pastWalkIn(phone, CLOCK.instant().minus(Duration.ofMinutes(1)));
        }
        Instant end = keptTime();
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("whatsapp_salon_holds")).isZero();
    }

    @Test
    void noThankYouInTheNameOfASalonHiddenForNotPaying() {
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, updated_at) "
                + "VALUES (?, ?, ?, now(), now())", salon, Timestamp.from(NOW.minus(Duration.ofDays(5))),
                Timestamp.from(NOW.minus(Duration.ofDays(2))));
        paymentsReady = true;
        Instant end = keptTime();
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'UNPAID'")).isEqualTo(1);
        assertThat(SENT).isEmpty();
    }

    @Test
    void onceEverStillHoldsAfterTheMessagesAre90DaysOldAndGoesWithTheNumber() {
        Instant end = keptTime();
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        // 100 days later the sent message is cleaned up (90 days); the number comes back with its yes
        CLOCK.set(end.plus(Duration.ofDays(100)));
        assertThat(retention.runOnce()).isPositive();
        assertThat(count("whatsapp_messages WHERE kind = 'THANK_YOU'")).isZero();
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE reason = 'ALREADY_THANKED'")).isEqualTo(1);
        assertThat(SENT).hasSize(1);
        // The number's walk-in rows go (12 months on): its mark goes with them
        jdbc.update("DELETE FROM walk_in_contacts WHERE phone = ?", PHONE);
        retention.runOnce();
        assertThat(count("whatsapp_thanked")).isZero();
    }

    @Test
    void aClearRefusalTakesTheMarkBackSoTheThankYouMayGoOnceLater() {
        Instant end = keptTime();
        CLOCK.set(end);
        failWith = new WhatsAppTemplates.Failed("HTTP_400", false);
        whatsApp.runOnce();
        assertThat(count("whatsapp_thanked")).isZero();
        failWith = new WhatsAppTemplates.Failed("NO_ANSWER", false, true);
        walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        CLOCK.advance(Duration.ofMinutes(31));
        whatsApp.runOnce();
        assertThat(count("whatsapp_thanked")).as("it may have gone: kept").isEqualTo(1);
    }

    @Test
    void aThankYouIsDropped3DaysAfterItWasQueuedAndNotSentForAMissedOrCancelledVisit() {
        // Sneha's M1: TOO_LATE (3 days), CHANGED for a no-show and for a cancelled visit, each asserted by its reason
        Instant end = keptTime();
        CLOCK.set(end.plus(Duration.ofDays(3)).plusSeconds(1));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'TOO_LATE'")).isEqualTo(1);
        for (String status : List.of("NO_SHOW", "CANCELLED_BY_SALON")) {
            Reply visit = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
            jdbc.update("UPDATE appointments SET status = ? WHERE id = ?", status, id(visit));
            CLOCK.advance(Duration.ofMinutes(31));
            assertThat(whatsApp.runOnce()).isZero();
            assertThat(jdbc.queryForObject("SELECT status || ' ' || reason FROM whatsapp_messages WHERE ref_id = ?",
                    String.class, id(visit))).as(status).isEqualTo("SKIPPED CHANGED");
        }
        assertThat(SENT).isEmpty();
    }

    @Test
    void aKeptWalkInThatNeverStartedIsNotThankedAtItsPlannedEnd() {
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        assertThat(kept.status()).as(kept.text()).isBetween(200, 201);
        CLOCK.set(at.plus(Duration.ofMinutes(31)));   // past its planned end, still not started (not marked missed yet)
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE status = 'READY' AND reason = 'NOT_STARTED'")).isEqualTo(1);
        assertThat(SENT).isEmpty();
    }

    @Test
    void aFinishedWalkInIsThankedThenAndAKeptOneFollowsItsRealStart() {
        Reply now = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS));
        CLOCK.set(NOW.plus(Duration.ofMinutes(10)));
        Reply finished = post("/salon/appointments/" + id(now) + "/finish", Map.of(), owner);
        assertThat(finished.status()).as(finished.text()).isEqualTo(200);
        assertThat(whatsApp.runOnce()).as("at Finish, before the planned end").isEqualTo(1);

        // A kept walk-in started 5 minutes late: its thank-you follows the new end
        String other = "9848012399";
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", other, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        assertThat(map(kept.body()).get("whatsAppReminderAt")).as("no reminder any more").isNull();
        CLOCK.set(at.plus(Duration.ofMinutes(5)));
        Reply started = post("/salon/appointments/" + id(kept) + "/start", Map.of(), owner);
        assertThat(started.status()).as(started.text()).isEqualTo(200);
        Instant ends = jdbc.queryForObject("SELECT ends_at FROM appointments WHERE id = ?", Timestamp.class, id(kept))
                .toInstant();
        assertThat(ends).isEqualTo(at.plus(Duration.ofMinutes(35)));
        assertThat(jdbc.queryForObject("SELECT send_at FROM whatsapp_messages WHERE ref_id = ?", Timestamp.class,
                id(kept)).toInstant()).isEqualTo(ends);
        CLOCK.set(ends);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
    }

    @Test
    void noThankYouToANumberWithAnAccountForACancelledVisitOrAtNight() {
        // A number with a Clozest account: none (its account is asked to rate the visit instead)
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        Instant end = keptTime();
        CLOCK.set(end);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE reason = 'HAS_APP'")).isEqualTo(1);

        // Cancelled before its end: none
        String second = "9848012388";
        Reply kept = walkIn(Map.of("phone", second, "whatsappOk", true, "waWords", WORDS, "startAt",
                NOW.plus(Duration.ofHours(4)).toString()));
        assertThat(post("/salon/appointments/" + id(kept) + "/cancel", Map.of("reason", "Not coming"), owner).status())
                .isEqualTo(200);
        CLOCK.set(NOW.plus(Duration.ofHours(5)));
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE phone = '" + second + "' AND status = 'SENT'")).isZero();

        // Ending at 21:15 India time: at 10:00 the next morning
        String third = "9848012377";
        CLOCK.set(india("2026-12-16T20:45"));
        walkIn(Map.of("phone", third, "whatsappOk", true, "waWords", WORDS));
        CLOCK.set(india("2026-12-16T21:15"));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(jdbc.queryForMap("SELECT status, reason, send_at FROM whatsapp_messages WHERE phone = ?", third))
                .containsEntry("status", "READY").containsEntry("reason", "HOURS")
                .containsEntry("send_at", Timestamp.from(india("2026-12-17T10:00")));
        CLOCK.set(india("2026-12-17T10:00"));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
    }

    @Test
    void theKindsThatWentAreNeverSent() {
        waiting(PHONE, "REMINDER", List.of("Sharma Hair", "3:00 PM", "Ravi"), NOW);
        waiting(PHONE, "BIRTHDAY", List.of("Venu", "Sharma Hair"), NOW);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(SENT).isEmpty();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'RETIRED'")).isEqualTo(2);
    }

    // ---------- come-back reminders and birthday wishes, in the app ----------

    @Test
    void aWalkInsComeBackGoesInTheAppToTheAccountItsNumberHasNeverOnWhatsAppAndAStopDoesntStopIt() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        String noAccount = "9848012366";
        dueComeBackNow(PHONE);
        dueComeBackNow(noAccount);
        stopOrStart("STOP");   // WhatsApp only
        assertThat(whatsApp.runOnce()).as("the come-back, and the reply to the STOP").isEqualTo(2);
        assertThat(SENT).isEmpty();
        assertThat(TEXTS).hasSize(1);
        assertThat(count("whatsapp_messages WHERE kind = 'COME_BACK'")).as("none for the number without the app")
                .isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE kind = 'COME_BACK' AND status = 'IN_APP'")).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT user_id, url, body FROM notification_jobs WHERE type = 'BOOKING_COME_BACK'"))
                .containsEntry("user_id", account).containsEntry("url", "/salons/" + salon);
        // On Start: none
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        dueComeBackNow(PHONE);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE kind = 'COME_BACK'")).isEqualTo(1);
    }

    @Test
    void aComeBackNotSentWithin7DaysOfBeingDueIsDropped() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        pastWalkIn(PHONE, CLOCK.instant().minus(Duration.ofDays(30)));
        UUID visit = jdbc.queryForObject("SELECT appointment_id FROM walk_in_contacts WHERE phone = ? "
                + "ORDER BY created_at DESC LIMIT 1", UUID.class, PHONE);
        // Queued (due) 7 days and a minute ago, never sent since (say the queue was stopped): dropped, TOO_LATE
        comeBackQueuedAt(visit, CLOCK.instant().minus(Duration.ofDays(7)).minus(Duration.ofMinutes(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("whatsapp_messages WHERE kind = 'COME_BACK' AND status = 'SKIPPED' AND reason = 'TOO_LATE'"))
                .isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_COME_BACK'")).isZero();
        // One queued a minute under 7 days ago still goes
        jdbc.update("DELETE FROM whatsapp_messages");
        comeBackQueuedAt(visit, CLOCK.instant().minus(Duration.ofDays(7)).plus(Duration.ofMinutes(1)));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("notification_jobs WHERE type = 'BOOKING_COME_BACK'")).isEqualTo(1);
    }

    private void comeBackQueuedAt(UUID visit, Instant at) {
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, status, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'COME_BACK', ?, 'en', ARRAY['Haircut', 'Sharma Hair'], ?, "
                + "'READY', ?, ?)", UUID.randomUUID(), salon, PHONE, visit, Timestamp.from(CLOCK.instant()),
                Timestamp.from(at), Timestamp.from(at));
    }

    @Test
    void aWalkInsComeBackRespectsTheAccountsSwitchAndTheRatingsGuards() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        // Come-back reminders switched off in the customer app: none
        jdbc.update("INSERT INTO salon_customer_prefs (user_id, come_back_reminders, updated_at) VALUES (?, false, now())",
                account);
        dueComeBackNow(PHONE);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_COME_BACK'")).isZero();
        // Switched on: it goes
        jdbc.update("UPDATE salon_customer_prefs SET come_back_reminders = true WHERE user_id = ?", account);
        CLOCK.advance(Duration.ofDays(1));   // the next visit's come-back (its own row)
        dueComeBackNow(PHONE);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        // An account made after the walk-in (a salon typing a Clozest user's number), or one working there: none
        String later = "9848012377";
        pastWalkIn(later, CLOCK.instant().minus(Duration.ofDays(20)));
        UUID newer = UUID.randomUUID();
        TestData.user(jdbc, newer, later);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(CLOCK.instant()), newer);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(400))),
                newer);
        TestData.member(jdbc, salon, newer, "HELPER");
        dueComeBackNow(later);
        int before = count("notification_jobs WHERE type = 'BOOKING_COME_BACK'");
        whatsApp.runOnce();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_COME_BACK'")).isEqualTo(before);
    }

    @Test
    void anAccountWhoseNumberWalkedInIsWishedInTheAppByThatSalonButNotOneMadeAfterTheWalkIn() {
        UUID asha = person("Asha");
        madeLongAgo(asha);
        put("/me/birthday", Map.of("month", 12, "day", 16), asha);
        String ashaPhone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, asha);
        pastWalkIn(ashaPhone, CLOCK.instant().minus(Duration.ofDays(40)));   // a walk-in, never a booking
        // Made after its number walked in (a salon typing a Clozest user's number): no wish
        String late = "9848012388";
        pastWalkIn(late, CLOCK.instant().minus(Duration.ofDays(40)));
        UUID newer = UUID.randomUUID();
        TestData.user(jdbc, newer, late);
        put("/me/birthday", Map.of("month", 12, "day", 16), newer);
        // Renamed since its last approval: the wish names it as approved (Sneha's re-check)
        APPROVED.put(salon, "Sharma Hair");
        jdbc.update("UPDATE shops SET name = 'Sharma Hair Studio' WHERE id = ?", salon);
        CLOCK.set(india("2026-12-16T14:00"));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT user_id FROM notification_jobs WHERE type = 'BOOKING_BIRTHDAY'",
                UUID.class)).isEqualTo(asha);
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'BOOKING_BIRTHDAY' LIMIT 1",
                String.class)).startsWith("Wishes from Sharma Hair,");
        assertThat(count("whatsapp_messages WHERE kind = 'APP_WISH' AND status = 'IN_APP' AND shop_id = '" + salon + "'"))
                .isEqualTo(1);
        assertThat(SENT).as("never on WhatsApp").isEmpty();
        // The walk-in salon sends the wish but never sees the birthday: not on its Customers list, nor the customer's page
        Reply list = get("/salon/customers", owner);
        assertThat(list.status()).as(list.text()).isEqualTo(200);
        for (Object item : (List<?>) map(list.body()).get("items")) {
            assertThat(map(item).get("birthday")).as(list.text()).isNull();
            assertThat(map(item).get("kind")).as("never as an online customer of this salon").isEqualTo("WALK_IN");
        }
        assertThat(map(get("/salon/customers/" + walkInCustomerId() + "/whatsapp", owner).body()))
                .containsEntry("birthday", null);
        assertThat(list.text()).doesNotContain("\"month\":12").doesNotContain("\"day\":16");
    }

    // ---------- rules that lost their tests this round (Sneha's M1, Siddharth's L8) ----------

    @Test
    void comeBacksPastTheDaysSixMoveToTheSalonsNextOpenDay() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        // Six salons' come-backs went today, two hours apart; a seventh is due at 20:30
        for (int i = 0; i < 6; i++) {
            UUID other = otherSalon("Salon " + i);
            Instant went = india("2026-12-16T08:00").plus(Duration.ofHours(2L * i));
            jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, "
                    + "status, created_at, updated_at) VALUES (?, ?, ?, 'COME_BACK', ?, 'en', ARRAY['Haircut', 'S'], ?, "
                    + "'IN_APP', ?, ?)", UUID.randomUUID(), other, PHONE, UUID.randomUUID(), Timestamp.from(went),
                    Timestamp.from(went), Timestamp.from(went));
        }
        Instant late = india("2026-12-16T20:30");
        waitingAt(salon, PHONE, "COME_BACK", List.of("Haircut", "Sharma Hair"), late);
        CLOCK.set(late);
        assertThat(whatsApp.runOnce()).isZero();
        List<Timestamp> moved = jdbc.queryForList("SELECT send_at FROM whatsapp_messages WHERE reason = 'TOMORROW'",
                Timestamp.class);
        assertThat(moved).as("the seventh of the day").hasSize(1);
        assertThat(java.time.LocalDate.ofInstant(moved.get(0).toInstant(), java.time.ZoneId.of("Asia/Kolkata")))
                .isEqualTo(java.time.LocalDate.of(2026, 12, 17));
    }

    @Test
    void onGrowAWalkInsComeBackGoesAtTheirOwnGapBeforeTheServicesDays() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        pastWalkIn(PHONE, CLOCK.instant().minus(Duration.ofDays(12)));
        UUID visit = jdbc.queryForObject("SELECT appointment_id FROM walk_in_contacts WHERE phone = ?", UUID.class, PHONE);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at, own_gap_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", visit, salon, PHONE,
                Timestamp.from(CLOCK.instant().minus(Duration.ofDays(12))),
                Timestamp.from(CLOCK.instant().plus(Duration.ofDays(9))), Timestamp.from(CLOCK.instant()));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE kind = 'COME_BACK' AND status = 'IN_APP'")).isEqualTo(1);
        assertThat(count("walk_in_follow_ups WHERE remind_at IS NULL AND own_gap_at IS NULL")).isEqualTo(1);
    }

    @Test
    void aKeptWalkInStartedEarlyIsThankedAtItsNewEnd() {
        Instant at = NOW.plus(Duration.ofHours(3));
        Reply kept = walkIn(Map.of("phone", PHONE, "whatsappOk", true, "waWords", WORDS, "startAt", at.toString()));
        CLOCK.set(at.minus(Duration.ofMinutes(10)));
        Reply started = post("/salon/appointments/" + id(kept) + "/start", Map.of(), owner);
        assertThat(started.status()).as(started.text()).isEqualTo(200);
        Instant ends = jdbc.queryForObject("SELECT ends_at FROM appointments WHERE id = ?", Timestamp.class, id(kept))
                .toInstant();
        assertThat(ends).isBefore(at.plus(Duration.ofMinutes(30)));
        assertThat(jdbc.queryForObject("SELECT send_at FROM whatsapp_messages WHERE ref_id = ?", Timestamp.class,
                id(kept)).toInstant()).isEqualTo(ends);
    }

    @Test
    void aSecondWishFromTheSameSalonTheSameDayIsLeftOut() {
        UUID customer = appCustomerWithBirthday("Asha", 12, 16);
        String phone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, customer);
        Instant two = india("2026-12-16T14:00");
        CLOCK.set(two);
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, language, params, send_at, status, created_at, "
                + "updated_at) VALUES (?, ?, ?, 'APP_WISH', 'en', ARRAY['Sharma Hair'], ?, 'IN_APP', ?, ?)",
                UUID.randomUUID(), salon, phone, Timestamp.from(two.minus(Duration.ofHours(3))),
                Timestamp.from(two.minus(Duration.ofHours(3))), Timestamp.from(two.minus(Duration.ofHours(3))));
        waitingAt(salon, phone, "APP_WISH", List.of("Sharma Hair"), two);
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'SAME_SALON'")).isEqualTo(1);
    }

    @Test
    void anAccountDeletedSinceQueuingGetsNoComeBackNorWish() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        Instant two = india("2026-12-16T14:00");
        CLOCK.set(two);
        waitingAt(salon, PHONE, "COME_BACK", List.of("Haircut", "Sharma Hair"), two);
        waitingAt(otherSalon("Anand Salon"), PHONE, "APP_WISH", List.of("Anand Salon"), two);
        jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL, name = NULL, email = NULL, email_verified_at = NULL "
                + "WHERE id = ?", account);   // as account deletion leaves it
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NO_APP'")).isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'NO_ACCOUNT'")).isEqualTo(1);
        assertThat(count("notification_jobs")).isZero();
    }

    @Test
    void oneSalonsInAppComeBacksToANumberAreOneADayAndFourAMonth() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        Instant two = india("2026-12-16T14:00");
        CLOCK.set(two);
        // One went this morning (3 hours ago): today's one
        inAppComeBack(two.minus(Duration.ofHours(3)));
        waitingAt(salon, PHONE, "COME_BACK", List.of("Haircut", "Sharma Hair"), two);
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'LIMIT'")).as("1 a day").isEqualTo(1);
        // Four on earlier days this month: the month's four
        jdbc.update("DELETE FROM whatsapp_messages");
        for (int day : new int[] {2, 5, 8, 11}) {
            inAppComeBack(india("2026-12-" + String.format("%02d", day) + "T10:00"));
        }
        waitingAt(salon, PHONE, "COME_BACK", List.of("Haircut", "Sharma Hair"), two);
        whatsApp.runOnce();
        assertThat(count("whatsapp_messages WHERE status = 'SKIPPED' AND reason = 'LIMIT'")).as("4 a month").isEqualTo(1);
        assertThat(count("whatsapp_messages WHERE status = 'IN_APP' AND updated_at >= '2026-12-16'")).isZero();
    }

    /** A come-back from this salon to PHONE that went in the app at {@code at}. */
    private void inAppComeBack(Instant at) {
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, status, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'COME_BACK', ?, 'en', ARRAY['Haircut', 'Sharma Hair'], ?, "
                + "'IN_APP', ?, ?)", UUID.randomUUID(), salon, PHONE, UUID.randomUUID(), Timestamp.from(at),
                Timestamp.from(at), Timestamp.from(at));
    }

    /** The account was made long before any walk-in of its number (as a real customer's). */
    private void madeLongAgo(UUID account) {
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(400))),
                account);
    }

    @Test
    void severalSalonsComeBacksGoTwoHoursApartTheLatestVisitedFirstAndAClosedDayMovesOne() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        UUID older = otherSalon("Anand Salon");
        UUID closed = otherSalon("Closed Wednesdays");
        jdbc.update("DELETE FROM salon_hours WHERE shop_id = ? AND weekday = 3", closed);   // 16 Dec is a Wednesday
        completedBooking(older, account, NOW.minus(Duration.ofDays(9)));
        completedBooking(salon, account, NOW.minus(Duration.ofDays(2)));   // visited last
        completedBooking(closed, account, NOW.minus(Duration.ofDays(20)));
        Instant ten = india("2026-12-16T10:00");
        waitingAt(older, PHONE, "COME_BACK", List.of("Haircut", "Anand Salon"), ten);
        waitingAt(salon, PHONE, "COME_BACK", List.of("Haircut", "Sharma Hair"), ten);
        waitingAt(closed, PHONE, "COME_BACK", List.of("Haircut", "Closed Wednesdays"), ten);
        CLOCK.set(ten);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(inAppFrom()).containsExactly(salon);
        assertThat(jdbc.queryForObject("SELECT send_at FROM whatsapp_messages WHERE shop_id = ?", Timestamp.class,
                closed).toInstant()).as("its next open day, at 08:00").isEqualTo(india("2026-12-17T08:00"));
        CLOCK.set(ten.plus(Duration.ofMinutes(1)));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT send_at FROM whatsapp_messages WHERE shop_id = ?", Timestamp.class,
                older).toInstant()).as("two hours after the first").isEqualTo(india("2026-12-16T12:00"));
        CLOCK.set(india("2026-12-16T12:00"));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(inAppFrom()).containsExactly(salon, older);
        // The next day the closed salon's goes at its opening, 08:00 (the day's first)
        CLOCK.set(india("2026-12-17T08:00"));
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(inAppFrom()).containsExactly(salon, older, closed);
    }

    @Test
    void birthdayWishesGoTwoHoursApartTheLatestVisitedFirstSixADayAndNoneFromASalonClosedThatDay() {
        UUID customer = person("Asha");
        put("/me/birthday", Map.of("month", 12, "day", 16), customer);
        String phone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, customer);
        List<UUID> byVisit = new ArrayList<>();
        byVisit.add(salon);
        for (int i = 1; i < 7; i++) {
            byVisit.add(otherSalon("Salon " + i));
        }
        UUID closed = otherSalon("Closed today");
        jdbc.update("DELETE FROM salon_hours WHERE shop_id = ? AND weekday = 3", closed);
        for (int i = 0; i < byVisit.size(); i++) {
            completedBooking(byVisit.get(i), customer, NOW.minus(Duration.ofDays(2L + i)));   // the first, last
        }
        completedBooking(closed, customer, NOW.minus(Duration.ofDays(30)));
        CLOCK.set(india("2026-12-16T08:00"));
        assertThat(birthdayJob.runOnce()).isEqualTo(8);
        for (String hour : List.of("08", "10", "12", "14", "16", "18", "20")) {
            CLOCK.set(india("2026-12-16T" + hour + ":00"));
            whatsApp.runOnce();
            CLOCK.set(india("2026-12-16T" + hour + ":01"));
            whatsApp.runOnce();
        }
        assertThat(inAppFrom()).as("two hours apart, by the latest visit").containsExactlyElementsOf(byVisit.subList(0, 6));
        assertThat(jdbc.queryForList("SELECT updated_at FROM whatsapp_messages WHERE status = 'IN_APP' ORDER BY "
                + "updated_at", Timestamp.class)).extracting(Timestamp::toInstant).containsExactly(
                india("2026-12-16T08:00"), india("2026-12-16T10:00"), india("2026-12-16T12:00"),
                india("2026-12-16T14:00"), india("2026-12-16T16:00"), india("2026-12-16T18:00"));
        assertThat(jdbc.queryForObject("SELECT reason FROM whatsapp_messages WHERE shop_id = ?", String.class,
                byVisit.get(6))).as("the salon visited longest ago is left out").isEqualTo("TOO_MANY_TODAY");
        assertThat(jdbc.queryForObject("SELECT reason FROM whatsapp_messages WHERE shop_id = ?", String.class, closed))
                .isEqualTo("SALON_CLOSED");
        assertThat(count("notification_jobs WHERE type = 'BOOKING_BIRTHDAY' AND user_id = '" + customer + "'"))
                .isEqualTo(6);
        assertThat(phone).isNotNull();
    }

    @Test
    void aWishWaitsForItsSalonToOpenAndIsForItsOwnIndiaDayOnly() {
        UUID customer = appCustomerWithBirthday("Asha", 12, 16);
        jdbc.update("UPDATE salon_hours SET open_min = 660 WHERE shop_id = ?", salon);   // opens at 11:00
        CLOCK.set(india("2026-12-16T08:00"));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT send_at FROM whatsapp_messages", Timestamp.class).toInstant())
                .isEqualTo(india("2026-12-16T11:00"));
        // Still waiting at midnight India time: it was for yesterday
        CLOCK.set(india("2026-12-17T00:00"));
        jdbc.update("UPDATE whatsapp_messages SET send_at = ?", Timestamp.from(CLOCK.instant()));
        assertThat(whatsApp.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT reason FROM whatsapp_messages", String.class)).isEqualTo("LATE");
        assertThat(count("notification_jobs WHERE user_id = '" + customer + "' AND type = 'BOOKING_BIRTHDAY'")).isZero();
    }

    // ---------- the salon's own line ----------

    @Test
    void theSalonsLineGoesWithItsInAppMessagesAndAChangeCountsForThoseWaiting() {
        Reply set = put("/salon/message-lines", Map.of("comeBack", "Ask for Raju", "birthday", "Come and see us"),
                owner);
        assertThat(set.status()).as(set.text()).isEqualTo(200);
        assertThat(map(set.body())).containsEntry("comeBack", "Ask for Raju")
                .containsEntry("birthday", "Come and see us").containsEntry("plan", true);
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        madeLongAgo(account);
        dueComeBackNow(PHONE);
        whatsApp.runOnce();
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'BOOKING_COME_BACK'",
                String.class)).endsWith(". Ask for Raju");
        UUID customer = appCustomerWithBirthday("Asha", 12, 16);
        CLOCK.set(india("2026-12-16T14:00"));
        assertThat(birthdayJob.runOnce()).isEqualTo(1);
        assertThat(put("/salon/message-lines", Map.of("birthday", "Happy birthday from Ravi"), owner).status())
                .isEqualTo(200);
        assertThat(whatsApp.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'BOOKING_BIRTHDAY' AND "
                + "user_id = ?", String.class, customer)).isEqualTo("Wishes from Sharma Hair, on Clozest. Happy birthday "
                + "from Ravi");
        // One saved before prices were refused doesn't go
        jdbc.update("UPDATE salon_message_lines SET line = '50% off this week' WHERE kind = 'BIRTHDAY'");
        UUID next = appCustomerWithBirthday("Ben", 12, 16);
        birthdayJob.runOnce();
        whatsApp.runOnce();
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'BOOKING_BIRTHDAY' AND "
                + "user_id = ?", String.class, next)).isEqualTo("Wishes from Sharma Hair, on Clozest.");
        jdbc.update("UPDATE salon_message_lines SET line = 'Happy birthday from Ravi' WHERE kind = 'BIRTHDAY'");
        // An empty one removes it
        assertThat(map(put("/salon/message-lines", Map.of("comeBack", ""), owner).body())).containsEntry("comeBack", null)
                .containsEntry("birthday", "Happy birthday from Ravi");
    }

    @Test
    void theSalonsLineIsOneShortLineWithoutLinksOrNumbersOwnerOnlyOnGrowAndPro() {
        for (String bad : List.of("Call 98480 12345", "Code 123456", "Book at www.example.com", "mail me@x.in",
                "One\nTwo", "x".repeat(101), "Look\u202eright", "Call 98765/43210", "Call 98765x43210",
                "Call 98765,43210", "Call 98765X43210", "Call 98765 o 43210", "Call 98765.Y.43210")) {
            Reply r = put("/salon/message-lines", Map.of("comeBack", bad), owner);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(map(map(r.body()).get("details"))).as(bad).containsKey("comeBack");
        }
        for (String price : List.of("Open 10am to 8pm, 20% off", "Haircut only 99", "A free head massage", "₹200 haircut",
                "Haircut 99", "सिर्फ 99 में हेयरकट")) {
            Reply r = put("/salon/message-lines", Map.of("birthday", price), owner);
            assertThat(r.status()).as(price).isEqualTo(400);
            assertThat(map(r.body())).as(price).containsEntry("code", "LINE_PRICE")
                    .containsEntry("details", Map.of("field", "birthday", "birthday", "can't have a price or a discount"));
        }
        assertThat(count("salon_message_lines")).isZero();
        // Ordinary lines stay allowed
        for (String ok : List.of("Ask for Dr. Raju", "Open 10am to 8pm", "100% Ayurvedic products")) {
            Reply r = put("/salon/message-lines", Map.of("comeBack", ok), owner);
            assertThat(r.status()).as(ok + ": " + r.text()).isEqualTo(200);
        }
        assertThat(put("/salon/message-lines", Map.of("comeBack", "धन्यवाद, फिर आइए"), owner).status()).isEqualTo(200);
        UUID helper = person("Helper");
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(put("/salon/message-lines", Map.of("comeBack", "Hi"), helper).status()).isEqualTo(403);
        assertThat(map(get("/salon/message-lines", helper).body())).containsEntry("comeBack", "धन्यवाद, फिर आइए");
        jdbc.update("DELETE FROM salon_plans WHERE shop_id = ?", salon);
        Reply start = put("/salon/message-lines", Map.of("comeBack", "Hi"), owner);
        assertThat(start.status()).isEqualTo(409);
        assertThat(start.code()).isEqualTo("PLAN_FEATURE");
    }

    // ---------- "How was your visit?" for a walk-in whose number has an account ----------

    @Test
    void aWalkInWithAnAccountIsAskedToRateTheVisitAtItsEndAndOnlyThatAccountMayRateIt() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(10))),
                account);
        Reply visit = walkIn(Map.of("phone", PHONE));
        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));
        assertThat(post("/salon/appointments/" + id(visit) + "/finish", Map.of(), owner).status()).isEqualTo(200);
        assertThat(followUps.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT user_id, url FROM notification_jobs WHERE type = 'BOOKING_RATE_VISIT'"))
                .containsEntry("user_id", account).containsEntry("url", "/bookings/" + id(visit) + "?rate=1");
        assertThat(followUps.runOnce()).as("once").isZero();
        // Only that account sees and rates it
        assertThat(get("/bookings/" + id(visit), account).status()).isEqualTo(200);
        UUID someone = person("Someone");
        assertThat(get("/bookings/" + id(visit), someone).status()).isEqualTo(404);
        assertThat(post("/bookings/" + id(visit) + "/rating", Map.of("stars", 5), someone).status()).isEqualTo(404);
        assertThat(post("/bookings/" + id(visit) + "/cancel", Map.of(), account).status()).isEqualTo(404);
        Reply rated = post("/bookings/" + id(visit) + "/rating", Map.of("stars", 4), account);
        assertThat(rated.status()).as(rated.text()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT customer_id FROM salon_ratings WHERE appointment_id = ?", UUID.class,
                id(visit))).isEqualTo(account);
        // Within 30 days of a rating of this salon: the next walk-in isn't asked
        Reply again = walkIn(Map.of("phone", PHONE));
        CLOCK.advance(Duration.ofMinutes(5));
        post("/salon/appointments/" + id(again) + "/finish", Map.of(), owner);
        assertThat(followUps.runOnce()).isZero();
    }

    @Test
    void theRaterMayNameTheWalkInVisitToSupportAndIsNotOfferedARatingOnceHeWorksThere() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(10))),
                account);
        Reply visit = walkIn(Map.of("phone", PHONE));
        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));
        post("/salon/appointments/" + id(visit) + "/finish", Map.of(), owner);
        assertThat(followUps.runOnce()).isEqualTo(1);
        Reply seen = get("/bookings/" + id(visit), account);
        assertThat(map(seen.body()).get("rateUntil")).as(seen.text()).isNotNull();
        assertThat(map(seen.body()).get("bookingNo")).as("a walk-in has no booking number").isNull();
        // Also in that account's own past list, read-only, and in nobody else's (Ananya's FC7)
        Reply past = get("/me/bookings?when=past", account);
        assertThat(past.status()).as(past.text()).isEqualTo(200);
        assertThat(past.text()).contains(id(visit).toString());
        Object item = ((List<?>) (past.body() instanceof List<?> l ? l : map(past.body()).get("items"))).stream()
                .filter(i -> id(visit).toString().equals(map(i).get("id"))).findFirst().orElseThrow();
        assertThat(map(item)).containsEntry("bookingNo", null).containsEntry("canChange", false);
        assertThat(get("/me/bookings?when=past", person("Other")).text()).doesNotContain(id(visit).toString());
        // The support chat may name it, for the rater only
        Map<String, Object> m = new HashMap<>(Map.of("app", "CUSTOMER", "clientMessageId", UUID.randomUUID().toString(),
                "message", "The haircut was uneven", "topic", "SALON_PROBLEM", "bookingId", id(visit).toString()));
        Reply sent = post("/helpdesk/chat/messages", m, account);
        assertThat(sent.status()).as(sent.text()).isEqualTo(201);
        Map<String, Object> shown = map(map(map(sent.body()).get("message")).get("visit"));
        assertThat(shown).containsEntry("bookingId", id(visit).toString()).containsEntry("salonName", "Sharma Hair")
                .containsEntry("status", "COMPLETED");
        assertThat(shown.get("bookingNo")).isNull();
        UUID someone = person("Someone");
        m.put("clientMessageId", UUID.randomUUID().toString());
        Reply refused = post("/helpdesk/chat/messages", m, someone);
        assertThat(refused.status()).as(refused.text()).isEqualTo(404);
        assertThat(refused.code()).isEqualTo("BOOKING_NOT_FOUND");
        // He joins the salon as a helper: the visit is no longer offered for rating, as the rating is refused
        TestData.member(jdbc, salon, account, "HELPER");
        Reply now = get("/bookings/" + id(visit), account);
        assertThat(map(now.body()).get("rateUntil")).as(now.text()).isNull();
        Reply rated = post("/bookings/" + id(visit) + "/rating", Map.of("stars", 5), account);
        assertThat(rated.status()).isEqualTo(409);
        assertThat(rated.code()).isEqualTo("OWN_SALON");
    }

    @Test
    void oneFriendlyAccountGetsOneRequestAtATimeAndOneRatingOfASalonIn30Days() {
        UUID account = UUID.randomUUID();
        TestData.user(jdbc, account, PHONE);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(10))),
                account);
        Reply first = walkIn(Map.of("phone", PHONE));
        CLOCK.advance(Duration.ofMinutes(5));
        post("/salon/appointments/" + id(first) + "/finish", Map.of(), owner);
        // The same number again the same day, before the first was rated: no second request
        Reply second = walkIn(Map.of("phone", PHONE));
        CLOCK.advance(Duration.ofMinutes(5));
        post("/salon/appointments/" + id(second) + "/finish", Map.of(), owner);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM walk_in_follow_ups WHERE prompt_to = ?", Integer.class,
                account)).isEqualTo(1);
        // Even if two were asked (two servers finishing at once), the second rating within 30 days is refused
        jdbc.update("UPDATE walk_in_follow_ups SET prompt_to = ? WHERE appointment_id = ?", account, id(second));
        assertThat(map(get("/bookings/" + id(second), account).body()).get("rateUntil")).as("offered before").isNotNull();
        assertThat(post("/bookings/" + id(first) + "/rating", Map.of("stars", 5), account).status()).isEqualTo(200);
        assertThat(post("/bookings/" + id(first) + "/rating", Map.of("stars", 4), account).status())
                .as("changing the same rating is fine").isEqualTo(200);
        // The second visit's page no longer offers the form, as its rating would be refused; the first still does
        Reply page = get("/bookings/" + id(second), account);
        assertThat(map(page.body()).get("rateUntil")).as(page.text()).isNull();
        assertThat(map(get("/bookings/" + id(first), account).body()).get("rateUntil")).isNotNull();
        Reply again = post("/bookings/" + id(second) + "/rating", Map.of("stars", 5), account);
        assertThat(again.status()).as(again.text()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("RATED_RECENTLY");
        assertThat(count("salon_ratings")).isEqualTo(1);
    }

    @Test
    void noRatingRequestForAnAccountMadeAfterTheWalkInOrOneThatWorksThere() {
        UUID late = UUID.randomUUID();
        Reply visit = walkIn(Map.of("phone", PHONE));
        TestData.user(jdbc, late, PHONE);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(CLOCK.instant().plusSeconds(60)), late);
        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));
        post("/salon/appointments/" + id(visit) + "/finish", Map.of(), owner);
        assertThat(followUps.runOnce()).as("made after the walk-in was added").isZero();
        // A helper of the salon walking in as a customer
        UUID helper = person("Helper");
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofDays(5))), helper);
        TestData.member(jdbc, salon, helper, "HELPER");
        String helperPhone = jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, helper);
        Reply theirs = walkIn(Map.of("phone", helperPhone));
        CLOCK.advance(Duration.ofMinutes(5));
        post("/salon/appointments/" + id(theirs) + "/finish", Map.of(), owner);
        assertThat(followUps.runOnce()).isZero();
        assertThat(count("notification_jobs WHERE type = 'BOOKING_RATE_VISIT'")).isZero();
    }

    /** A completed walk-in of this number at this salon 20 days ago, its come-back due now. */
    private void dueComeBackNow(String phone) {
        pastWalkIn(phone, CLOCK.instant().minus(Duration.ofDays(20)));
        UUID visit = jdbc.queryForObject("SELECT appointment_id FROM walk_in_contacts WHERE phone = ? "
                + "ORDER BY created_at DESC LIMIT 1", UUID.class, phone);
        jdbc.update("INSERT INTO walk_in_follow_ups (appointment_id, shop_id, phone, completed_at, remind_at) "
                + "VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", visit, salon, phone,
                Timestamp.from(CLOCK.instant().minus(Duration.ofDays(20))), Timestamp.from(CLOCK.instant()));
    }

    /** Another live Grow salon, open 08:00 to 22:00 every day. */
    private UUID otherSalon(String name) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, person(name + " Owner"));
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = ? WHERE id = ?", name, id);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", id);
        UUID barber = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Barber', true, 0, now(), now())", barber, id);
        staffOf.put(id, barber);
        for (int d = 1; d <= 7; d++) {
            jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) "
                    + "VALUES (?, ?, ?, 480, 1320, now())", UUID.randomUUID(), id, d);
        }
        return id;
    }

    /** A message of this salon waiting to go to {@code phone} at {@code sendAt}, queued then. */
    private void waitingAt(UUID shop, String phone, String kind, List<String> params, Instant sendAt) {
        jdbc.update("INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at, status, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'en', ?::text[], ?, 'WAITING', ?, ?)",
                UUID.randomUUID(), shop, phone, kind, "COME_BACK".equals(kind) ? UUID.randomUUID() : null,
                "{" + String.join(",", params.stream().map(v -> "\"" + v + "\"").toList()) + "}",
                Timestamp.from(sendAt), Timestamp.from(sendAt), Timestamp.from(sendAt));
    }

    /** The salons whose in-app messages went, in the order they went. */
    private List<UUID> inAppFrom() {
        return jdbc.queryForList("SELECT shop_id FROM whatsapp_messages WHERE status = 'IN_APP' ORDER BY updated_at, id",
                UUID.class);
    }

    /** A completed online booking of this account at this salon. */
    private void completedBooking(UUID shop, UUID customer, Instant at) {
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'COMPLETED', ?, ?, ?)",
                UUID.randomUUID(), shop, staffOf.getOrDefault(shop, ravi), customer,
                String.format("TB%06d", BOOKINGS.incrementAndGet()),
                Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), customer, Timestamp.from(at),
                Timestamp.from(at));
    }

    /** An app customer with this birthday who completed a visit here 40 days ago; returns their account. */
    private UUID appCustomerWithBirthday(String name, int month, int day) {
        UUID customer = person(name);
        put("/me/birthday", Map.of("month", month, "day", day), customer);
        completedBooking(customer, CLOCK.instant().minus(Duration.ofDays(40)));
        lastCustomer = customer;
        return customer;
    }

    /** The last app customer's visit again, 40 days before the clock (a wish needs one in the last 12 months). */
    private void refreshVisit() {
        completedBooking(lastCustomer, CLOCK.instant().minus(Duration.ofDays(40)));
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
        Reply r = post("/salon/walk-ins/number", Map.of("phone", phone, "waWords", WORDS), owner);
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

    private Reply adminGet(String path, UUID who) {
        return send(HttpMethod.GET, path, null, token(who, true), null);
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
