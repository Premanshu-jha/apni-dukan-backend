package in.apnidukan.salon;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.salon.domain.CardFacts;
import in.apnidukan.salon.domain.CardFacts.Level;
import in.apnidukan.salon.domain.CardFacts.Part;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.service.CardChecker;
import in.apnidukan.salon.service.PageCheckJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the tests of a salon's page share: one application with a fake AI and a clock, and "New Look", a live unisex salon in
 * Hyderabad with a haircut (₹200), a facial (₹900) and Lakshmi and Ravi, who do both, every day from 9 to 9. "Now" is Wednesday
 * 30 Dec 2026, 12:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, SalonPageTestBase.Fakes.class})
abstract class SalonPageTestBase {

    static final Instant NOW = Instant.parse("2026-12-30T06:30:00Z");
    static final TestClock CLOCK = new TestClock(NOW);

    /** What the AI was asked. */
    record Asked(boolean second, boolean picture, String words) {
    }

    static final List<Asked> ASKED = new CopyOnWriteArrayList<>();
    static volatile Function<Asked, CardFacts> ai;

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }

        @Bean
        CardChecker fakeAi() {
            return (second, picture, words) -> {
                Asked asked = new Asked(second, picture != null, words);
                ASKED.add(asked);
                return new CardChecker.Report(ai.apply(asked), 1_000, 100);
            };
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.card-check.on", () -> "true");
        registry.add("app.card-check.usd-per-day", () -> "5");
        registry.add("app.policy.public-number-version", () -> "2026-12-28");
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired PageCheckJob checks;

    RestClient http;
    UUID owner;
    UUID salon;
    UUID haircut;
    UUID facial;
    UUID lakshmi;
    UUID ravi;
    UUID asha;
    UUID support;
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
        ASKED.clear();
        ai = SalonPageTestBase::fine;
        phones = 0;
        owner = person();
        salon = UUID.randomUUID();
        TestData.salon(jdbc, salon, owner);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = 'New Look', category = 'UNISEX_SALON' "
                + "WHERE id = ?", salon);
        for (int day = 1; day <= 7; day++) {
            jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) "
                    + "VALUES (?, ?, ?, 540, 1260, now())", UUID.randomUUID(), salon, day);
        }
        haircut = service(salon, "Haircut", 20_000, 0);
        facial = service(salon, "Facial", 90_000, 1);
        lakshmi = staff(salon, "Lakshmi", haircut, facial);
        ravi = staff(salon, "Ravi", haircut, facial);
        asha = person();
        support = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT', name = 'Meena' WHERE id = ?", support);
    }

    UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "98480%05d".formatted(++phones));
        return id;
    }

    UUID service(UUID shop, String name, long paise, int order) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, "
                + "version, created_at, updated_at) VALUES (?, ?, ?, 30, ?, false, true, ?, 0, now(), now())", id, shop, name, paise, order);
        return id;
    }

    /** Works every day from 9 to 9; the one added first is the oldest. */
    UUID staff(UUID shop, String name, UUID... does) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                + "VALUES (?, ?, ?, true, 0, clock_timestamp(), now())", id, shop, name);
        for (UUID service : does) {
            jdbc.update("INSERT INTO staff_services (id, shop_id, staff_id, service_id) VALUES (?, ?, ?, ?)", UUID.randomUUID(), shop, id,
                    service);
        }
        for (int day = 1; day <= 7; day++) {
            jdbc.update("INSERT INTO staff_hours (id, staff_id, weekday, start_min, end_min) VALUES (?, ?, ?, 540, 1260)",
                    UUID.randomUUID(), id, day);
        }
        return id;
    }

    /** This person agreed to this version of the partner app's policy. */
    void agree(UUID who, String version) {
        jdbc.update("INSERT INTO policy_consents (user_id, side, version, adult, accepted_at, ip) VALUES (?, 'PARTNER', ?, true, now(), "
                + "'1.2.3.4') ON CONFLICT DO NOTHING", who, version);
    }

    String phone(UUID who) {
        return jdbc.queryForObject("SELECT phone FROM users WHERE id = ?", String.class, who);
    }

    // ---------- the AI's answers ----------

    static CardFacts fine(Asked asked) {
        return new CardFacts(asked.picture() ? Part.clear(CardPart.PICTURE) : null,
                asked.words() == null ? null : Part.clear(CardPart.WORDS));
    }

    static CardFacts found(CardPart part, CardRefusal what, Level level) {
        Map<CardRefusal, Level> all = new EnumMap<>(Part.clear(part).found());
        all.put(what, level);
        Part p = new Part(all, Level.NO, Level.NO, Level.NO, List.of(), "");
        return part == CardPart.PICTURE ? new CardFacts(p, null) : new CardFacts(null, p);
    }

    // ---------- calls ----------

    record Reply(int status, Object body, String text) {
        String code() {
            return String.valueOf(field(body, "code"));
        }

        Object details() {
            return field(body, "details");
        }
    }

    static Object ok(Reply r) {
        assertThat(r.status()).as(r.text()).isBetween(200, 204);
        return r.body();
    }

    static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    /** What this person was told, the first first: "TYPE|title|body". */
    List<String> told(UUID who) {
        return jdbc.queryForList("SELECT type || '|' || title || '|' || body FROM notification_jobs WHERE user_id = ? AND channel = "
                + "'PUSH' ORDER BY send_at, type", String.class, who);
    }

    /** Both at the same moment. */
    static List<Reply> together(Callable<Reply> a, Callable<Reply> b) throws Exception {
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<Reply> x = two.submit(a);
            Future<Reply> y = two.submit(b);
            return List.of(x.get(), y.get());
        } finally {
            two.shutdownNow();
        }
    }

    Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who);
    }

    Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who);
    }

    Reply call(HttpMethod method, String path, Object body, UUID who) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> h.setBearerAuth(token(who)));
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    Reply upload(String purpose, UUID who, byte[] bytes) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("purpose", purpose);
        form.add("file", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return "photo.jpg";
            }
        });
        return http.post().uri("/files").headers(h -> h.setBearerAuth(token(who))).contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .exchange((rq, res) -> read(res));
    }

    /** As the app's own token: with the salon, for who works in one (files are a shop's). */
    String token(UUID who) {
        boolean admin = !"NONE".equals(jdbc.queryForObject("SELECT admin_role FROM users WHERE id = ?", String.class, who));
        Map<String, Object> in = jdbc.queryForList("SELECT shop_id, role FROM shop_members WHERE user_id = ?", who).stream()
                .findFirst().orElse(Map.of());
        return jwt.issue(new AuthPrincipal(who, (UUID) in.get("shop_id"), (String) in.get("role"), admin),
                sessions.currentGeneration(who)).token();
    }

    static Reply read(org.springframework.http.client.ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        return new Reply(status, text.isBlank() ? Map.of() : JSON.readValue(text, Object.class), text);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();
}
