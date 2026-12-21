package in.apnidukan.common.google;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The public keys Google signs its ID tokens with (its JWK set, RSA n and e): cached an hour, read again at once for a
 * key id not seen, at most once a minute. While one server thread reads them, a token with a key id not known is
 * refused at once, never waiting; an answer with no keys keeps the ones known. Used for Pub/Sub's pushes
 * (GooglePushTokens) and "Continue with Google" (GoogleIdTokens).
 */
public final class GoogleKeys {

    /** Where Google publishes them. */
    public static final String URL = "https://www.googleapis.com/oauth2/v3/certs";

    private static final Logger log = LoggerFactory.getLogger(GoogleKeys.class);
    static final Duration KEYS_KEPT = Duration.ofHours(1);
    static final Duration REFETCH_AT_MOST = Duration.ofMinutes(1);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI certs;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private volatile Map<String, PublicKey> keys = Map.of();
    private volatile Instant fetchedAt = Instant.EPOCH;
    private final ReentrantLock fetching = new ReentrantLock();

    public GoogleKeys(String certsUrl, Clock clock) {
        this.certs = URI.create(certsUrl);
        this.clock = clock;
    }

    /** Whether any key is known: false only when Google hasn't answered since this server started. */
    public boolean known() {
        return !keys.isEmpty();
    }

    /** Google's key with this id; read again when it isn't known (a rotation), at most once a minute. */
    public Key key(String keyId) {
        Instant now = clock.instant();
        Map<String, PublicKey> known = keys;
        if (keyId != null && known.containsKey(keyId) && now.isBefore(fetchedAt.plus(KEYS_KEPT))) {
            return known.get(keyId);
        }
        if (now.isAfter(fetchedAt.plus(REFETCH_AT_MOST)) || !now.isBefore(fetchedAt.plus(KEYS_KEPT))) {
            // One thread reads Google's keys; any other meanwhile goes on with the keys known (an unknown key id is
            // refused at once: Pub/Sub sends it again), so a slow certs answer never holds up request threads
            if (fetching.tryLock()) {
                try {
                    if (now.isAfter(fetchedAt.plus(REFETCH_AT_MOST)) || !now.isBefore(fetchedAt.plus(KEYS_KEPT))) {
                        keys = fetch();
                        fetchedAt = now;
                    }
                } finally {
                    fetching.unlock();
                }
            }
        }
        PublicKey k = keyId == null ? null : keys.get(keyId);
        if (k == null) {
            throw new io.jsonwebtoken.security.SecurityException("Not one of Google's keys");
        }
        return k;
    }

    private Map<String, PublicKey> fetch() {
        try {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(certs).timeout(Duration.ofSeconds(5))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() != 200) {
                log.warn("Google's certs answered HTTP {}", answer.statusCode());
                return keys;
            }
            Map<String, PublicKey> out = new HashMap<>();
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            for (JsonNode k : JSON.readTree(answer.body()).path("keys")) {
                if (!"RSA".equals(k.path("kty").asString("")) || k.path("kid").asString("").isEmpty()) {
                    continue;
                }
                BigInteger n = new BigInteger(1, Base64.getUrlDecoder().decode(k.path("n").asString("")));
                BigInteger e = new BigInteger(1, Base64.getUrlDecoder().decode(k.path("e").asString("")));
                out.put(k.path("kid").asString(""), rsa.generatePublic(new RSAPublicKeySpec(n, e)));
            }
            if (out.isEmpty()) {
                log.warn("Google's certs answered with no RSA keys: the ones known are kept");
                return keys;
            }
            return Map.copyOf(out);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            log.warn("Couldn't read Google's certs: {}", e.getClass().getSimpleName());
            return keys;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return keys;
        }
    }
}
