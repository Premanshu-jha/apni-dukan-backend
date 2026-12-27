package in.apnidukan.salon;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Directions inside the app, against a local fake of Google's Routes API: 4 ways on foot and 40 by two-wheeler a day for everybody. */
@ExtendWith(OutputCaptureExtension.class)
class DirectionsIntegrationTest extends SalonPageTestBase {

    private static final String WAY = "{\"routes\":[{\"distanceMeters\":1240,\"duration\":\"372s\",\"polyline\":{\"encodedPolyline\":"
            + "\"secretLineXYZ\"},\"warnings\":[\"Use caution\"]}]}";
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static volatile String answer = WAY;
    private static volatile int status = 200;
    private static volatile String asked = "";
    private static final HttpServer GOOGLE = google();

    private static HttpServer google() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/", x -> {
                CALLS.incrementAndGet();
                asked = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                byte[] out = answer.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(status, out.length);
                x.getResponseBody().write(out);
                x.close();
            });
            s.start();
            return s;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void directions(DynamicPropertyRegistry registry) {
        registry.add("app.directions.google-key", () -> "fake-routes-key");
        registry.add("app.directions.google-url", () -> "http://127.0.0.1:" + GOOGLE.getAddress().getPort() + "/");
        registry.add("app.directions.walks-per-day", () -> "4");
        registry.add("app.directions.two-wheelers-per-day", () -> "40");
    }

    @AfterAll
    static void stop() {
        GOOGLE.stop(0);
    }

    private double lat;
    private double lng;

    @BeforeEach
    void there() {
        Map<String, Object> at = jdbc.queryForMap("SELECT latitude, longitude FROM shops WHERE id = ?", salon);
        lat = ((Number) at.get("latitude")).doubleValue();
        lng = ((Number) at.get("longitude")).doubleValue();
        CALLS.set(0);
        answer = WAY;
        status = 200;
    }

    /** From so many degrees south of it: 0.01 is 1.1 km. */
    private Reply way(double south, UUID who) {
        return post("/directions", map("fromLat", lat - south, "fromLng", lng, "salonId", salon), who);
    }

    private void yes(UUID who) {
        ok(put("/me/directions", map("allowed", true), who));
    }

    @Test
    void theWayWithTheYesAndNothingOfItIsKeptOrLogged(CapturedOutput out) {
        assertThat(field(ok(get("/me/directions", asha)), "allowed")).isEqualTo(false);
        assertThat(way(0.012345, asha).code()).isEqualTo("DIRECTIONS_YES_NEEDED");
        assertThat(CALLS.get()).isZero();
        yes(asha);
        Object said = ok(put("/me/directions", map("allowed", true), asha));
        assertThat(field(said, "since")).isEqualTo("2026-12-30T06:30:00Z");

        Object w = ok(way(0.012345, asha));
        assertThat(field(w, "mode")).isEqualTo("TWO_WHEELER");
        assertThat(field(w, "metres")).isEqualTo(1240);
        assertThat(field(w, "seconds")).isEqualTo(372);
        assertThat(field(w, "line")).isEqualTo("secretLineXYZ");
        assertThat(field(w, "warnings")).isEqualTo(List.of("Use caution"));
        assertThat((Integer) field(w, "straightMetres")).isBetween(1_365, 1_380);
        assertThat(field(w, "bearing")).isEqualTo(0);
        assertThat(asked).contains("TWO_WHEELER").doesNotContain(asha.toString(), salon.toString(), phone(asha), "New Look", "Test person");
        assertThat(field(ok(way(0.005, asha)), "mode")).isEqualTo("WALK");

        String from = Double.toString(lat - 0.012345).substring(0, 7);
        for (String key : redis.keys("*")) {
            assertThat(key).doesNotContain(from);
            if (key.startsWith("rl:")) {
                assertThat(redis.opsForValue().get(key)).matches("[0-9]+");
            }
        }
        assertThat(redis.keys("*")).noneMatch(k -> k.contains("secretLine"));
        assertThat(out.getAll()).doesNotContain("secretLineXYZ", from, "fake-routes-key");

        ok(put("/me/directions", map("allowed", false), asha));
        assertThat(way(0.01, asha).code()).isEqualTo("DIRECTIONS_YES_NEEDED");
        assertThat(count("directions_yes")).isZero();
        assertThat(way(0.01, ravi()).code()).as("one's yes is nobody else's").isEqualTo("DIRECTIONS_YES_NEEDED");
    }

    private UUID ravi() {
        UUID other = person();
        yes(asha);
        return other;
    }

    @Test
    void whatGoesWrongHasItsOwnAnswer(CapturedOutput out) {
        yes(asha);
        answer = "{}";
        Reply none = way(0.01, asha);
        assertThat(none.status()).isEqualTo(409);
        assertThat(none.code()).isEqualTo("NO_ROUTE");
        int before = CALLS.get();
        assertThat(way(2, asha).code()).as("200 km").isEqualTo("NO_ROUTE");
        assertThat(CALLS.get()).isEqualTo(before);
        status = 403;
        answer = "{\"error\":{\"message\":\"fake-routes-key isn't allowed\"}}";
        Reply down = way(0.01, asha);
        assertThat(down.status()).isEqualTo(503);
        assertThat(down.code()).isEqualTo("DIRECTIONS_UNAVAILABLE");
        assertThat(down.text() + out.getAll()).doesNotContain("fake-routes-key");
        assertThat(post("/directions", map("fromLat", 51.5, "fromLng", -0.1, "salonId", salon), asha).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(post("/directions", map("fromLat", lat, "fromLng", lng, "salonId", UUID.randomUUID()), asha).code())
                .isEqualTo("SALON_NOT_FOUND");
        jdbc.update("UPDATE shops SET status = 'PENDING_VISIT' WHERE id = ?", salon);
        assertThat(way(0.01, asha).code()).isEqualTo("SALON_NOT_FOUND");
    }

    @Test
    void tenADayForAPerson() {
        yes(asha);
        for (int i = 0; i < 10; i++) {
            ok(way(0.01, asha));
        }
        Reply over = way(0.01, asha);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.code()).isEqualTo("DIRECTIONS_LIMIT");
        assertThat(CALLS.get()).isEqualTo(10);
        UUID other = person();
        yes(other);
        ok(way(0.01, other));
    }

    @Test
    void theDaysCapHoldsForManyAtOnceAndARefusalUsesNothingUp() throws Exception {
        List<UUID> people = java.util.stream.IntStream.range(0, 10).mapToObj(i -> person()).toList();
        people.forEach(this::yes);
        people.forEach(this::comesToday);
        List<Integer> answers = people.parallelStream().map(p -> way(0.005, p).status()).toList();
        assertThat(answers.stream().filter(s -> s == 200).count()).isEqualTo(4);
        assertThat(answers.stream().filter(s -> s == 429).count()).isEqualTo(6);
        assertThat(CALLS.get()).as("asked of Google").isEqualTo(4);
        assertThat(redis.keys("rl:directions-user:*").stream().mapToInt(k -> Integer.parseInt(redis.opsForValue().get(k))).sum()).isEqualTo(4);
        ok(way(0.01, people.get(0)));   // the other kind goes on
    }

    /** Nikhil's S8: a few accounts can't take the way from everybody who must find their salon now. */
    @Test
    void halfOfTheDaysWaysAreForWhoComesToday() {
        for (int i = 0; i < 2; i++) {
            UUID looking = person();
            yes(looking);
            ok(way(0.005, looking));
        }
        yes(asha);
        Reply over = way(0.005, asha);
        assertThat(over.code()).isEqualTo("DIRECTIONS_LIMIT");
        comesToday(asha);
        ok(way(0.005, asha));
        ok(way(0.005, asha));
        assertThat(way(0.005, asha).code()).as("the whole day's are used").isEqualTo("DIRECTIONS_LIMIT");
        assertThat(CALLS.get()).isEqualTo(4);
    }

    private int booked;

    private void comesToday(UUID who) {
        java.sql.Timestamp start = java.sql.Timestamp.from(NOW.plusSeconds(3_600 + 1_800L * booked));
        jdbc.update("INSERT INTO appointments (id, booking_no, shop_id, staff_id, customer_id, kind, status, starts_at, ends_at, start_code, "
                + "created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'BOOKING', 'CONFIRMED', ?, ?::timestamptz + interval '30 minutes', "
                + "'1234', ?, now(), now())", UUID.randomUUID(), "D%06d".formatted(++booked), salon, lakshmi, who, start, start, who);
    }
}
