package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.privacy.service.VaultCipher;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.LockedCopies;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import java.time.Duration;
import java.time.Instant;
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
 * The owner's answer about his business's registration (V286), end to end against real Postgres and Redis: each kind, wrong
 * numbers, who may answer, "not sure" after 30 days, two saves at once, a closing and a hand-over, and what customers, the
 * owner and our team see. "Now" is Wednesday 16 Dec 2026, 12:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonRegistrationIntegrationTest.Fakes.class})
class SalonRegistrationIntegrationTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);
    static final String GST = "27AAPFU0939F1ZV";
    static final String UDYAM = "UDYAM-TS-02-0012345";
    static final String CIN = "U74999TG2026PTC123456";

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
    @Autowired VaultCipher cipher;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID asha;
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
        CLOCK.set(NOW);
        phones = 0;
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        live(salon);
        asha = person();
    }

    // ---------- the answers ----------

    @Test
    void beforeAnAnswerTheOwnerIsAskedAndCustomersAreToldSo() {
        Object mine = ok(get("/salon/registration", owner));
        assertThat(field(mine, "waiting")).isEqualTo(true);
        assertThat(field(mine, "kind")).as("nothing is chosen beforehand").isNull();
        assertThat(field(mine, "number")).isNull();
        assertThat(field(mine, "shown")).isEqualTo(line("NOT_TOLD", null));
        assertThat(((List<?>) field(mine, "choices")).stream().map(c -> field(c, "kind") + " " + field(c, "numberShown")
                + " " + field(c, "holdsPan"))).containsExactly("GST true true", "UDYAM true false",
                "COMPANY true false", "TRADE_LICENCE false false", "SHOP_REGISTRATION false false", "NONE false false",
                "NOT_SURE false false");
        assertThat(customerSees()).isEqualTo(line("NOT_TOLD", null));
        assertThat(asked()).isTrue();
    }

    @Test
    void eachAnswerIsSavedInPlaceOfTheLastAndShownAsOneLine() {
        answered("GST", " 27aapfu0939f1zv ", GST, "GST");
        answered("UDYAM", "udyam ts 02 0012345", UDYAM, "UDYAM");
        answered("COMPANY", CIN, CIN, "COMPANY");
        answered("COMPANY", "aab1234", "AAB-1234", "COMPANY");
        answered("TRADE_LICENCE", null, null, "TRADE_LICENCE");
        answered("SHOP_REGISTRATION", null, null, "SHOP_REGISTRATION");
        answered("NONE", null, null, "NONE_GIVEN");
        answered("GST", GST, GST, "GST");
        // A number left in the field from another choice isn't kept
        answered("NONE", GST, null, "NONE_GIVEN");
        assertThat(jdbc.queryForMap("SELECT kind, number, answered_by, ask_again_at FROM salon_registrations"))
                .containsEntry("kind", "NONE").containsEntry("number", null).containsEntry("answered_by", owner)
                .containsEntry("ask_again_at", null);
        // "None" isn't asked again
        CLOCK.advance(Duration.ofDays(400));
        assertThat(asked()).isFalse();
    }

    private void answered(String kind, String typed, String number, String paper) {
        Object saved = ok(answer(kind, typed));
        assertThat(field(saved, "kind")).isEqualTo(kind);
        assertThat(field(saved, "number")).isEqualTo(number);
        assertThat(field(saved, "waiting")).isEqualTo(false);
        assertThat(field(saved, "answeredAt")).isEqualTo(NOW.toString());
        assertThat(field(saved, "shown")).isEqualTo(line(paper, number));
        assertThat(ok(get("/salon/registration", owner))).isEqualTo(saved);
        assertThat(customerSees()).isEqualTo(line(paper, number));
        assertThat(asked()).isFalse();
        assertThat(count("salon_registrations")).isEqualTo(1);
    }

    @Test
    void aWrongNumberIsRefusedWithoutRepeatingItAndChangesNothing(CapturedOutput output) {
        ok(answer("UDYAM", UDYAM));
        for (String[] wrong : new String[][] {{"GST", "27AAPFU0939F1ZW"}, {"GST", UDYAM}, {"UDYAM", "UDYAM-TS-02-99"},
                {"COMPANY", "U74999TG2026PTC12345"}, {"GST", " "}, {"GST", null}, {"COMPANY", "U".repeat(41)}}) {
            Reply r = answer(wrong[0], wrong[1]);
            assertThat(r.status()).as(r.text()).isEqualTo(400);
            assertThat(field(r.body(), "code")).isEqualTo("VALIDATION_FAILED");
            assertThat(((Map<?, ?>) field(r.body(), "details")).keySet()).hasToString("[number]");
            if (wrong[1] != null && !wrong[1].isBlank()) {
                assertThat(r.text()).doesNotContain(wrong[1]);
                assertThat(output.getAll()).doesNotContain(wrong[1]);
            }
        }
        assertThat(answer("PAN", "AAPFU0939F").status()).isEqualTo(400);
        assertThat(put("/salon/registration", Map.of("number", GST), owner).status()).as("no kind").isEqualTo(400);
        assertThat(customerSees()).isEqualTo(line("UDYAM", UDYAM));
    }

    @Test
    void notSureIsAskedAgainAfter30Days() {
        Object saved = ok(answer("NOT_SURE", null));
        assertThat(field(saved, "waiting")).isEqualTo(false);
        assertThat(field(saved, "askAgainAt")).isEqualTo("2027-01-15T06:30:00Z");
        assertThat(customerSees()).as("not that he wasn't sure").isEqualTo(line("NOT_TOLD", null));
        assertThat(asked()).isFalse();

        CLOCK.set(NOW.plus(Duration.ofDays(30)).minusSeconds(1));
        assertThat(asked()).isFalse();
        CLOCK.set(NOW.plus(Duration.ofDays(30)));
        assertThat(asked()).isTrue();
        assertThat(field(ok(get("/salon/registration", owner)), "waiting")).isEqualTo(true);
        assertThat(field(ok(get("/salon/registration", owner)), "kind")).isEqualTo("NOT_SURE");

        // Still not sure: 30 days more
        assertThat(field(ok(answer("NOT_SURE", null)), "askAgainAt")).isEqualTo("2027-02-14T06:30:00Z");
        assertThat(asked()).isFalse();
        ok(answer("GST", GST));
        CLOCK.advance(Duration.ofDays(60));
        assertThat(asked()).isFalse();
    }

    // ---------- who, and when ----------

    @Test
    void onlyThisSalonsOwnerMayAnswerOrRead() {
        ok(answer("GST", GST));
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        UUID barber = person();
        TestData.member(jdbc, salon, barber, "BARBER");
        jdbc.update("INSERT INTO salon_staff (id, shop_id, user_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'Ravi', true, 0, now(), now())", UUID.randomUUID(), salon, barber);
        for (UUID who : List.of(helper, barber)) {
            for (Reply r : List.of(get("/salon/registration", who), put("/salon/registration",
                    Map.of("kind", "NONE"), who))) {
                assertThat(r.status()).isEqualTo(403);
                assertThat(field(r.body(), "code")).isEqualTo("OWNER_ONLY");
                assertThat(r.text()).doesNotContain(GST);
            }
        }
        assertThat(get("/salon/registration", asha).status()).as("a customer has no salon").isEqualTo(404);
        assertThat(get("/salon/registration", null).status()).isEqualTo(401);

        // Another owner reads and writes his own only
        UUID other = person();
        UUID theirs = UUID.randomUUID();
        TestData.salon(jdbc, theirs, other);
        live(theirs);
        assertThat(field(ok(get("/salon/registration", other)), "kind")).isNull();
        ok(put("/salon/registration", Map.of("kind", "NONE"), other));
        assertThat(customerSees()).isEqualTo(line("GST", GST));
    }

    @Test
    void askedOnlyOnceTheSalonIsLiveAndNeverChangingAnythingElse() {
        String near = "/salons?lat=17.465&lng=78.364";
        Object before = ok(get(near, asha));
        long version = shopVersion();
        ok(answer("NONE", null));
        assertThat(ok(get(near, asha))).as("the same card in the same place").isEqualTo(before);
        assertThat(shopVersion()).isEqualTo(version);
        assertThat(count("notification_jobs")).isZero();
        // What the app of release A reads is as it was
        Object page = ok(get("/salons/" + salon, asha));
        assertThat(((Map<?, ?>) page).containsKey("licensedUntil")).isTrue();
        assertThat(field(page, "licensedUntil")).isNull();
        assertThat(field(page, "notTakingBookings")).isEqualTo(false);

        jdbc.update("DELETE FROM salon_registrations");
        for (String status : List.of("DRAFT", "PENDING_VISIT", "SUSPENDED")) {
            jdbc.update("UPDATE shops SET status = ? WHERE id = ?", status, salon);
            assertThat(asked()).as(status).isFalse();
            for (Reply r : List.of(get("/salon/registration", owner), answer("GST", GST))) {
                assertThat(r.status()).as(status).isEqualTo(409);
                assertThat(field(r.body(), "code")).isEqualTo("SALON_NOT_LIVE");
            }
        }
        assertThat(count("salon_registrations")).isZero();
    }

    // ---------- at the same moment ----------

    @Test
    void ofTwoSavesAtOnceOneStaysWhole() throws Exception {
        for (int i = 0; i < 10; i++) {
            jdbc.update("DELETE FROM salon_registrations");
            assertThat(both(() -> answer("GST", GST), () -> answer("NOT_SURE", null))).containsExactly(200, 200);
            Map<String, Object> row = jdbc.queryForMap("SELECT kind, number, ask_again_at IS NULL AS never FROM "
                    + "salon_registrations");
            if ("GST".equals(row.get("kind"))) {
                assertThat(row).containsEntry("number", GST).containsEntry("never", true);
            } else {
                assertThat(row).containsEntry("kind", "NOT_SURE").containsEntry("number", null)
                        .containsEntry("never", false);
            }
        }
    }

    @Test
    void aClosingAtTheSameMomentLeavesNoNumber() throws Exception {
        TestData.unlockEditing(jdbc, redis);
        long version = shopVersion();
        List<Integer> statuses = both(() -> answer("GST", GST),
                () -> post("/shops/me/close", Map.of("version", version), owner));
        assertThat(statuses.get(1)).isEqualTo(200);
        assertThat(statuses.get(0)).isIn(200, 403, 404);
        assertThat(count("salon_registrations")).isZero();
    }

    // ---------- the salon closes, or changes hands ----------

    @Test
    void aClosedSalonsAnswerGoesIntoTheLockedCopyOnly(CapturedOutput output) {
        ok(answer("GST", GST));
        TestData.unlockEditing(jdbc, redis);
        ok(post("/shops/me/close", Map.of("version", shopVersion()), owner));

        assertThat(count("salon_registrations")).isZero();
        assertThat(LockedCopies.one(jdbc, cipher, "SHOP", salon.toString(), "SHOP_CLOSED").data()
                .get("registration")).isEqualTo(Map.of("kind", "GST", "number", GST, "answeredAt", NOW.toString()));
        assertThat(field(field(ok(get("/admin/shops/" + salon, boss())), "salon"), "registration")).isNull();
        assertThat(count("notification_jobs WHERE title || body LIKE '%" + GST + "%'")).isZero();
        assertThat(count("security_events WHERE detail::text LIKE '%" + GST + "%'")).isZero();
        assertThat(output.getAll()).doesNotContain(GST);
    }

    @Test
    void theNextOwnerIsAskedAfreshAfterAHandover() {
        ok(answer("GST", GST));
        TestData.unlockEditing(jdbc, redis);
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        Reply asked = post("/shops/me/handover", Map.of("phone", phone(helper), "version", shopVersion()), owner);
        assertThat(asked.status()).as(asked.text()).isEqualTo(202);
        Object request = ((List<?>) ok(get("/me/handover", helper))).get(0);
        assertThat(customerSees()).as("asked, not accepted yet").isEqualTo(line("GST", GST));
        ok(post("/me/handover/" + field(request, "id") + "/accept", null, helper));

        assertThat(count("salon_registrations")).isZero();
        assertThat(customerSees()).isEqualTo(line("NOT_TOLD", null));
        assertThat(field(ok(get("/salon/registration", helper)), "waiting")).isEqualTo(true);
    }

    @Test
    void anAnswerAnOlderServerLeftBehindIsNeverShownUnderTheNextOwner() {
        // Rolled back, handed over there (an older server doesn't know this table), then forward again
        ok(answer("GST", GST));
        UUID next = person();
        jdbc.update("UPDATE shop_members SET user_id = ? WHERE shop_id = ? AND role = 'OWNER'", next, salon);
        assertThat(count("salon_registrations")).as("still there").isEqualTo(1);
        assertThat(customerSees()).isEqualTo(line("NOT_TOLD", null));
        Object theirs = ok(get("/salon/registration", next));
        assertThat(field(theirs, "waiting")).isEqualTo(true);
        assertThat(field(theirs, "number")).isNull();
        assertThat(field(ok(get("/salon/dashboard", next)), "registrationWaiting")).isEqualTo(true);
        assertThat(field(field(ok(get("/admin/shops/" + salon, boss())), "salon"), "registration")).isNull();
        // Their own answer takes its place
        ok(put("/salon/registration", Map.of("kind", "NONE"), next));
        assertThat(customerSees()).isEqualTo(line("NONE_GIVEN", null));
        assertThat(count("salon_registrations WHERE number IS NOT NULL")).isZero();
    }

    @Test
    void aHelperLeavingChangesNothing() {
        ok(answer("GST", GST));
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        Reply left = call(HttpMethod.DELETE, "/shops/me/helpers/" + helper, null, owner);
        assertThat(left.status()).as(left.text()).isBetween(200, 204);
        assertThat(customerSees()).isEqualTo(line("GST", GST));
    }

    // ---------- our team ----------

    @Test
    void ourTeamSeesItOnTheShopsPageByTheSameRules() {
        UUID boss = boss();
        assertThat(field(field(ok(get("/admin/shops/" + salon, boss)), "salon"), "registration")).isNull();
        ok(answer("UDYAM", UDYAM));
        assertThat(field(field(ok(get("/admin/shops/" + salon, boss)), "salon"), "registration"))
                .isEqualTo(Map.of("kind", "UDYAM", "number", UDYAM, "answeredAt", NOW.toString()));
        // A field agent the salon isn't assigned to, and anyone else
        UUID agent = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        for (UUID who : List.of(agent, owner, asha)) {
            Reply r = get("/admin/shops/" + salon, who);
            assertThat(r.status()).isIn(403, 404);
            assertThat(r.text()).doesNotContain(UDYAM);
        }
    }

    // ---------- helpers ----------

    private Reply answer(String kind, String number) {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        if (number != null) {
            body.put("number", number);
        }
        return put("/salon/registration", body, owner);
    }

    private Object customerSees() {
        return field(ok(get("/salons/" + salon, asha)), "registration");
    }

    /** What the owner's Dashboard says. */
    private boolean asked() {
        return (Boolean) field(ok(get("/salon/dashboard", owner)), "registrationWaiting");
    }

    private static Map<String, Object> line(String paper, String number) {
        Map<String, Object> out = new HashMap<>();
        out.put("paper", paper);
        out.put("number", number);
        return out;
    }

    private void live(UUID shop) {
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true WHERE id = ?", shop);
    }

    private long shopVersion() {
        Long v = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
        return v == null ? 0 : v;
    }

    private UUID boss() {
        UUID id = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", id);
        return id;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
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
