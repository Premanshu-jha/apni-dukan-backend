package in.apnidukan.helpdesk;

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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Priority support (Pro, api.md §6) end to end: tickets from someone of a Pro salon are tagged Pro when made and the
 * admin lists filter by it; the owner's "Call me back" (one waiting at a time, call hours from 10 AM to 7 PM India
 * time, no hour promised), and support marking it called.
 *
 * "Now" is Thursday 17 Dec 2026, 12:00 in India. Sharma Hair is on Pro (a salon_plans row), Verma Cuts on Grow.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, PrioritySupportIntegrationTest.Clocked.class})
class PrioritySupportIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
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
        registry.add("app.helpdesk.new-per-hour", () -> 20);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;

    RestClient http;
    UUID boss;
    UUID owner;
    UUID helper;
    UUID growOwner;
    UUID customer;
    UUID pro;
    UUID grow;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory()).baseUrl(base())
                .build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        boss = person("9000000001", "Prem");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        owner = person("9848012345", "Sharma");
        helper = person("9000000004", "Helper");
        growOwner = person("9000000005", "Verma");
        customer = person("9000000006", "Asha");
        pro = UUID.randomUUID();
        TestData.salon(jdbc, pro, owner);
        TestData.member(jdbc, pro, helper, "HELPER");
        grow = UUID.randomUUID();
        TestData.salon(jdbc, grow, growOwner);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id IN (?, ?)", pro, grow);
        plan(pro, "PRO");
        plan(grow, "GROW");
    }

    @Test
    void ticketsFromAProSalonAreTaggedProWhenMadeAndTheAdminListFiltersThem() {
        String fromOwner = ask(owner, "The walk-in screen shows the wrong price");
        String fromHelper = ask(helper, "I can't see today's bookings at all");
        String fromGrow = ask(growOwner, "How do I add a new barber to my salon");
        String fromCustomer = ask(customer, "My booking didn't show up in the app", "CUSTOMER");
        List<?> all = list(get("/admin/tickets", boss));
        assertThat(all).hasSize(4);
        assertThat(proOf(all, fromOwner)).isTrue();
        assertThat(proOf(all, fromHelper)).isTrue();
        assertThat(proOf(all, fromGrow)).isFalse();
        assertThat(proOf(all, fromCustomer)).isFalse();
        List<?> proOnly = list(get("/admin/tickets?pro=true", boss));
        List<Object> proIds = proOnly.stream().map(t -> (Object) ((Map<?, ?>) t).get("id")).toList();
        assertThat(proIds).containsExactlyInAnyOrder(fromOwner, fromHelper);
        // Tagged when made: the salon dropping to Grow later doesn't untag it, and a new ticket isn't tagged
        plan(pro, "GROW");
        String after = ask(owner, "One more question about my salon");
        List<?> again = list(get("/admin/tickets", boss));
        assertThat(proOf(again, fromOwner)).isTrue();
        assertThat(proOf(again, after)).isFalse();
    }

    @Test
    void theOwnerAsksOnceSupportCallsAndTheyMayAskAgain() {
        CLOCK.set(india("2026-12-17T18:59"));
        Reply asked = post("/help/callback", Map.of(), owner);
        assertThat(asked.status()).as(asked.text()).isEqualTo(201);
        assertThat(map(asked.body())).containsEntry("phone", "98480 12345").containsEntry("inCallHours", true)
                .containsEntry("askedAt", india("2026-12-17T18:59").toString());
        // A second tap while it waits: the waiting one, nothing new
        CLOCK.set(india("2026-12-17T19:01"));
        Reply twice = post("/help/callback", Map.of(), owner);
        assertThat(twice.status()).isEqualTo(409);
        assertThat(twice.code()).isEqualTo("CALLBACK_WAITING");
        assertThat(map(map(twice.body()).get("details"))).containsEntry("phone", "98480 12345")
                .containsEntry("inCallHours", true);
        assertThat(count("tickets WHERE callback_at IS NOT NULL")).isEqualTo(1);
        assertThat(map(get("/help/callback", owner).body())).containsEntry("inCallHours", true);
        // Support sees it, Pro and a call-back, with the number to call in its message
        Map<?, ?> t = (Map<?, ?>) list(get("/admin/tickets?pro=true", boss)).get(0);
        assertThat(t.get("subject")).isEqualTo("Call me back");
        assertThat(t.get("callbackAt")).isNotNull();
        assertThat(t.get("callbackDoneAt")).isNull();
        Reply detail = get("/admin/tickets/" + t.get("id"), boss);
        assertThat(detail.text()).contains("Please call me back on 98480 12345.");
        Reply called = post("/admin/tickets/" + t.get("id") + "/called", null, boss);
        assertThat(called.status()).as(called.text()).isEqualTo(200);
        assertThat(post("/admin/tickets/" + t.get("id") + "/called", null, boss).code()).isEqualTo("WRONG_STATUS");
        Reply none = get("/help/callback", owner);
        assertThat(none.status()).isEqualTo(200);
        assertThat(none.text()).isEqualTo("null");
        assertThat(none.contentType()).startsWith("application/json");
        // Asked again at 7:01 PM: "we call you after 10 AM"
        Reply later = post("/help/callback", Map.of(), owner);
        assertThat(later.status()).as(later.text()).isEqualTo(201);
        assertThat(map(later.body())).containsEntry("inCallHours", false);
    }

    @Test
    void callHoursAreTenToSevenIndiaTime() {
        String[][] times = {{"2026-12-17T02:00", "false"}, {"2026-12-17T09:59", "false"}, {"2026-12-17T10:00", "true"},
            {"2026-12-17T18:59", "true"}, {"2026-12-17T19:00", "false"}, {"2026-12-17T23:59", "false"},
            {"2026-12-18T00:00", "false"}};
        for (String[] t : times) {
            jdbc.update("UPDATE tickets SET callback_done_at = callback_at WHERE callback_done_at IS NULL");
            CLOCK.set(india(t[0]));
            Reply r = post("/help/callback", Map.of(), owner);
            assertThat(r.status()).as(t[0] + ": " + r.text()).isEqualTo(201);
            assertThat(map(r.body())).as(t[0]).containsEntry("inCallHours", Boolean.parseBoolean(t[1]));
        }
    }

    @Test
    void onlyTheOwnerOfAProSalonMayAskAndTwoTapsAtOnceMakeOne() throws Exception {
        assertThat(post("/help/callback", Map.of(), helper).code()).isEqualTo("OWNER_ONLY");
        assertThat(post("/help/callback", Map.of(), growOwner).code()).isEqualTo("PLAN_FEATURE");
        assertThat(post("/help/callback", Map.of(), customer).code()).isEqualTo("PLAN_FEATURE");
        assertThat(post("/help/callback", Map.of("phone", "9999999999"), owner).code()).isEqualTo("UNKNOWN_FIELD");
        // The Grow salon upgraded mid-month: from then on
        plan(grow, "PRO");
        assertThat(post("/help/callback", Map.of(), growOwner).status()).isEqualTo(201);
        // Two taps at once
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            List<Future<Reply>> taps = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                taps.add(two.submit(() -> post("/help/callback", Map.of(), owner)));
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Reply> f : taps) {
                statuses.add(f.get().status());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            two.shutdownNow();
        }
        assertThat(count("tickets WHERE callback_at IS NOT NULL AND requester_id = '" + owner + "'")).isEqualTo(1);
    }

    @Test
    void aCallBackIsDueTheNextCallHoursMorningAndResolvingItCountsAsCalled() {
        CLOCK.set(india("2026-12-17T14:00"));
        assertThat(post("/help/callback", Map.of(), owner).status()).isEqualTo(201);
        Map<?, ?> waiting = (Map<?, ?>) list(get("/admin/tickets?view=DUE_SOON", boss)).get(0);
        assertThat(waiting.get("dueBy")).isEqualTo(india("2026-12-18T10:00").toString());
        assertThat(list(get("/admin/tickets?view=OVERDUE", boss))).isEmpty();
        assertThat(map(get("/admin/tickets/counts", boss).body())).containsEntry("dueSoon", 1).containsEntry("overdue", 0);
        // 10:01 the next morning: overdue
        CLOCK.set(india("2026-12-18T10:01"));
        assertThat(list(get("/admin/tickets?view=OVERDUE", boss))).hasSize(1);
        assertThat(list(get("/admin/tickets?view=DUE_SOON", boss))).isEmpty();
        assertThat(map(get("/admin/tickets/counts", boss).body())).containsEntry("dueSoon", 0).containsEntry("overdue", 1);
        // Closed without "Called": it counts as called, so the owner may ask again
        Reply detail = get("/admin/tickets/" + waiting.get("id"), boss);
        Reply closed = post("/admin/tickets/" + waiting.get("id") + "/close",
                Map.of("seenSeq", map(detail.body()).get("lastIncomingSeq")), boss);
        assertThat(closed.status()).as(closed.text()).isEqualTo(200);
        assertThat(count("tickets WHERE callback_done_at IS NOT NULL")).isEqualTo(1);
        assertThat(get("/help/callback", owner).text()).isEqualTo("null");
        assertThat(list(get("/admin/tickets?view=OVERDUE", boss))).isEmpty();
        // Asked before 10 AM: due at 10 the same day
        CLOCK.set(india("2026-12-19T09:30"));
        Reply early = post("/help/callback", Map.of(), owner);
        assertThat(early.status()).as(early.text()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT callback_due_at FROM tickets WHERE callback_done_at IS NULL",
                java.sql.Timestamp.class).toInstant()).isEqualTo(india("2026-12-19T10:00"));
    }

    @Test
    void proTicketsComeFirstOnEveryPageAndTheCursorCarriesPro() {
        // One Pro ticket, older than 51 others: by activity alone it was on page 2
        String fromPro = ask(owner, "The walk-in screen shows the wrong price");
        jdbc.update("UPDATE tickets SET last_message_at = ? WHERE id = ?::uuid",
                java.sql.Timestamp.from(NOW.minus(java.time.Duration.ofDays(3))), fromPro);
        List<String> others = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            UUID someone = person("93" + String.format("%08d", i), "Customer " + i);
            others.add(ask(someone, "My booking number " + i + " didn't show up in the app", "CUSTOMER"));
        }
        List<?> first = list(get("/admin/tickets", boss));
        assertThat(first).hasSize(50);
        assertThat(((Map<?, ?>) first.get(0)).get("id")).isEqualTo(fromPro);
        assertThat(((Map<?, ?>) first.get(0)).get("pro")).isEqualTo(true);
        // The next page after the last item, with its pro sent or read from the ticket: the rest, nothing twice
        Map<?, ?> last = (Map<?, ?>) first.get(49);
        for (String cursor : new String[] {"&beforePro=" + last.get("pro"), ""}) {
            List<?> second = list(get("/admin/tickets?before=" + last.get("lastMessageAt") + "&beforeId="
                    + last.get("id") + cursor, boss));
            List<Object> ids = new ArrayList<>();
            first.forEach(t -> ids.add(((Map<?, ?>) t).get("id")));
            second.forEach(t -> ids.add(((Map<?, ?>) t).get("id")));
            assertThat(second).as(cursor).hasSize(2);
            assertThat(ids).as(cursor).doesNotHaveDuplicates().hasSize(52).contains(fromPro)
                    .containsAll(new ArrayList<Object>(others));
        }
        // A cursor inside the Pro group: the Pro ones after it, then every other ticket
        Map<?, ?> proLast = (Map<?, ?>) first.get(0);
        List<?> afterPro = list(get("/admin/tickets?before=" + proLast.get("lastMessageAt") + "&beforeId="
                + proLast.get("id") + "&beforePro=true", boss));
        assertThat(afterPro).hasSize(50).noneMatch(t -> fromPro.equals(((Map<?, ?>) t).get("id")));
    }

    @Test
    void callBacksWaitingAreListedOldestDueFirstWithTheSalonAndTheNumberForSupportOnly() {
        // Sharma asked at 8 PM (due 10 AM the next day), Verma's salon (on Pro now) at 9 AM the next day (due 10 AM)
        CLOCK.set(india("2026-12-17T20:00"));
        assertThat(post("/help/callback", Map.of(), owner).status()).isEqualTo(201);
        plan(grow, "PRO");
        CLOCK.set(india("2026-12-18T09:00"));
        assertThat(post("/help/callback", Map.of(), growOwner).status()).isEqualTo(201);
        // Both are due 10:00 on the 18th; Verma's moved a minute later so the order is plain
        jdbc.update("UPDATE tickets SET callback_due_at = callback_due_at + interval '1 minute' WHERE requester_id = ?",
                growOwner);
        CLOCK.set(india("2026-12-18T10:00:30"));
        Reply r = get("/admin/tickets/callbacks", boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        List<?> waiting = list(r);
        assertThat(waiting).hasSize(2);
        // The counts and each ticket's own due time, so the admin keeps no copy of the rule
        assertThat(map(get("/admin/tickets/counts", boss).body())).containsEntry("callbacksWaiting", 2)
                .containsEntry("callbacksOverdue", 1);
        Map<String, String> dueById = new java.util.HashMap<>();
        for (Object item : list(get("/admin/tickets?pro=true", boss))) {
            Map<?, ?> m = (Map<?, ?>) item;
            if (m.get("callbackAt") != null) {
                dueById.put((String) m.get("requester"), (String) m.get("callbackDueAt"));
            }
        }
        assertThat(dueById).containsEntry("Sharma", india("2026-12-18T10:00").toString());
        // An older call-back without a stored due time: due at once (its callbackDueAt is when asked)
        java.sql.Timestamp vermaDue = jdbc.queryForObject("SELECT callback_due_at FROM tickets WHERE requester_id = ? "
                + "AND callback_done_at IS NULL", java.sql.Timestamp.class, growOwner);
        jdbc.update("UPDATE tickets SET callback_due_at = NULL WHERE requester_id = ?", growOwner);
        assertThat(map(get("/admin/tickets/counts", boss).body())).containsEntry("callbacksWaiting", 2)
                .containsEntry("callbacksOverdue", 2);
        for (Object item : list(get("/admin/tickets?pro=true", boss))) {
            Map<?, ?> m = (Map<?, ?>) item;
            if (m.get("callbackAt") != null) {
                assertThat(m.get("callbackDueAt")).as(String.valueOf(m.get("requester")))
                        .isEqualTo(m.get("requester").equals("Sharma") ? india("2026-12-18T10:00").toString()
                                : m.get("callbackAt"));
            }
        }
        jdbc.update("UPDATE tickets SET callback_due_at = ? WHERE requester_id = ?", vermaDue, growOwner);
        Map<Object, Object> first = new java.util.HashMap<>((Map<?, ?>) waiting.get(0));
        assertThat(first).containsEntry("salonName", nameOf(pro)).containsEntry("shopId", pro.toString())
                .containsEntry("phone", "98480 12345").containsEntry("requester", "Sharma")
                .containsEntry("askedAt", india("2026-12-17T20:00").toString())
                .containsEntry("dueAt", india("2026-12-18T10:00").toString()).containsEntry("overdue", true)
                .containsKeys("ticketId", "number", "status", "assigneeId", "assigneeName");
        assertThat((String) first.get("number")).startsWith("CLZ-");
        Map<Object, Object> second = new java.util.HashMap<>((Map<?, ?>) waiting.get(1));
        assertThat(second).containsEntry("salonName", nameOf(grow)).containsEntry("requester", "Verma")
                .containsEntry("overdue", false);
        // L7: the next page after the first item (its dueAt and ticketId): only Verma's; one of the two alone: 400
        List<?> next = list(get("/admin/tickets/callbacks?afterDue=" + first.get("dueAt") + "&afterId="
                + first.get("ticketId"), boss));
        assertThat(next).hasSize(1);
        assertThat(((Map<?, ?>) next.get(0)).get("requester")).isEqualTo("Verma");
        assertThat(list(get("/admin/tickets/callbacks?afterDue=" + second.get("dueAt") + "&afterId="
                + second.get("ticketId"), boss))).isEmpty();
        assertThat(get("/admin/tickets/callbacks?afterDue=" + first.get("dueAt"), boss).status()).isEqualTo(400);
        // Deepak's 6: rang twice, nobody answered: counted and shown, still waiting
        assertThat(first).containsEntry("attempts", 0).containsEntry("lastAttemptAt", null);
        CLOCK.set(india("2026-12-18T10:05"));
        assertThat(post("/admin/tickets/" + first.get("ticketId") + "/no-answer", null, boss).status()).isEqualTo(200);
        // Sneha: the same try tapped twice within 60 seconds counts once (the ticket answered unchanged)
        CLOCK.set(india("2026-12-18T10:05:40"));
        assertThat(post("/admin/tickets/" + first.get("ticketId") + "/no-answer", null, boss).status()).isEqualTo(200);
        assertThat(new java.util.HashMap<Object, Object>((Map<?, ?>) list(get("/admin/tickets/callbacks", boss)).get(0)))
                .containsEntry("attempts", 1).containsEntry("lastAttemptAt", india("2026-12-18T10:05").toString());
        assertThat(count("ticket_events WHERE event = 'CALLBACK_NO_ANSWER'")).isEqualTo(1);
        CLOCK.set(india("2026-12-18T11:30"));
        assertThat(post("/admin/tickets/" + first.get("ticketId") + "/no-answer", null, boss).status()).isEqualTo(200);
        Map<Object, Object> tried = new java.util.HashMap<>((Map<?, ?>) list(get("/admin/tickets/callbacks", boss))
                .get(0));
        assertThat(tried).containsEntry("ticketId", first.get("ticketId")).containsEntry("attempts", 2)
                .containsEntry("lastAttemptAt", india("2026-12-18T11:30").toString());
        assertThat(list(get("/admin/tickets/callbacks", boss))).hasSize(2);
        assertThat(get("/help/callback", owner).text()).as("the owner's call-back still waits").isNotEqualTo("null");
        // Called: off the list
        assertThat(post("/admin/tickets/" + first.get("ticketId") + "/called", null, boss).status()).isEqualTo(200);
        assertThat(post("/admin/tickets/" + first.get("ticketId") + "/no-answer", null, boss).code())
                .isEqualTo("WRONG_STATUS");
        assertThat(list(get("/admin/tickets/callbacks", boss))).hasSize(1);
        // Not support: the owner gets no page
        assertThat(get("/admin/tickets/callbacks", owner).status()).isIn(403, 404);
    }

    private String nameOf(UUID shop) {
        return jdbc.queryForObject("SELECT name FROM shops WHERE id = ?", String.class, shop);
    }

    @Test
    void supportSeesThePlanAndPaymentsOfTheSalonBehindATicketTheyHoldAndNothingMore() {
        // Deepak's 1: the owner's ticket; the salon is on AutoPay (Razorpay), paid until 10 Jan, its last charge paid
        jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, paid_until, bookable_until, plan, "
                        + "paid_plan, razorpay_subscription_id, razorpay_status, subscription_made_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'PRO', 'PRO', 'sub_SUPPORT1', 'ACTIVE', ?, ?, ?)", pro,
                java.sql.Timestamp.from(NOW.minus(java.time.Duration.ofDays(40))),
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(24))),
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(27))),
                java.sql.Timestamp.from(NOW.minus(java.time.Duration.ofDays(40))), java.sql.Timestamp.from(NOW),
                java.sql.Timestamp.from(NOW));
        jdbc.update("INSERT INTO subscription_payments (id, shop_id, source, kind, external_id, amount_paise, paid_at, "
                + "period_end, test, imported, plan, created_at) VALUES (?, ?, 'WEBSITE', 'CHARGE', 'pay_SUP1', 199900, ?, ?, "
                + "false, false, 'PRO', ?)", UUID.randomUUID(), pro, java.sql.Timestamp.from(NOW.minus(java.time.Duration.ofDays(6))),
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(24))), java.sql.Timestamp.from(NOW));
        jdbc.update("INSERT INTO razorpay_payment_methods (subscription_id, method, seen_at) VALUES ('sub_SUPPORT1', "
                + "'upi', ?)", java.sql.Timestamp.from(NOW));
        String ticket = ask(owner, "Is my AutoPay still on for this month");
        Reply r = get("/admin/tickets/" + ticket + "/shop-plan", boss);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        Map<String, Object> plan = map(r.body());
        assertThat(plan).containsOnlyKeys("shopName", "role", "plan", "pricePerMonth", "state", "trialEndsAt",
                "paidUntil", "autoPay", "paysWith", "autoPayMethod", "planChangeWaiting", "lastPayment",
                "autoPayFailed", "failedWith")
                .containsEntry("autoPayFailed", false).containsEntry("failedWith", null)
                // Deepak: how it is paid (what Razorpay's webhooks reported), and no plan change waiting
                .containsEntry("autoPayMethod", "UPI").containsEntry("planChangeWaiting", null)
                .containsEntry("role", "OWNER").containsEntry("plan", "PRO").containsEntry("pricePerMonth", 1999)
                .containsEntry("autoPay", "ON").containsEntry("paysWith", "RAZORPAY")
                .containsEntry("paidUntil", NOW.plus(java.time.Duration.ofDays(24)).toString());
        assertThat(map(plan.get("lastPayment"))).containsOnlyKeys("paidAt", "status", "test")
                .containsEntry("status", "PAID").containsEntry("test", false)
                .containsEntry("paidAt", NOW.minus(java.time.Duration.ofDays(6)).toString());
        assertThat(r.text()).doesNotContain("pay_SUP1").doesNotContain("sub_SUPPORT1").doesNotContain("199900")
                .doesNotContain(pro.toString());
        // A support person: only on a ticket they hold
        UUID support = person("9000000020", "Sunita");
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", support);
        jdbc.update("UPDATE tickets SET assignee_id = NULL WHERE id = ?::uuid", ticket);
        assertThat(get("/admin/tickets/" + ticket + "/shop-plan", support).status()).isEqualTo(404);
        jdbc.update("UPDATE tickets SET assignee_id = ? WHERE id = ?::uuid", support, ticket);
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", support).body())).containsEntry("plan", "PRO");
        // Not on the team: no page; a customer's ticket: no salon
        assertThat(get("/admin/tickets/" + ticket + "/shop-plan", owner).status()).isIn(403, 404);
        String fromCustomer = ask(customer, "My booking didn't show up in the app", "CUSTOMER");
        assertThat(get("/admin/tickets/" + fromCustomer + "/shop-plan", boss).code()).isEqualTo("SALON_NOT_FOUND");
        // AutoPay stop asked, not yet confirmed: STOP_PENDING
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at) VALUES ('sub_SUPPORT1', ?, ?)",
                pro, java.sql.Timestamp.from(NOW));
        // B3: a stop asked while Razorpay still charges the subscription in use: ON (it still renews until confirmed)
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("autoPay", "ON")
                .containsEntry("paysWith", "RAZORPAY");
        // Stopped: the salon's subscription forgotten, its cancel not confirmed: STOP_PENDING, naming Razorpay
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = NULL, razorpay_status = NULL WHERE "
                + "shop_id = ?", pro);
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("autoPay",
                "STOP_PENDING").containsEntry("paysWith", "RAZORPAY");
        // Google Play renewing instead: ON with Google Play, though the Razorpay stop still waits
        jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = 'play-sup-1', play_auto_renewing = true, "
                + "play_expires_at = ? WHERE shop_id = ?", java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(20))),
                pro);
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("autoPay", "ON")
                .containsEntry("paysWith", "GOOGLE_PLAY").containsEntry("autoPayMethod", "GOOGLE_PLAY");

        // Neha's 1c: in the free trial (Pro, nothing charged at Pro's price) support never sees ₹1,999: without AutoPay
        // 0 (the free trial, state TRIAL), with AutoPay set up the price its AutoPay will charge (Grow's ₹999)
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, paid_until = NULL, paid_plan = NULL, plan = NULL, "
                + "bookable_until = ?, razorpay_subscription_id = NULL, razorpay_status = NULL, "
                + "play_purchase_token = NULL, play_auto_renewing = false, play_expires_at = NULL WHERE shop_id = ?",
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(10))),
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(13))), pro);
        jdbc.update("DELETE FROM razorpay_cancellations WHERE subscription_id = 'sub_SUPPORT1'");
        jdbc.update("DELETE FROM play_dropped_purchases");
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("plan", "PRO")
                .containsEntry("state", "TRIAL").containsEntry("autoPay", "OFF").containsEntry("pricePerMonth", 0);
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = 'sub_SUPPORT2', razorpay_status = "
                + "'AUTHENTICATED', plan = 'GROW', subscription_made_at = ? WHERE shop_id = ?",
                java.sql.Timestamp.from(NOW), pro);
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("plan", "PRO")
                .containsEntry("autoPay", "ON").containsEntry("pricePerMonth", 999);

        // Google Play retrying a failed renewal (its grace period): not running, so OFF, but support sees it failed
        // (autoPayFailed, as the owner's screen) rather than an AutoPay simply off
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, paid_until = ?, bookable_until = ?, "
                + "razorpay_subscription_id = NULL, razorpay_status = NULL, play_purchase_token = 'play-sup-2', "
                + "play_auto_renewing = true, play_expires_at = ?, play_state = 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD', "
                + "play_plan = 'PRO', paid_plan = 'PRO' WHERE shop_id = ?",
                java.sql.Timestamp.from(NOW.minus(java.time.Duration.ofDays(40))),
                java.sql.Timestamp.from(NOW.minus(java.time.Duration.ofHours(1))),
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(3))),
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(6))), pro);
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("autoPay", "OFF")
                .containsEntry("paysWith", null).containsEntry("autoPayFailed", true).containsEntry("state", "GRACE")
                .containsEntry("failedWith", "GOOGLE_PLAY");

        // failedWith names a failed Razorpay charge by its method (UPI here, as Razorpay's webhooks reported it)
        jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = NULL, play_state = NULL, "
                + "play_auto_renewing = false, razorpay_subscription_id = 'sub_SUPPORT1', razorpay_status = 'PENDING' "
                + "WHERE shop_id = ?", pro);
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body())).containsEntry("autoPayFailed", true)
                .containsEntry("failedWith", "RAZORPAY_UPI");
        jdbc.update("UPDATE razorpay_payment_methods SET method = 'card' WHERE subscription_id = 'sub_SUPPORT1'");
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body()))
                .containsEntry("failedWith", "RAZORPAY_CARD");
        jdbc.update("UPDATE razorpay_payment_methods SET method = 'emandate' WHERE subscription_id = 'sub_SUPPORT1'");
        assertThat(map(get("/admin/tickets/" + ticket + "/shop-plan", boss).body()))
                .containsEntry("failedWith", "RAZORPAY_NETBANKING");
    }

    // ---------- helpers ----------

    private String ask(UUID who, String message) {
        return ask(who, message, "PARTNER");
    }

    private String ask(UUID who, String message, String app) {
        Reply r = post("/helpdesk/tickets", Map.of("app", app, "message", message), who);
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return (String) map(r.body()).get("id");
    }

    private static boolean proOf(List<?> tickets, String id) {
        return tickets.stream().map(t -> (Map<?, ?>) t).filter(t -> id.equals(t.get("id"))).findFirst()
                .map(t -> Boolean.TRUE.equals(t.get("pro"))).orElseThrow();
    }

    private void plan(UUID shop, String plan) {
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, ?, now()) "
                + "ON CONFLICT (shop_id) DO UPDATE SET plan = EXCLUDED.plan", shop, plan);
    }

    private static Instant india(String localTime) {
        return LocalDateTime.parse(localTime).atZone(INDIA).toInstant();
    }

    private UUID person(String phone, String name) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
        return id;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        Boolean isAdmin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class,
                who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(isAdmin)),
                sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        RestClient.RequestBodySpec spec = http.method(method).uri(java.net.URI.create(base() + path))
                .headers(h -> h.setBearerAuth(token(who)));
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
        Object parsed = text.isBlank() || text.equals("null") ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text, String.valueOf(res.getHeaders().getContentType()));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static List<?> list(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return (List<?>) r.body();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    private record Reply(int status, Object body, String text, String contentType) {

        String code() {
            return body instanceof Map<?, ?> m ? (String) m.get("code") : null;
        }
    }
}
