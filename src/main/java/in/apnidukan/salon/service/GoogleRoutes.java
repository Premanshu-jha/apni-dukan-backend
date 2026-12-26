package in.apnidukan.salon.service;

import in.apnidukan.common.http.WholeAnswer;
import in.apnidukan.salon.api.DirectionsViews.Mode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Asks Google's Routes API for one way: POST https://routes.googleapis.com/directions/v2:computeRoutes, with only the fields we show, so
 * without anything that costs more. The two points and nothing else: no name, number, account or booking. At most 2 s to connect
 * and 4 s for the whole answer, no retry: somebody is waiting, with the address already on the screen.
 *
 * <p>No point, way, address or key reaches a log or an error: only Google's HTTP status, or an exception's class.
 */
class GoogleRoutes {

    static final URI GOOGLE = URI.create("https://routes.googleapis.com/directions/v2:computeRoutes");
    static final String FIELDS = "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline,routes.warnings";
    private static final Duration CONNECT_WITHIN = Duration.ofSeconds(2);
    private static final Duration ANSWER_WITHIN = Duration.ofSeconds(4);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(GoogleRoutes.class);

    record Route(int metres, int seconds, String line, List<String> warnings) {
    }

    /** It didn't answer, or not with something we can use. */
    static final class NoAnswer extends Exception {
        private static final long serialVersionUID = 1L;

        NoAnswer() {
            super("Google Routes gave no answer");
        }
    }

    private final String key;
    private final URI endpoint;
    private final Duration within;
    private final HttpClient http;

    GoogleRoutes(String key, URI endpoint) {
        this(key, endpoint, ANSWER_WITHIN);
    }

    GoogleRoutes(String key, URI endpoint, Duration within) {
        this.key = key;
        this.endpoint = endpoint;
        this.within = within;
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_WITHIN).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** Empty: Google knows no way. @param language of its warnings; null: English */
    Optional<Route> find(double fromLat, double fromLng, double toLat, double toLng, Mode mode, String language) throws NoAnswer {
        Map<String, Object> ask = Map.of("origin", point(fromLat, fromLng), "destination", point(toLat, toLng), "travelMode", mode.name(),
                "units", "METRIC", "regionCode", "IN", "languageCode", language == null ? "en" : language);
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(within).header("Content-Type", "application/json")
                .header("X-Goog-Api-Key", key).header("X-Goog-FieldMask", FIELDS)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(ask))).build();
        HttpResponse<String> answer;
        try {
            answer = WholeAnswer.of(http, request, within);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoAnswer();
        } catch (IOException e) {
            log.error("Google Routes didn't answer: {}", e.getClass().getSimpleName());
            throw new NoAnswer();
        }
        if (answer.statusCode() != 200) {
            log.error("Google Routes answered HTTP {}", answer.statusCode());
            throw new NoAnswer();
        }
        return read(answer.body());
    }

    private static Map<String, Object> point(double lat, double lng) {
        return Map.of("location", Map.of("latLng", Map.of("latitude", lat, "longitude", lng)));
    }

    static Optional<Route> read(String body) throws NoAnswer {
        try {
            JsonNode routes = JSON.readTree(body).path("routes");
            if (routes.isEmpty()) {
                return Optional.empty();
            }
            JsonNode first = routes.path(0);
            String line = first.path("polyline").path("encodedPolyline").asString("");
            String duration = first.path("duration").asString("");
            if (line.isEmpty() || !duration.matches("[0-9]{1,9}(\\.[0-9]{1,9})?s")) {
                log.error("Google Routes sent an answer without a way");
                throw new NoAnswer();
            }
            List<String> warnings = new ArrayList<>();
            for (JsonNode w : first.path("warnings")) {
                if (!w.asString("").isBlank()) {
                    warnings.add(w.asString(""));
                }
            }
            // Google leaves a distance of 0 out
            return Optional.of(new Route(first.path("distanceMeters").asInt(0),
                    (int) Math.round(Double.parseDouble(duration.substring(0, duration.length() - 1))), line, List.copyOf(warnings)));
        } catch (JacksonException e) {
            log.error("Google Routes sent an answer that can't be read");
            throw new NoAnswer();
        }
    }
}
