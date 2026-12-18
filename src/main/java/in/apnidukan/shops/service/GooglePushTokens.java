package in.apnidukan.shops.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.LocatorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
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
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Imran's F3: Google Cloud Pub/Sub's push with OIDC authentication, for Google Play's real-time notifications. The
 * push carries {@code Authorization: Bearer <Google-signed ID token>}; it counts only when:
 * <ul>
 *   <li>its RS256 signature checks against one of Google's keys (https://www.googleapis.com/oauth2/v3/certs, cached
 *       an hour, read again at once for a key id not seen, at most once a minute);</li>
 *   <li>{@code iss} is accounts.google.com or https://accounts.google.com;</li>
 *   <li>{@code aud} is GOOGLE_PLAY_PUSH_AUDIENCE;</li>
 *   <li>{@code email} is GOOGLE_PLAY_PUSH_SERVICE_ACCOUNT and {@code email_verified} is true;</li>
 *   <li>{@code exp} is still ahead (by the app's clock).</li>
 * </ul>
 * The signature and expiry are checked by jjwt (io.jsonwebtoken:jjwt-api/-impl/-jackson 0.13.0, already the app's
 * sign-in library); Google's keys are read from its JWK set (RSA n and e) with the JDK.
 */
@Component
public class GooglePushTokens {

    private static final Logger log = LoggerFactory.getLogger(GooglePushTokens.class);
    private static final Set<String> ISSUERS = Set.of("accounts.google.com", "https://accounts.google.com");
    static final Duration KEYS_KEPT = Duration.ofHours(1);
    static final Duration REFETCH_AT_MOST = Duration.ofMinutes(1);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String audience;
    private final String serviceAccount;
    private final URI certs;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private volatile Map<String, PublicKey> keys = Map.of();
    private volatile Instant fetchedAt = Instant.EPOCH;

    public GooglePushTokens(@Value("${app.google-play.push-audience:}") String audience,
                            @Value("${app.google-play.push-service-account:}") String serviceAccount,
                            @Value("${app.google-play.push-certs-url:https://www.googleapis.com/oauth2/v3/certs}")
                            String certsUrl, Clock clock) {
        this.audience = audience == null ? "" : audience.strip();
        this.serviceAccount = serviceAccount == null ? "" : serviceAccount.strip();
        this.certs = URI.create(certsUrl);
        this.clock = clock;
    }

    /** Both GOOGLE_PLAY_PUSH_AUDIENCE and GOOGLE_PLAY_PUSH_SERVICE_ACCOUNT are set: OIDC pushes are checked. */
    public boolean configured() {
        return !audience.isEmpty() && !serviceAccount.isEmpty();
    }

    /** Whether this Authorization header is a push from our Pub/Sub subscription (see the class). */
    public boolean valid(String authorization) {
        if (!configured() || authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        String token = authorization.substring("Bearer ".length()).strip();
        try {
            Claims c = Jwts.parser()
                    .keyLocator(new LocatorAdapter<Key>() {
                        @Override
                        protected Key locate(JwsHeader header) {
                            return key(header.getKeyId());
                        }
                    })
                    .clock(() -> Date.from(clock.instant()))
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            boolean ok = ISSUERS.contains(c.getIssuer())
                    && c.getAudience() != null && c.getAudience().contains(audience)
                    && serviceAccount.equals(c.get("email", String.class))
                    && Boolean.TRUE.equals(c.get("email_verified", Boolean.class))
                    && c.getExpiration() != null && c.getExpiration().toInstant().isAfter(clock.instant());
            if (!ok) {
                log.warn("A Google Play push with a token for another audience, account or issuer: refused");
            }
            return ok;
        } catch (JwtException | IllegalArgumentException e) {
            log.warn("A Google Play push whose token didn't check: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /** Google's key with this id; read again when it isn't known (a rotation), at most once a minute. */
    private Key key(String keyId) {
        Instant now = clock.instant();
        Map<String, PublicKey> known = keys;
        if (keyId != null && known.containsKey(keyId) && now.isBefore(fetchedAt.plus(KEYS_KEPT))) {
            return known.get(keyId);
        }
        if (now.isAfter(fetchedAt.plus(REFETCH_AT_MOST)) || !now.isBefore(fetchedAt.plus(KEYS_KEPT))) {
            synchronized (this) {
                if (now.isAfter(fetchedAt.plus(REFETCH_AT_MOST)) || !now.isBefore(fetchedAt.plus(KEYS_KEPT))) {
                    keys = fetch();
                    fetchedAt = now;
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
