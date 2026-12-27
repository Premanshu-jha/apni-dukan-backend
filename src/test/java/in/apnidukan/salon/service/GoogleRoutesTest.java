package in.apnidukan.salon.service;

import com.sun.net.httpserver.HttpServer;
import in.apnidukan.salon.api.DirectionsViews.Mode;
import in.apnidukan.salon.service.GoogleRoutes.NoAnswer;
import in.apnidukan.salon.service.GoogleRoutes.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What Google is asked and how its answers are read, against a local fake. */
class GoogleRoutesTest {

    static final String FOUND = "{\"routes\":[{\"distanceMeters\":1240,\"duration\":\"372s\",\"polyline\":{\"encodedPolyline\":\"abc_XY\"},"
            + "\"warnings\":[\"Use caution\",\" \"]}]}";

    private HttpServer google;
    private volatile String asked;
    private volatile String key;
    private volatile String fields;
    private volatile int status = 200;
    private volatile String answer = FOUND;
    private volatile long pause;

    @BeforeEach
    void start() throws IOException {
        google = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        google.createContext("/", x -> {
            asked = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            key = x.getRequestHeaders().getFirst("X-Goog-Api-Key");
            fields = x.getRequestHeaders().getFirst("X-Goog-FieldMask");
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, out.length);
            x.getResponseBody().write(out);
            x.close();
        });
        google.start();
    }

    @AfterEach
    void stop() {
        google.stop(0);
    }

    private GoogleRoutes routes() {
        return new GoogleRoutes("fake-key", URI.create("http://127.0.0.1:" + google.getAddress().getPort() + "/"), Duration.ofMillis(700));
    }

    private Route ask() throws NoAnswer {
        return routes().find(17.45, 78.5, 17.46, 78.51, Mode.TWO_WHEELER, "te").orElseThrow();
    }

    @Test
    void asksForTheFourFieldsWithTheTwoPointsAndNothingElse() throws Exception {
        assertThat(ask()).isEqualTo(new Route(1240, 372, "abc_XY", List.of("Use caution")));
        assertThat(key).isEqualTo("fake-key");
        assertThat(fields).isEqualTo("routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline,routes.warnings");
        assertThat(asked).contains("\"travelMode\":\"TWO_WHEELER\"", "\"languageCode\":\"te\"", "17.45", "78.51")
                .doesNotContain("routingPreference", "fake-key");
    }

    @Test
    void anAnswerWithoutAWayIsNoWay() throws Exception {
        answer = "{}";
        assertThat(routes().find(17.45, 78.5, 17.46, 78.51, Mode.WALK, null)).isEmpty();
        assertThat(asked).contains("\"languageCode\":\"en\"");
    }

    @Test
    void everythingElseIsNoAnswer() {
        status = 403;
        assertThatThrownBy(this::ask).isInstanceOf(NoAnswer.class);
        status = 200;
        for (String odd : new String[] {"<html>", "{\"routes\":[{}]}", "{\"routes\":[{\"duration\":\"soon\",\"polyline\":{\"encodedPolyline\":\"a\"}}]}"}) {
            answer = odd;
            assertThatThrownBy(this::ask).as(odd).isInstanceOf(NoAnswer.class);
        }
        answer = FOUND;
        pause = 3_000;
        long began = System.nanoTime();
        assertThatThrownBy(this::ask).isInstanceOf(NoAnswer.class);
        assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofMillis(2_500));
    }

    @Test
    void distanceAndDirection() {
        assertThat(Directions.metres(17.45, 78.5, 17.46, 78.5)).isBetween(1_110.0, 1_114.0);
        assertThat(Directions.bearing(17.45, 78.5, 17.46, 78.5)).isZero();
        assertThat(Directions.bearing(17.45, 78.5, 17.45, 78.51)).isEqualTo(90);
        assertThat(Directions.bearing(17.45, 78.5, 17.44, 78.5)).isEqualTo(180);
        assertThat(Directions.bearing(17.45, 78.5, 17.45, 78.49)).isEqualTo(270);
    }
}
