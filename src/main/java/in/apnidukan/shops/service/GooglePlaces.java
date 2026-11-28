package in.apnidukan.shops.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Asks Google Places (Text Search, the new API) whether a salon is on Google Maps: the salon's name searched near its
 * pin, POST https://places.googleapis.com/v1/places:searchText with a 500 m circle as the bias, asking only for each
 * place's name and location (X-Goog-FieldMask), the key in the X-Goog-Api-Key header (never in a URL or a log). The
 * same key as geocoding (GOOGLE_GEOCODING_KEY); the Places API (New) must be switched on for it.
 *
 * The answer is read cautiously ({@link #listing}): FOUND only for a place within {@link #FOUND_METRES} whose name
 * shares a word that is the salon's own (not "salon", "hair", "unisex"...); MISSING only when Google answered and no
 * place within {@link #NEAR_METRES} shares one; anything in between, or a name made only of common words, is UNSURE,
 * and nothing is said to the owner. A refusal, a non-200, an unreadable answer or a timeout is ERROR (asked again
 * later). Short timeouts (2 s to connect, 5 s in all): a background job asks, nobody waits on it.
 */
public class GooglePlaces {

    private static final Logger log = LoggerFactory.getLogger(GooglePlaces.class);
    public static final URI GOOGLE = URI.create("https://places.googleapis.com/v1/places:searchText");
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(5);
    /** A place with the salon's name this close to its pin is the salon. */
    static final double FOUND_METRES = 200;
    /** No place with the salon's name this close: it isn't on Google. Between the two: can't tell. */
    static final double NEAR_METRES = 600;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Words many salons' names share: they say nothing about which salon it is. */
    static final Set<String> COMMON = Set.of("salon", "saloon", "salons", "hair", "hairs", "unisex", "beauty",
            "parlour", "parlor", "spa", "studio", "studios", "the", "and", "n", "a", "of", "mens", "men", "man",
            "gents", "gent", "ladies", "lady", "family", "cut", "cuts", "cutting", "style", "styles", "stylist",
            "styling", "barber", "barbers", "barbershop", "shop", "care", "point", "zone", "centre", "center",
            "new", "best", "king", "kings", "s", "nd", "pvt", "ltd", "makeover", "grooming", "lounge", "hub",
            "club", "academy", "express", "sri", "shri", "shree", "sree", "da", "di", "ka", "ki", "ke");

    /** What Google's answer says. */
    public enum Listing { FOUND, MISSING, UNSURE, ERROR }

    private final String apiKey;
    private final URI endpoint;
    private final HttpClient http;

    /** @param endpoint {@link #GOOGLE}; a local fake in tests */
    public GooglePlaces(String apiKey, URI endpoint) {
        this.apiKey = apiKey;
        this.endpoint = endpoint;
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** Whether this salon is on Google Maps near (lat, lng). */
    public Listing check(String name, double lat, double lng) {
        if (distinctive(name).isEmpty()) {
            return Listing.UNSURE;   // "Hair Salon": any answer would be a guess
        }
        ObjectNode body = JSON.createObjectNode();
        body.put("textQuery", name);
        body.put("maxResultCount", 10);
        body.put("languageCode", "en");
        body.put("regionCode", "IN");
        ObjectNode circle = body.putObject("locationBias").putObject("circle");
        circle.putObject("center").put("latitude", lat).put("longitude", lng);
        circle.put("radius", NEAR_METRES);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(ANSWER_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Goog-Api-Key", apiKey)
                .header("X-Goog-FieldMask", "places.displayName,places.location")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        Optional<HttpResponse<String>> answer = send(request);
        if (answer.isEmpty()) {
            return Listing.ERROR;
        }
        if (answer.get().statusCode() != 200) {
            log.error("Google Places answered HTTP {}", answer.get().statusCode());
            return Listing.ERROR;
        }
        return listing(name, lat, lng, answer.get().body());
    }

    /** Google's answer for this salon (test entry point). */
    static Listing listing(String name, double lat, double lng, String body) {
        JsonNode root;
        try {
            root = JSON.readTree(body == null ? "" : body);
        } catch (JacksonException e) {
            log.error("Google Places sent an unreadable answer");
            return Listing.ERROR;
        }
        if (!root.isObject()) {
            return Listing.ERROR;
        }
        Set<String> ours = distinctive(name);
        double nearestSameName = Double.MAX_VALUE;
        JsonNode places = root.path("places");   // absent when Google found nothing
        for (int i = 0; i < places.size(); i++) {
            JsonNode p = places.path(i);
            JsonNode at = p.path("location");
            if (!at.path("latitude").isNumber() || !at.path("longitude").isNumber()) {
                continue;
            }
            Set<String> theirs = words(p.path("displayName").path("text").asString(""));
            if (theirs.stream().noneMatch(ours::contains)) {
                continue;
            }
            nearestSameName = Math.min(nearestSameName,
                    metres(lat, lng, at.path("latitude").asDouble(), at.path("longitude").asDouble()));
        }
        if (nearestSameName <= FOUND_METRES) {
            return Listing.FOUND;
        }
        if (nearestSameName <= NEAR_METRES) {
            return Listing.UNSURE;
        }
        // A name in Hindi, Telugu or another script can't be compared with Google's (often English) names: unsure,
        // never "not on Google" for a salon that may well be there
        return name.codePoints().anyMatch(c -> Character.isLetter(c) && c > 0x24F) ? Listing.UNSURE : Listing.MISSING;
    }

    /** The name's own words: lower case, letters and digits only, without the words salons share. */
    static Set<String> distinctive(String name) {
        return words(name).stream().filter(w -> !COMMON.contains(w) && w.length() > 1)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    /** The words of a name, lower case, with accents and the apostrophe's "s" ("Raju's" → "raju") dropped. */
    static Set<String> words(String name) {
        String plain = Normalizer.normalize(name == null ? "" : name, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("['’`]s\\b", "")
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .strip();
        List<String> out = new ArrayList<>(Arrays.asList(plain.split(" ")));
        out.removeIf(String::isEmpty);
        return new java.util.LinkedHashSet<>(out);
    }

    /** Metres between two points (haversine), plenty exact at a few hundred metres. */
    static double metres(double lat1, double lng1, double lat2, double lng2) {
        double r = 6_371_000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** The whole exchange within {@link #ANSWER_TIMEOUT}; empty (logged by class name only) when it fails. */
    private Optional<HttpResponse<String>> send(HttpRequest request) {
        CompletableFuture<HttpResponse<String>> call =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            return Optional.of(call.get(ANSWER_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            call.cancel(true);
            log.error("Google Places didn't answer within {} ms", ANSWER_TIMEOUT.toMillis());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.error("Could not reach Google Places: {}", cause.getClass().getSimpleName());
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
        }
        return Optional.empty();
    }
}
