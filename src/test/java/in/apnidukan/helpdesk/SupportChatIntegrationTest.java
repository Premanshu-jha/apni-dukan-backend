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
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Chat with Clozest support" against real Postgres and Redis: one conversation per person over the tickets (a first
 * message makes one, resolved it opens again within 7 days, later a new one), two messages at the same moment, pages,
 * the visit of "Problem with a salon", voice messages, the hourly limit, and people without an email. Scenario rows:
 * docs/scenarios.md section 34d.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SupportChatIntegrationTest.Fakes.class})
class SupportChatIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-19T06:30:00Z");   // noon in India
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
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired in.apnidukan.helpdesk.service.HelpdeskAccountDeletion deletion;
    @Autowired org.springframework.transaction.support.TransactionOperations transactions;

    RestClient http;
    UUID boss;
    /** Signed in with a phone only: no name, no email. */
    UUID ravi;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1").build();
        TestData.clean(jdbc);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(NOW);
        boss = UUID.randomUUID();
        TestData.user(jdbc, boss, "9000000001");
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Prem Jha' WHERE id = ?", boss);
        ravi = UUID.randomUUID();
        TestData.bareUser(jdbc, ravi, "9000000002");
    }

    // ---------- one conversation ----------

    @Test
    void theFirstMessageStartsARequestWithoutAnEmailOrANameAndOurAnswerShowsInTheChat() {
        assertThat(get("/helpdesk/chat", ravi).body()).isEqualTo(noChat());

        Reply first = write(ravi, "Hi");
        assertThat(first.status()).as(first.text()).isEqualTo(201);
        assertThat(field(first.body(), "outcome")).isEqualTo("STARTED");
        assertThat(field(field(first.body(), "request"), "status")).isEqualTo("OPEN");
        assertThat(field(field(first.body(), "request"), "dueBy")).isEqualTo(NOW.plus(Duration.ofDays(7)).toString());
        assertThat(count("ticket_emails")).isZero();   // nowhere to send one
        assertThat(count("ticket_events WHERE event = 'ACK_IN_APP'")).isEqualTo(1);
        assertThat(count("tickets WHERE not_acknowledged")).isZero();

        CLOCK.advance(Duration.ofMinutes(1));
        Reply second = write(ravi, "My booking is not showing");
        assertThat(field(second.body(), "outcome")).isEqualTo("ADDED");
        assertThat(count("tickets")).isEqualTo(1);

        String ticket = ticket(first);
        answer(ticket, "Found it. Please open the app again.", false);
        List<?> messages = messages(get("/helpdesk/chat", ravi));
        assertThat(messages).extracting(m -> field(m, "body")).containsExactly("Hi", "My booking is not showing",
                "Found it. Please open the app again.");
        assertThat(messages).extracting(m -> field(m, "fromSupport")).containsExactly(false, false, true);
        assertThat(field(messages.get(2), "supportName")).isEqualTo("Prem");
        assertThat(count("notification_jobs WHERE type = 'CUSTOMERHELP_REPLIED'")).isPositive();
    }

    @Test
    void aResolvedRequestOpensAgainWithinSevenDaysAndLaterANewOneStartsInTheSameConversation() {
        String first = ticket(write(ravi, "The price was wrong"));
        answer(first, "Corrected.", true);
        CLOCK.advance(Duration.ofDays(7));   // exactly 7 days: still the same request
        assertThat(field(field(get("/helpdesk/chat", ravi).body(), "request"), "writingReopens")).isEqualTo(true);
        Reply again = write(ravi, "It is wrong again");
        assertThat(field(again.body(), "outcome")).isEqualTo("REOPENED");
        assertThat(ticket(again)).isEqualTo(first);
        assertThat(count("ticket_events WHERE event = 'ACK_IN_APP'")).isEqualTo(2);

        answer(first, "Corrected again.", true);
        CLOCK.advance(Duration.ofDays(7).plusSeconds(1));
        Object request = field(get("/helpdesk/chat", ravi).body(), "request");
        assertThat(field(request, "status")).isEqualTo("RESOLVED");
        assertThat(field(request, "writingReopens")).isEqualTo(false);
        Reply later = write(ravi, "Another question");
        assertThat(field(later.body(), "outcome")).isEqualTo("STARTED");
        assertThat(ticket(later)).isNotEqualTo(first);
        // All of it in one conversation, and on "My requests" of an older app
        assertThat(messages(get("/helpdesk/chat", ravi))).extracting(m -> field(m, "body")).containsExactly(
                "The price was wrong", "Corrected.", "It is wrong again", "Corrected again.", "Another question");
        assertThat((List<?>) get("/helpdesk/tickets", ravi).body()).hasSize(2);
    }

    @Test
    void solvedOpenedAgainAndANewRequestAreLinesBetweenTheMessages() {
        String first = ticket(write(ravi, "The price was wrong"));
        assertThat(events(get("/helpdesk/chat", ravi))).isEmpty();   // the very first request has no line
        CLOCK.advance(Duration.ofMinutes(5));
        answer(first, "Corrected.", true);
        Reply solved = get("/helpdesk/chat", ravi);
        assertThat(events(solved)).containsExactly("SOLVED above null");
        assertThat(field(((List<?>) field(solved.body(), "events")).get(0), "number")).isEqualTo(number(first));

        CLOCK.advance(Duration.ofDays(1));
        Object again = field(field(write(ravi, "Wrong again").body(), "message"), "seq");
        assertThat(events(get("/helpdesk/chat", ravi))).containsExactly("SOLVED above " + again, "REOPENED above " + again);
        CLOCK.advance(Duration.ofMinutes(5));
        answer(first, "Corrected again.", true);
        CLOCK.advance(Duration.ofDays(8));
        Reply later = write(ravi, "Another question");
        Object newest = field(field(later.body(), "message"), "seq");
        Reply all = get("/helpdesk/chat", ravi);
        assertThat(events(all)).containsExactly("SOLVED above " + again, "REOPENED above " + again,
                "SOLVED above " + newest, "NEW_REQUEST above " + newest);
        assertThat(field(((List<?>) field(all.body(), "events")).get(3), "number")).isEqualTo(number(ticket(later)));

        // Reading back, each line is on one page: those above a message come with it, or with the page before
        assertThat(events(get("/helpdesk/chat?before=" + again, ravi))).containsExactly("SOLVED above " + again);
        assertThat(events(get("/helpdesk/chat?before=" + newest, ravi))).containsExactly("SOLVED above " + again,
                "REOPENED above " + again, "SOLVED above " + newest);
        // A screen that stays open is told of a solve though nothing was written
        CLOCK.advance(Duration.ofMinutes(5));
        String second = ticket(later);
        Object detail = get("/admin/tickets/" + second, boss).body();
        assertThat(call(HttpMethod.POST, "/admin/tickets/" + second + "/close", Map.of("seenSeq",
                field(detail, "lastIncomingSeq"), "version", field(detail, "version")), token(boss)).status()).isEqualTo(200);
        assertThat(events(get("/helpdesk/chat?after=" + newest, ravi))).endsWith("SOLVED above null");
        // Nobody else's
        assertThat(events(get("/helpdesk/chat", person("9000000003")))).isEmpty();
    }

    @Test
    void theHomePageIsToldHowManyAnswersAreUnreadOnEveryPhoneUntilTheyAreRead() {
        Object none = get("/helpdesk/chat/state", ravi).body();
        assertThat(field(none, "unread")).isEqualTo(0);
        assertThat(field(none, "lastReply")).isNull();
        assertThat(field(none, "request")).isNull();

        Reply sent = write(ravi, "Hi");
        String ticket = ticket(sent);
        CLOCK.advance(Duration.ofMinutes(1));
        answer(ticket, "Which booking is it?", false);
        answer(ticket, "Please tell us its number.", false);
        Object two = get("/helpdesk/chat/state", ravi).body();
        assertThat(field(two, "unread")).isEqualTo(2);
        assertThat(field(two, "readSeq")).isEqualTo(field(field(sent.body(), "message"), "seq"));
        Object last = field(two, "lastReply");
        assertThat(field(last, "supportName")).isEqualTo("Prem");
        assertThat(field(last, "preview")).isEqualTo("Please tell us its number.");
        assertThat(field(last, "hasFiles")).isEqualTo(false);
        assertThat(field(field(two, "request"), "status")).isEqualTo("WAITING");

        // Read up to the first answer, then past the end: never further than what is there, never back
        List<?> messages = messages(get("/helpdesk/chat", ravi));
        Object first = field(messages.get(1), "seq");
        assertThat(field(read(ravi, first).body(), "unread")).isEqualTo(1);
        assertThat(field(read(ravi, 9_999_999).body(), "unread")).isEqualTo(0);
        assertThat(field(read(ravi, first).body(), "readSeq")).isEqualTo(field(messages.get(2), "seq"));
        answer(ticket, "Are you there?", false);
        assertThat(field(get("/helpdesk/chat/state", ravi).body(), "unread")).isEqualTo(1);   // came after it
        // Writing is having read
        write(ravi, "Yes");
        assertThat(field(get("/helpdesk/chat/state", ravi).body(), "unread")).isEqualTo(0);
        assertThat(call(HttpMethod.PUT, "/helpdesk/chat/read", Map.of(), token(ravi)).status()).isEqualTo(400);
        assertThat(call(HttpMethod.GET, "/helpdesk/chat/state", null, null).status()).isEqualTo(401);

        // Nobody is greeted with "99+ new" for answers from before this was kept: the last 7 days at most
        UUID asha = person("9000000003");
        String hers = ticket(write(asha, "Hello"));
        answer(hers, "Answered long ago", false);
        assertThat(field(get("/helpdesk/chat/state", asha).body(), "unread")).isEqualTo(1);
        CLOCK.advance(Duration.ofDays(8));
        assertThat(field(get("/helpdesk/chat/state", asha).body(), "unread")).isEqualTo(0);
        // Counted to 100, and gone with the account
        for (int i = 0; i < 130; i++) {
            jdbc.update("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, created_at) VALUES "
                    + "(?, ?, 'OUT', ?, 'Answer', ?)", UUID.randomUUID(), UUID.fromString(ticket), boss,
                    Timestamp.from(CLOCK.instant()));
        }
        assertThat(field(get("/helpdesk/chat/state", ravi).body(), "unread")).isEqualTo(100);
        assertThat(count("support_chat_reads")).isEqualTo(1);
        transactions.executeWithoutResult(s -> deletion.accountDeleted(ravi, CLOCK.instant()));
        assertThat(count("support_chat_reads")).isZero();
    }

    private Reply read(UUID who, Object seq) {
        Reply r = call(HttpMethod.PUT, "/helpdesk/chat/read", Map.of("seq", seq), token(who));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return r;
    }

    private String number(String ticket) {
        return "CLZ-" + jdbc.queryForObject("SELECT number FROM tickets WHERE id = ?", Long.class, UUID.fromString(ticket));
    }

    /** "TYPE above seq" of each line. */
    private static List<String> events(Reply chat) {
        assertThat(chat.status()).as(chat.text()).isEqualTo(200);
        return ((List<?>) field(chat.body(), "events")).stream()
                .map(e -> field(e, "type") + " above " + field(e, "beforeSeq")).toList();
    }

    @Test
    void aChatMessageNeverGoesOnACallMeBackRequest() {
        String call = ticket(write(ravi, "Please call me back"));
        jdbc.update("UPDATE tickets SET callback_at = ?, callback_due_at = ?", Timestamp.from(NOW), Timestamp.from(NOW));
        Reply chat = write(ravi, "My booking is not showing");
        assertThat(field(chat.body(), "outcome")).isEqualTo("STARTED");
        assertThat(ticket(chat)).isNotEqualTo(call);
        assertThat(field(write(ravi, "And one more thing").body(), "outcome")).isEqualTo("ADDED");
        assertThat(count("ticket_messages WHERE ticket_id = '" + call + "'")).isEqualTo(1);
    }

    @Test
    void twoPhonesWritingTheFirstMessageAtTheSameMomentStartOneRequest() throws Exception {
        List<Reply> both = atOnce(() -> write(ravi, "From my phone"), () -> write(ravi, "From my other phone"));
        assertThat(both).allMatch(r -> r.status() == 201);
        assertThat(both.stream().map(r -> (String) field(r.body(), "outcome")).sorted().toList())
                .containsExactly("ADDED", "STARTED");
        assertThat(count("tickets")).isEqualTo(1);
        assertThat(count("ticket_messages")).isEqualTo(2);
    }

    @Test
    void theSameMessageSentTwiceIsOneAlsoAtTheSameMoment() throws Exception {
        UUID id = UUID.randomUUID();
        List<Reply> both = atOnce(() -> write(ravi, message("Hello", id)), () -> write(ravi, message("Hello", id)));
        assertThat(both.stream().map(Reply::status).sorted().toList()).containsExactly(200, 201);
        Reply third = write(ravi, message("Other words, the same id", id));
        assertThat(third.status()).isEqualTo(200);
        assertThat(field(third.body(), "outcome")).isEqualTo("REPEATED");
        assertThat(field(field(third.body(), "message"), "body")).isEqualTo("Hello");
        assertThat(count("ticket_messages")).isEqualTo(1);
        // Someone else's message may carry the same id
        UUID asha = person("9000000003");
        assertThat(write(asha, message("Mine", id)).status()).isEqualTo(201);
    }

    @Test
    void aLongConversationComesAPageAtATimeAndOnlyWhatIsNewAfterThat() {
        for (int i = 1; i <= 65; i++) {
            if (i % 50 == 0) {
                CLOCK.advance(Duration.ofHours(2));   // past the hour's limit
            }
            assertThat(write(ravi, "Message " + i).status()).as("message " + i).isEqualTo(201);
        }
        Reply newest = get("/helpdesk/chat", ravi);
        assertThat(bodies(newest)).hasSize(30).startsWith("Message 36").endsWith("Message 65");
        assertThat(field(newest.body(), "hasMore")).isEqualTo(true);
        Reply middle = get("/helpdesk/chat?before=" + field(messages(newest).get(0), "seq"), ravi);
        assertThat(bodies(middle)).hasSize(30).startsWith("Message 6").endsWith("Message 35");
        Reply oldest = get("/helpdesk/chat?before=" + field(messages(middle).get(0), "seq"), ravi);
        assertThat(bodies(oldest)).hasSize(5).startsWith("Message 1").endsWith("Message 5");
        assertThat(field(oldest.body(), "hasMore")).isEqualTo(false);

        Object last = field(messages(newest).get(29), "seq");
        write(ravi, "Message 66");
        assertThat(bodies(get("/helpdesk/chat?after=" + last, ravi))).endsWith("Message 66").hasSizeLessThan(30);
        assertThat(get("/helpdesk/chat?after=1&before=9", ravi).status()).isEqualTo(400);
    }

    @Test
    void exactlyOnePageHasNoMoreAndAScreenLeftOpenCatchesUpOnAHundredAtATime() {
        Reply start = write(ravi, "The first");
        String ticket = ticket(start);
        wrote(ticket, ravi, 29, Duration.ZERO);
        Reply full = get("/helpdesk/chat", ravi);
        assertThat(messages(full)).hasSize(30);
        assertThat(field(full.body(), "hasMore")).isEqualTo(false);
        wrote(ticket, ravi, 1, Duration.ZERO);
        assertThat(field(get("/helpdesk/chat", ravi).body(), "hasMore")).isEqualTo(true);

        List<?> shown = messages(get("/helpdesk/chat", ravi));
        long last = ((Number) field(shown.get(29), "seq")).longValue();
        wrote(ticket, ravi, 130, Duration.ZERO);
        Reply some = get("/helpdesk/chat?after=" + last, ravi);
        List<Long> got = newer(some, last);
        assertThat(got).hasSize(100);
        assertThat(field(some.body(), "hasMore")).isEqualTo(true);
        long reached = got.get(99);
        Reply rest = get("/helpdesk/chat?after=" + reached, ravi);
        got.addAll(newer(rest, reached));
        assertThat(field(rest.body(), "hasMore")).isEqualTo(false);
        assertThat(got).hasSize(130).doesNotHaveDuplicates().isSorted();
    }

    private static List<Long> newer(Reply chat, long than) {
        return new ArrayList<>(messages(chat).stream().map(m -> ((Number) field(m, "seq")).longValue())
                .filter(seq -> seq > than).toList());
    }

    @Test
    void aMessageThatBecameVisibleLateIsStillGivenHoweverManyOthersWroteMeanwhile() {
        String ticket = ticket(write(ravi, "First"));
        // Its number is taken now, its transaction ends late; meanwhile others write a lot, and so does he
        Long late = jdbc.queryForObject("SELECT nextval(pg_get_serial_sequence('ticket_messages', 'seq'))", Long.class);
        wrote(ticket(write(person("9000000003"), "Someone else")), boss, 40, Duration.ZERO);
        Object last = field(field(write(ravi, "Second").body(), "message"), "seq");
        jdbc.update("INSERT INTO ticket_messages (id, seq, ticket_id, direction, author_id, body, created_at) "
                + "OVERRIDING SYSTEM VALUE VALUES (?, ?, ?, 'OUT', ?, 'Our answer', ?)", UUID.randomUUID(), late,
                UUID.fromString(ticket), boss, Timestamp.from(NOW));
        assertThat(bodies(get("/helpdesk/chat?after=" + last, ravi))).containsExactly("First", "Our answer", "Second");
    }

    @Test
    void theirMessagesSaySeenOnceSupportHasOpenedTheRequest() {
        String ticket = ticket(write(ravi, "Is anyone there?"));
        assertThat(field(messages(get("/helpdesk/chat", ravi)).get(0), "seen")).isEqualTo(false);
        assertThat(get("/admin/tickets/" + ticket, boss).status()).isEqualTo(200);   // nobody holds it: a super admin
        write(ravi, "Hello?");
        List<?> now = messages(get("/helpdesk/chat", ravi));
        assertThat(field(now.get(0), "seen")).isEqualTo(true);
        assertThat(field(now.get(1), "seen")).isEqualTo(false);
    }

    @Test
    void theTeamReadsALongRequestAPageAtATime() {
        String ticket = ticket(write(ravi, "The first words"));
        wrote(ticket, ravi, 219, Duration.ZERO);
        Reply newest = get("/admin/tickets/" + ticket, boss);
        assertThat(messages(newest)).hasSize(100);
        assertThat(field(newest.body(), "olderMessages")).isEqualTo(true);
        Reply middle = get("/admin/tickets/" + ticket + "/messages?before=" + field(messages(newest).get(0), "seq"), boss);
        assertThat(messages(middle)).hasSize(100);
        assertThat(field(middle.body(), "olderMessages")).isEqualTo(true);
        Reply oldest = get("/admin/tickets/" + ticket + "/messages?before=" + field(messages(middle).get(0), "seq"), boss);
        assertThat(messages(oldest)).hasSize(20);
        assertThat(field(oldest.body(), "olderMessages")).isEqualTo(false);
        assertThat(field(messages(oldest).get(0), "body")).isEqualTo("The first words");
        assertThat(field(messages(oldest).get(0), "movable")).isEqualTo(false);   // the one it began with
        assertThat(field(messages(oldest).get(1), "movable")).isEqualTo(true);
        // Only for the team
        assertThat(get("/admin/tickets/" + ticket + "/messages?before=99999", ravi).status()).isIn(403, 404);
    }

    @Test
    void nobodySeesAnothersChatNorOurNotesAndSignedOutIsRefused() {
        String ticket = ticket(write(ravi, "Mine only"));
        jdbc.update("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, created_at) VALUES "
                + "(?, ?, 'NOTE', ?, 'A note for the team', ?)", UUID.randomUUID(), UUID.fromString(ticket), boss,
                Timestamp.from(NOW));
        // An email in their name that nobody proved
        jdbc.update("INSERT INTO ticket_messages (id, ticket_id, direction, body, sender_verified, created_at) "
                + "VALUES (?, ?, 'IN', 'Not proven', false, ?)", UUID.randomUUID(), UUID.fromString(ticket),
                Timestamp.from(NOW));
        assertThat(bodies(get("/helpdesk/chat", ravi))).containsExactly("Mine only");
        assertThat(get("/helpdesk/chat", person("9000000003")).body()).isEqualTo(noChat());
        assertThat(call(HttpMethod.GET, "/helpdesk/chat", null, null).status()).isEqualTo(401);
        assertThat(call(HttpMethod.POST, "/helpdesk/chat/messages", message("x", UUID.randomUUID()), null).status())
                .isEqualTo(401);
    }

    // ---------- what it is about ----------

    @Test
    void aProblemWithASalonCarriesTheirOwnVisitForTheTeamAndNeverSomeoneElses() {
        UUID salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, person("9000000010"));
        jdbc.update("UPDATE shops SET status = 'APPROVED', name = 'Raju Hair Salon' WHERE id = ?", salon);
        UUID mine = booking(salon, ravi, "SBAAAA11");
        UUID theirs = booking(salon, person("9000000003"), "SBAAAA22");

        Map<String, Object> m = message("The barber was rude", UUID.randomUUID());
        m.put("topic", "SALON_PROBLEM");
        m.put("bookingId", mine.toString());
        Reply sent = write(ravi, m);
        assertThat(sent.status()).as(sent.text()).isEqualTo(201);
        Object visit = field(field(sent.body(), "message"), "visit");
        assertThat(field(visit, "bookingNo")).isEqualTo("SBAAAA11");
        assertThat(field(visit, "salonName")).isEqualTo("Raju Hair Salon");
        assertThat(field(visit, "barberName")).isEqualTo("Raju");
        assertThat(field(visit, "status")).isEqualTo("COMPLETED");
        assertThat(field(visit, "bookedAt")).isEqualTo(NOW.toString());
        assertThat(field(visit, "startedAt")).isNull();
        assertThat(field(visit, "finishedAt")).isEqualTo(NOW.minus(Duration.ofDays(2)).plusSeconds(1800).toString());
        // For the team: the choice on the list, the visit on the message
        Reply detail = get("/admin/tickets/" + ticket(sent), boss);
        assertThat(field(field(detail.body(), "ticket"), "topic")).isEqualTo("SALON_PROBLEM");
        assertThat(detail.text()).contains("SBAAAA11");
        // Support can call the salon from the ticket; the customer's own answer never has the number
        Object teamVisit = field(messages(detail).get(0), "visit");
        assertThat(field(teamVisit, "salonPhone")).isEqualTo("9000000010");
        assertThat(field(visit, "salonPhone")).isNull();
        assertThat(get("/helpdesk/chat", ravi).text()).doesNotContain("9000000010");

        for (UUID other : List.of(theirs, UUID.randomUUID())) {
            m = message("Look at this one", UUID.randomUUID());
            m.put("topic", "SALON_PROBLEM");
            m.put("bookingId", other.toString());
            Reply refused = write(ravi, m);
            assertThat(refused.status()).as(refused.text()).isEqualTo(404);
            assertThat(field(refused.body(), "code")).isEqualTo("BOOKING_NOT_FOUND");
        }
        // A visit without a choice that takes one, or from the salon's own app
        m = message("A visit alone", UUID.randomUUID());
        m.put("bookingId", mine.toString());
        assertThat(write(ravi, m).status()).isEqualTo(400);
        m.put("topic", "SALON_PROBLEM");
        m.put("app", "PARTNER");
        assertThat(write(ravi, m).status()).isEqualTo(400);
        assertThat(count("ticket_messages")).isEqualTo(1);
    }

    @Test
    void eachAppHasItsOwnChoices() {
        for (List<String> one : List.of(List.of("PARTNER", "MY_SALON", "201"), List.of("PARTNER", "BOOKING", "201"),
                List.of("PARTNER", "OTHER", "201"), List.of("PARTNER", "SALON_PROBLEM", "400"),
                List.of("CUSTOMER", "SALON_PROBLEM", "201"), List.of("CUSTOMER", "MY_SALON", "400"))) {
            Map<String, Object> m = message("About this", UUID.randomUUID());
            m.put("app", one.get(0));
            m.put("topic", one.get(1));
            Reply r = write(ravi, m);
            assertThat(r.status()).as(one + r.text()).isEqualTo(Integer.parseInt(one.get(2)));
            if (r.status() == 201) {
                assertThat(field(field(r.body(), "message"), "topic")).isEqualTo(one.get(1));
                assertThat(jdbc.queryForObject("SELECT topic FROM tickets", String.class)).isEqualTo(one.get(1));
            }
        }
    }

    @Test
    void ourAnswerIsToldInTheAppTheyLastWroteIn() {
        String ticket = ticket(write(ravi, "From the customer app"));
        Map<String, Object> m = message("And from my salon's app", UUID.randomUUID());
        m.put("app", "PARTNER");
        assertThat(ticket(write(ravi, m))).isEqualTo(ticket);
        answer(ticket, "Answered", false);
        assertThat(count("notification_jobs WHERE type = 'PARTNERHELP_REPLIED'")).isPositive();
        assertThat(count("notification_jobs WHERE type = 'CUSTOMERHELP_REPLIED'")).isZero();
    }

    @Test
    void withAVerifiedEmailTheRequestIsAcknowledgedByEmailOnceNotEveryMessage() {
        UUID asha = person("9000000003");
        String ticket = ticket(write(asha, "Please help me with my booking"));
        assertThat(count("ticket_emails")).isEqualTo(1);
        write(asha, "One more thing");
        write(asha, "And another");
        assertThat(count("ticket_emails")).isEqualTo(1);
        answer(ticket, "Done.", true);
        long before = count("ticket_emails");
        write(asha, "It came back");
        assertThat(count("ticket_emails")).isEqualTo(before + 1);   // opened again: a new acknowledgement
    }

    // ---------- limits, files and voice ----------

    @Test
    void sixtyMessagesAnHourThenTheyAreToldWhenToWriteAgain() {
        for (int i = 0; i < 60; i++) {
            assertThat(write(ravi, "Message " + i).status()).isEqualTo(201);
            CLOCK.advance(Duration.ofSeconds(10));
        }
        Reply over = write(ravi, "One too many");
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_MESSAGES");
        assertThat(Long.parseLong(over.retryAfter())).isBetween(2_900L, 3_100L);   // the first was 10 minutes ago
        CLOCK.advance(Duration.ofSeconds(Long.parseLong(over.retryAfter())));
        assertThat(write(ravi, "Now").status()).isEqualTo(201);
        // Someone else is not held back by it
        assertThat(write(person("9000000003"), "Hello").status()).isEqualTo(201);
    }

    @Test
    void aDayHasItsOwnLimitLowerForSomeoneWithoutAnEmail() {
        String first = ticket(write(ravi, "The first"));
        UUID asha = person("9000000003");
        jdbc.update("UPDATE users SET email = 'asha@test.in', email_verified_at = now() WHERE id = ?", asha);
        String hers = ticket(write(asha, "The first"));
        wrote(first, ravi, 99, Duration.ofHours(3));
        wrote(hers, asha, 148, Duration.ofHours(3));
        Reply over = write(ravi, "The 101st");
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_MESSAGES");
        assertThat(Long.parseLong(over.retryAfter())).isGreaterThan(3_600);
        assertThat(write(asha, "The 150th").status()).isEqualTo(201);
        assertThat(write(asha, "The 151st").status()).isEqualTo(429);
        CLOCK.advance(Duration.ofHours(23));   // the earlier ones are over a day old
        assertThat(write(ravi, "The next day").status()).isEqualTo(201);
    }

    @Test
    void myRequestsInAnOlderAppSharesTheDaysMessagesAndTheCallsAMinute() {
        String ticket = ticket(write(ravi, "The first"));
        wrote(ticket, ravi, 98, Duration.ofHours(3));
        String add = "/helpdesk/tickets/" + ticket + "/messages";
        assertThat(call(HttpMethod.POST, add, Map.of("message", "The 100th"), token(ravi)).status()).isEqualTo(200);
        Reply over = call(HttpMethod.POST, add, Map.of("message", "The 101st"), token(ravi));
        assertThat(over.status()).isEqualTo(429);
        assertThat(field(over.body(), "code")).isEqualTo("TOO_MANY_MESSAGES");
        assertThat(Long.parseLong(over.retryAfter())).isGreaterThan(3_600);
        assertThat(write(ravi, "In the chat").status()).isEqualTo(429);
        // With a verified email: 150
        jdbc.update("UPDATE users SET email = 'ravi@test.in', email_verified_at = now() WHERE id = ?", ravi);
        assertThat(call(HttpMethod.POST, add, Map.of("message", "The 101st"), token(ravi)).status()).isEqualTo(200);

        redis.opsForValue().set("rl:support-chat:" + ravi, "119", Duration.ofSeconds(40));
        assertThat(get("/helpdesk/tickets/" + ticket, ravi).status()).isEqualTo(200);
        Reply busy = get("/helpdesk/tickets/" + ticket, ravi);
        assertThat(busy.status()).isEqualTo(429);
        assertThat(field(busy.body(), "code")).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(get("/helpdesk/chat", ravi).status()).isEqualTo(429);
    }

    @Test
    void aRepeatedSendAndOnePastTheLimitNeverWaitForTheHelpdeskLock() throws Exception {
        UUID id = UUID.randomUUID();
        wrote(ticket(write(ravi, message("Hello", id))), ravi, 59, Duration.ZERO);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(s -> {
            jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(7301)) l", Long.class);
            held.countDown();
            passed(release);
        }));
        passed(held);
        try {
            CompletableFuture.runAsync(() -> {
                // Nobody is in support: a message that may need giving to someone would wait for that lock
                assertThat(field(write(ravi, message("Hello", id)).body(), "outcome")).isEqualTo("REPEATED");
                assertThat(write(ravi, "One too many").status()).isEqualTo(429);
            }).get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            holder.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void aMessageWrittenWhileTheAccountIsBeingDeletedLeavesNothingBehind() throws Exception {
        writtenWhileDeleted(asha -> write(asha, "One last thing"));
    }

    @Test
    void aRequestFromAnOlderAppWhileTheAccountIsBeingDeletedLeavesNothingBehind() throws Exception {
        writtenWhileDeleted(asha -> call(HttpMethod.POST, "/helpdesk/tickets", Map.of("app", "CUSTOMER", "message",
                "One last question about my booking"), token(asha)));
    }

    private void writtenWhileDeleted(java.util.function.Function<UUID, Reply> writing) throws Exception {
        UUID asha = person("9000000003");
        jdbc.update("UPDATE users SET email = 'asha@test.in', email_verified_at = now(), name = 'Asha' WHERE id = ?", asha);
        CountDownLatch forgotten = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Void> deleting = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(s -> {
            deletion.accountDeleted(asha, CLOCK.instant());
            forgotten.countDown();
            passed(go);
            jdbc.update("UPDATE users SET deleted_at = now(), phone = NULL, email = NULL, email_verified_at = NULL, "
                    + "name = NULL WHERE id = ?", asha);
        }));
        passed(forgotten);
        // Her message arrives now: it waits for the deletion, then finds no account
        CompletableFuture<Reply> late = CompletableFuture.supplyAsync(() -> writing.apply(asha));
        Thread.sleep(700);
        assertThat(late).isNotDone();
        go.countDown();
        deleting.get(30, TimeUnit.SECONDS);
        assertThat(late.get(30, TimeUnit.SECONDS).status()).isEqualTo(401);
        assertThat(count("tickets")).isZero();
        assertThat(count("ticket_emails")).isZero();
    }

    /** Messages they wrote on this ticket that long ago. */
    private void wrote(String ticket, UUID who, int many, Duration ago) {
        for (int i = 0; i < many; i++) {
            jdbc.update("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, created_at) VALUES "
                    + "(?, ?, 'IN', ?, 'Earlier', ?)", UUID.randomUUID(), UUID.fromString(ticket), who,
                    Timestamp.from(CLOCK.instant().minus(ago)));
        }
    }

    private static void passed(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aVoiceMessageNeedsNoWordsAndIsWhatTheFileSaysItIs() {
        Reply up = voice(recording("chrome.webm"), "note.mp3", ravi);
        assertThat(up.status()).as(up.text()).isEqualTo(201);
        assertThat(field(up.body(), "contentType")).isEqualTo("audio/webm");   // not what its name says
        assertThat(field(up.body(), "durationSeconds")).isEqualTo(2);

        Map<String, Object> m = message(null, UUID.randomUUID());
        m.put("fileIds", List.of(field(up.body(), "id")));
        Reply sent = write(ravi, m);
        assertThat(sent.status()).as(sent.text()).isEqualTo(201);
        Object file = ((List<?>) field(field(sent.body(), "message"), "files")).get(0);
        assertThat(field(file, "durationSeconds")).isEqualTo(2);
        assertThat((String) field(file, "url")).startsWith("http");
        assertThat(get("/admin/tickets/" + ticket(sent), boss).text()).contains("audio/webm");

        // Sent once already; and someone else can't send it
        m = message("again", UUID.randomUUID());
        m.put("fileIds", List.of(field(up.body(), "id")));
        assertThat(field(write(ravi, m).body(), "code")).isEqualTo("FILE_ALREADY_SENT");
        Reply hers = voice(recording("iphone.mp4"), "a.m4a", person("9000000003"));
        m = message("not mine", UUID.randomUUID());
        m.put("fileIds", List.of(field(hers.body(), "id")));
        assertThat(field(write(ravi, m).body(), "code")).isEqualTo("FILE_NOT_FOUND");
        // Nothing at all
        assertThat(write(ravi, message("  ", UUID.randomUUID())).status()).isEqualTo(400);
        assertThat(count("ticket_messages")).isEqualTo(1);
    }

    @Test
    void whatOnePersonHasStoredIsLimitedLessWithoutAnEmail() {
        assertThat(voice(recording("chrome.webm"), "note.webm", ravi).status()).isEqualTo(201);
        jdbc.update("UPDATE files SET size_bytes = ? WHERE uploaded_by = ?", 150L * 1024 * 1024 - 100, ravi);
        Reply full = voice(recording("chrome.webm"), "note.webm", ravi);
        assertThat(full.status()).isEqualTo(409);
        assertThat(field(full.body(), "code")).isEqualTo("FILES_FULL");
        assertThat(count("files")).isEqualTo(1);
        // A verified email gives more room
        jdbc.update("UPDATE users SET email = 'ravi@test.in', email_verified_at = now() WHERE id = ?", ravi);
        assertThat(voice(recording("chrome.webm"), "note.webm", ravi).status()).isEqualTo(201);
    }

    @Test
    void aVideoATextOrTooLongARecordingIsNotAVoiceMessage() {
        assertThat(field(voice(recording("picture.webm"), "v.webm", ravi).body(), "code"))
                .isEqualTo("UNSUPPORTED_FILE_TYPE");
        assertThat(field(voice("<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8), "v.webm", ravi).body(),
                "code")).isEqualTo("UNSUPPORTED_FILE_TYPE");
        assertThat(field(voice(new byte[0], "v.webm", ravi).body(), "code")).isEqualTo("EMPTY_FILE");
        ByteArrayOutputStream long_ = new ByteArrayOutputStream();
        for (int i = 0; i < 100; i++) {
            long_.writeBytes(recording("android.aac"));
        }
        Reply tooLong = voice(long_.toByteArray(), "v.aac", ravi);
        assertThat(tooLong.status()).as(tooLong.text()).isEqualTo(413);
        assertThat(field(tooLong.body(), "code")).isEqualTo("VOICE_TOO_LONG");
        Reply tooBig = voice(new byte[5 * 1024 * 1024 + 1], "v.webm", ravi);
        assertThat(tooBig.status()).isEqualTo(413);
        assertThat(field(tooBig.body(), "code")).isEqualTo("FILE_TOO_LARGE");
        assertThat(count("files")).isZero();
    }

    // ---------- helpers ----------

    // ---------- "Tell me when one opens" ----------

    @Test
    void whoAsksToBeToldWhenASalonOpensIsOnTheTeamsListOldestFirstAndNeverLateOnceAnswered() {
        String mine = ticket(write(ravi, "My booking is not showing"));
        CLOCK.advance(Duration.ofMinutes(1));
        Reply asked = tellMe(ravi, "Please tell me when a salon opens near me.\nLocation: 28.627, 77.372");
        assertThat(field(asked.body(), "outcome")).as("a request of its own").isEqualTo("STARTED");
        assertThat(field(field(asked.body(), "request"), "dueBy")).isNotNull();
        String request = ticket(asked);
        assertThat(request).isNotEqualTo(mine);
        CLOCK.advance(Duration.ofMinutes(1));
        UUID asha = person("9000000003");
        String hers = ticket(tellMe(asha, "Location: Kharadi"));

        Object list = get("/admin/tickets/tell-me", boss).body();
        assertThat(field(list, "open")).isEqualTo(2);
        assertThat((List<?>) field(list, "requests")).extracting(r -> field(r, "id")).containsExactly(request, hers);
        Object first = ((List<?>) field(list, "requests")).get(0);
        assertThat(field(first, "words")).isEqualTo("Please tell me when a salon opens near me.\nLocation: 28.627, 77.372");
        assertThat(field(first, "status")).isEqualTo("OPEN");
        assertThat(field(first, "answeredAt")).isNull();

        // Not answered for 8 days: late, as any ticket. Answered: no day any more, still open on its list
        CLOCK.advance(Duration.ofDays(8));
        assertThat(ids(get("/admin/tickets?view=OVERDUE", boss))).contains(request, hers, mine);
        answer(request, "We'll write to you here when a salon opens near you.", false);
        assertThat(ids(get("/admin/tickets?view=OVERDUE", boss))).contains(hers, mine).doesNotContain(request);
        assertThat(ids(get("/admin/tickets?view=DUE_SOON", boss))).doesNotContain(request);
        assertThat(field(get("/admin/tickets/counts", boss).body(), "overdue")).isEqualTo(2);
        Object waiting = ((List<?>) field(get("/admin/tickets/tell-me", boss).body(), "requests")).get(0);
        assertThat(field(waiting, "status")).isEqualTo("WAITING");
        assertThat(field(waiting, "answeredAt")).isEqualTo(CLOCK.instant().toString());
        CLOCK.advance(Duration.ofDays(60));
        assertThat(ids(get("/admin/tickets?view=OVERDUE", boss))).doesNotContain(request);

        // What she writes next in the chat is about something else: never put on it, so solving that never closes this
        assertThat(ticket(write(ravi, "And my booking?"))).isEqualTo(mine);
        answer(mine, "Found it.", true);
        assertThat(field(get("/admin/tickets/tell-me", boss).body(), "open")).isEqualTo(2);

        // A salon opened: told and solved. It leaves the open list
        answer(request, "A salon opened near you.", true);
        list = get("/admin/tickets/tell-me", boss).body();
        assertThat(field(list, "open")).isEqualTo(1);
        assertThat((List<?>) field(list, "requests")).extracting(r -> field(r, "id")).containsExactly(hers);
        assertThat((List<?>) field(get("/admin/tickets/tell-me?view=ALL", boss).body(), "requests")).extracting(r -> field(r, "status"))
                .containsExactly("RESOLVED", "OPEN");
        assertThat(get("/admin/tickets/tell-me", asha).status()).isEqualTo(403);
        assertThat(get("/admin/tickets/tell-me?view=LATE", boss).status()).isEqualTo(400);
    }

    @Test
    void writingAgainOnAnAnsweredRequestGivesItADayFromThenAndTheFourthOpenOneJoinsTheNewest() {
        String request = ticket(tellMe(ravi, "Location: Kharadi"));
        answer(request, "We'll write to you here.", false);
        CLOCK.advance(Duration.ofDays(40));
        Reply again = call(HttpMethod.POST, "/helpdesk/tickets/" + request + "/messages", Map.of("message", "Any news?"), token(ravi));
        assertThat(again.status()).as(again.text()).isLessThan(300);
        assertThat(ids(get("/admin/tickets?view=OPEN", boss))).contains(request);
        assertThat(ids(get("/admin/tickets?view=OVERDUE", boss))).as("asked now, not 40 days ago").isEmpty();

        CLOCK.advance(Duration.ofMinutes(1));
        tellMe(ravi, "Location: Wagholi");
        CLOCK.advance(Duration.ofMinutes(1));
        String third = ticket(tellMe(ravi, "Location: Hadapsar"));
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(ticket(tellMe(ravi, "Location: Baner"))).isEqualTo(third);
        Object list = get("/admin/tickets/tell-me", boss).body();
        assertThat(field(list, "open")).isEqualTo(3);
        List<?> all = (List<?>) field(list, "requests");
        assertThat(field(all.get(2), "words")).isEqualTo("Location: Hadapsar\n\nLocation: Baner");
        Object rest = get("/admin/tickets/tell-me?after=" + field(all.get(0), "askedAt") + "&afterId=" + field(all.get(0), "id"), boss).body();
        assertThat((List<?>) field(rest, "requests")).extracting(r -> field(r, "id"))
                .containsExactly(field(all.get(1), "id"), field(all.get(2), "id"));
    }

    private static final String ASK = "Please tell me when a salon opens near me.\nMy area: Yapral\nLocation: 17.500, 78.540";

    @Test
    void inTheAppsOwnWordsItNeedsNoAnswerRingsNobodyAndPromisesNoDay() {
        jdbc.update("UPDATE users SET email = 'ravi@test.in', email_verified_at = now() WHERE id = ?", ravi);
        Reply asked = ready(ravi, ASK);
        String request = ticket(asked);
        assertThat(field(field(asked.body(), "request"), "dueBy")).isNull();
        Object first = ((List<?>) field(get("/admin/tickets/tell-me", boss).body(), "requests")).get(0);
        assertThat(field(first, "status")).isEqualTo("WAITING");
        assertThat(field(first, "answeredAt")).isNull();
        assertThat(field(first, "words")).isEqualTo(ASK);
        assertThat(count("ticket_emails WHERE ticket_id = '" + request + "'")).as("no email with a day in it").isZero();
        assertThat(ids(get("/admin/tickets?view=OPEN", boss))).doesNotContain(request);
        CLOCK.advance(Duration.ofDays(30));
        assertThat(ids(get("/admin/tickets?view=OVERDUE", boss))).isEmpty();
        // Four places: the fourth joins the third and still asks nothing; words of her own do
        ready(ravi, ASK);
        CLOCK.advance(Duration.ofMinutes(1));
        String third = ticket(ready(ravi, ASK));
        assertThat(ticket(ready(ravi, ASK))).isEqualTo(third);
        assertThat(count("tickets WHERE tell_me AND status = 'WAITING'")).isEqualTo(3);
        assertThat(ticket(tellMe(ravi, "Is the one in Alwal open?\nLocation: 17.501, 78.541"))).isEqualTo(third);
        assertThat(count("tickets WHERE status = 'OPEN' AND id = '" + third + "'")).isEqualTo(1);
    }

    @Test
    void thePlaceIsErasedOnceSheWasTold() {
        jdbc.update("UPDATE users SET email = 'ravi@test.in', email_verified_at = now() WHERE id = ?", ravi);
        String request = ticket(tellMe(ravi, ASK));
        String other = ticket(tellMe(ravi, ASK));
        assertThat(count("ticket_emails WHERE body LIKE '%17.500, 78.540%'")).as("our email repeats her words").isEqualTo(2);
        answer(request, "We'll write to you here.", false);
        assertThat(count("ticket_messages WHERE ticket_id = '" + request + "' AND body = '" + ASK + "'")).isEqualTo(1);
        answer(request, "Good news: New Look in Yapral is now on Clozest.", true);
        assertThat(jdbc.queryForList("SELECT body FROM ticket_messages WHERE ticket_id = ? ORDER BY seq", String.class, UUID.fromString(request)))
                .containsExactly("Please tell me when a salon opens near me.", "We'll write to you here.",
                        "Good news: New Look in Yapral is now on Clozest.");
        for (String where : List.of("ticket_messages WHERE body", "ticket_emails WHERE body", "tickets WHERE subject")) {
            assertThat(count(where + " LIKE '%78.540%'" + (where.startsWith("tickets") ? " AND id" : " AND ticket_id") + " = '" + request + "'"))
                    .as(where).isZero();
        }
        assertThat(count("ticket_messages WHERE ticket_id = '" + other + "' AND body LIKE '%78.540%'")).as("not told of that one").isEqualTo(1);
        // Any other ticket keeps its words
        String mine = ticket(write(ravi, "The salon is at 17.500, 78.540"));
        answer(mine, "Thank you.", true);
        assertThat(count("ticket_messages WHERE body = 'The salon is at 17.500, 78.540'")).isEqualTo(1);
    }

    @Test
    void onceToldOnlyTheAppsOwnSentenceIsKeptWhereverSheWroteTheRest() {
        jdbc.update("UPDATE users SET email = 'ravi@test.in', email_verified_at = now() WHERE id = ?", ravi);
        String sentence = "Please tell me when a salon opens near me.";
        String hindi = "मेरे पास कोई सैलून खुले तो कृपया मुझे बताएँ।";
        Map<String, String> kept = new java.util.LinkedHashMap<>();
        kept.put(sentence + "\nLocation: 17.512, 78.533\nMy area: Yapral, flat 402", sentence);   // below, where the cursor stands
        kept.put("I live in Yapral, flat 402\n\n" + sentence + "\nLocation: 17.512, 78.533", sentence);
        kept.put(sentence + "\n\nYapral, flat 402", sentence);   // an empty line, no coordinates
        kept.put(hindi + "\nYapral, flat 402", hindi);
        kept.put("Flat 402, Yapral: any salon soon?", "-");   // all her own
        kept.forEach((wrote, stays) -> {
            String request = ticket(tellMe(ravi, wrote));
            Reply more = call(HttpMethod.POST, "/helpdesk/tickets/" + request + "/messages", Map.of("message", "It is flat 402"), token(ravi));
            assertThat(more.status()).as(more.text()).isLessThan(300);
            UUID photo = UUID.randomUUID();
            jdbc.update("INSERT INTO ticket_message_files (file_id, message_id, ticket_id, position, content_type, size_bytes) SELECT ?, id, ticket_id, 0, "
                    + "'image/jpeg', 10 FROM ticket_messages WHERE ticket_id = ? AND direction = 'IN' ORDER BY seq LIMIT 1", photo, UUID.fromString(request));
            answer(request, "We'll write to you here.", false);
            assertThat(count("ticket_messages WHERE ticket_id = '" + request + "' AND body LIKE '%402%'")).as("not told yet").isEqualTo(2);
            fileRetention.runOnce();
            assertThat(count("ticket_message_files WHERE file_id = '" + photo + "' AND removed_at IS NULL")).isEqualTo(1);
            answer(request, "Good news: New Look is now on Clozest.", true);
            assertThat(jdbc.queryForList("SELECT body FROM ticket_messages WHERE ticket_id = ? ORDER BY seq", String.class, UUID.fromString(request)))
                    .as(wrote).containsExactly(stays, "-", "We'll write to you here.", "Good news: New Look is now on Clozest.");
            assertThat(jdbc.queryForObject("SELECT subject FROM tickets WHERE id = ?", String.class, UUID.fromString(request))).isEqualTo(
                    wrote.startsWith("I live") || stays.equals("-") ? "-" : stays);
            assertThat(count("ticket_emails WHERE ticket_id = '" + request + "'")).isPositive();
            assertThat(count("ticket_emails WHERE ticket_id = '" + request + "' AND (body || subject LIKE '%402%' OR body || subject LIKE '%Yapral%')"))
                    .as("our emails repeat her: " + wrote).isZero();
            fileRetention.runOnce();
            assertThat(count("ticket_message_files WHERE file_id = '" + photo + "' AND removed_at IS NULL")).isZero();
        });
    }

    @Autowired in.apnidukan.helpdesk.service.TicketFileRetentionJob fileRetention;
    @Autowired in.apnidukan.helpdesk.repo.TicketStore ticketStore;

    @Test
    void whatWaitsOnlyForASalonIsNoWorkForAnybody() {
        String waiting = ticket(ready(ravi, ASK));
        String asked = ticket(tellMe(ravi, "Location: Kharadi"));
        UUID holder = jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?", UUID.class, UUID.fromString(waiting));
        List<UUID> team = holder == null ? List.of(boss) : List.of(boss, holder);
        assertThat(ticketStore.waitingFor(team, true)).extracting(w -> w.id().toString()).contains(asked).doesNotContain(waiting);
        if (holder != null) {
            assertThat(ticketStore.workCounts(team).get(holder)).isEqualTo(ticketStore.openCounts(team).get(holder) - 1);
        }
    }

    @Test
    void whoDeletesTheAccountIsOffTheListWithEveryWordAndThePlaceIsInNoCopy() {
        jdbc.update("UPDATE users SET email = 'ravi@test.in', email_verified_at = now() WHERE id = ?", ravi);
        String waiting = ticket(ready(ravi, ASK));
        String asked = ticket(tellMe(ravi, ASK));
        String mine = ticket(write(ravi, "My booking is not showing"));
        transactions.executeWithoutResult(s -> deletion.accountDeleted(ravi, CLOCK.instant()));
        Object open = get("/admin/tickets/tell-me", boss).body();
        assertThat(field(open, "open")).isEqualTo(0);
        List<?> all = (List<?>) field(get("/admin/tickets/tell-me?view=ALL", boss).body(), "requests");
        assertThat(all).extracting(r -> field(r, "id")).containsExactlyInAnyOrder(waiting, asked);
        assertThat(all).allSatisfy(r -> {
            assertThat(field(r, "status")).isEqualTo("RESOLVED");
            assertThat(field(r, "words")).isNull();
        });
        assertThat(count("ticket_messages WHERE body LIKE '%78.540%' OR body LIKE '%Yapral%'")).isZero();
        assertThat(count("ticket_emails WHERE body LIKE '%78.540%'")).isZero();
        assertThat(count("tickets WHERE id = '" + mine + "' AND status = 'OPEN'")).as("the other request stays for our team").isEqualTo(1);
    }

    @Test
    void afterTwelveMonthsItEndsByItself() {
        String old = ticket(ready(ravi, ASK));
        CLOCK.advance(Duration.ofDays(200));
        String later = ticket(ready(ravi, ASK));
        CLOCK.advance(Duration.ofDays(164));
        assertThat(tellMeRetention.runOnce()).isZero();
        CLOCK.advance(Duration.ofDays(2));
        assertThat(tellMeRetention.runOnce()).isEqualTo(1);
        assertThat(tellMeRetention.runOnce()).isZero();
        assertThat(count("tickets WHERE status = 'RESOLVED' AND id = '" + old + "'")).isEqualTo(1);
        assertThat(count("ticket_messages WHERE body LIKE '%78.540%' AND ticket_id = '" + old + "'")).isZero();
        assertThat(count("ticket_messages WHERE body = '" + ASK + "' AND ticket_id = '" + later + "'")).isEqualTo(1);
    }

    @Autowired in.apnidukan.helpdesk.service.TellMeRetentionJob tellMeRetention;

    /** Sent as the app wrote it. */
    private Reply ready(UUID who, String text) {
        Map<String, Object> m = message(text, UUID.randomUUID());
        m.put("about", "salons/tell-me");
        m.put("readyWords", true);
        Reply r = write(who, m);
        assertThat(r.status()).as(r.text()).isLessThan(300);
        return r;
    }

    private Reply tellMe(UUID who, String text) {
        Map<String, Object> m = message(text, UUID.randomUUID());
        m.put("about", "salons/tell-me");
        Reply r = write(who, m);
        assertThat(r.status()).as(r.text()).isLessThan(300);
        return r;
    }

    private static List<String> ids(Reply list) {
        return ((List<?>) list.body()).stream().map(t -> (String) field(t, "id")).toList();
    }

    private static Map<String, Object> noChat() {
        Map<String, Object> none = new HashMap<>();
        none.put("messages", List.of());
        none.put("hasMore", false);
        none.put("request", null);
        none.put("events", List.of());
        return none;
    }

    private UUID person(String phone) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, phone);
        return id;
    }

    /** A completed booking of this person at the salon, two days ago. */
    private UUID booking(UUID salon, UUID who, String number) {
        UUID barber = UUID.randomUUID();
        Timestamp now = Timestamp.from(NOW);
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) VALUES "
                + "(?, ?, 'Raju', true, 0, ?, ?)", barber, salon, now, now);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                        + "starts_at, ends_at, status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, "
                        + "'1234', ?, ?, 'COMPLETED', ?, ?, ?)", id, salon, barber, who, number,
                Timestamp.from(NOW.minus(Duration.ofDays(2))),
                Timestamp.from(NOW.minus(Duration.ofDays(2)).plusSeconds(1800)), who, now, now);
        return id;
    }

    private static Map<String, Object> message(String text, UUID clientMessageId) {
        Map<String, Object> m = new HashMap<>();
        m.put("app", "CUSTOMER");
        m.put("clientMessageId", clientMessageId.toString());
        if (text != null) {
            m.put("message", text);
        }
        return m;
    }

    private Reply write(UUID who, String text) {
        return write(who, message(text, UUID.randomUUID()));
    }

    private Reply write(UUID who, Map<String, Object> message) {
        return call(HttpMethod.POST, "/helpdesk/chat/messages", message, token(who));
    }

    private static String ticket(Reply sent) {
        assertThat(sent.status()).as(sent.text()).isIn(200, 201);
        return (String) field(field(sent.body(), "request"), "id");
    }

    /** The super admin answers the ticket (it is Unassigned: nobody is in support), resolving it or not. */
    private void answer(String ticket, String words, boolean resolve) {
        Reply detail = get("/admin/tickets/" + ticket, boss);
        assertThat(detail.status()).as(detail.text()).isEqualTo(200);
        Reply r = call(HttpMethod.POST, "/admin/tickets/" + ticket + "/reply", Map.of("seenSeq",
                field(detail.body(), "lastIncomingSeq"), "body", words, "resolve", resolve), token(boss));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private static List<?> messages(Reply chat) {
        assertThat(chat.status()).as(chat.text()).isEqualTo(200);
        return (List<?>) field(chat.body(), "messages");
    }

    private static List<String> bodies(Reply chat) {
        return messages(chat).stream().map(m -> (String) field(m, "body")).toList();
    }

    private static byte[] recording(String name) {
        try (InputStream in = SupportChatIntegrationTest.class.getResourceAsStream("/voice/" + name)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private Reply voice(byte[] bytes, String name, UUID who) {
        LinkedMultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        parts.add("file", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return name;
            }
        });
        return http.post().uri("/files/ticket/voice").headers(h -> h.setBearerAuth(token(who)))
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).exchange((rq, res) -> read(res));
    }

    /** Both calls let go at the same moment. */
    private static List<Reply> atOnce(Supplier<Reply> a, Supplier<Reply> b) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Reply>> both = new ArrayList<>();
        for (Supplier<Reply> one : List.of(a, b)) {
            both.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return one.get();
            }, command -> new Thread(command).start()));
        }
        go.countDown();
        List<Reply> out = new ArrayList<>();
        for (CompletableFuture<Reply> f : both) {
            out.add(f.get(30, TimeUnit.SECONDS));
        }
        return out;
    }

    private long count(String fromWhere) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM " + fromWhere, Long.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        Boolean admin = jdbc.queryForObject("SELECT admin_role <> 'NONE' FROM users WHERE id = ?", Boolean.class, who);
        return jwt.issue(new AuthPrincipal(who, null, null, Boolean.TRUE.equals(admin)),
                sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, token(who));
    }

    private Reply call(HttpMethod method, String path, Object body, String token) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (token != null) {
                h.setBearerAuth(token);
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        return new Reply(res.getStatusCode().value(), text.isBlank() ? Map.of() : JSON.readValue(text, Object.class),
                text, res.getHeaders().getFirst("Retry-After"));
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static Object field(Object json, String name) {
        return json instanceof Map<?, ?> m ? m.get(name) : null;
    }

    private record Reply(int status, Object body, String text, String retryAfter) {
    }
}
