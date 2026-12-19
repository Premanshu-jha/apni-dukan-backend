package in.apnidukan.shops.service;

import in.apnidukan.common.google.GoogleKeys;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.LocatorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.security.Key;
import java.time.Clock;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Imran's F3: Google Cloud Pub/Sub's push with OIDC authentication, for Google Play's real-time notifications. The
 * push carries {@code Authorization: Bearer <Google-signed ID token>}; it counts only when:
 * <ul>
 *   <li>its header's alg is RS256 (nothing else, whatever jjwt itself would take), and its signature checks against
 *       one of Google's keys (https://www.googleapis.com/oauth2/v3/certs, cached an hour, read again at once for a
 *       key id not seen, at most once a minute; while one server thread reads them, a push with a key id not known is
 *       refused at once, never waiting; an answer with no keys keeps the ones known);</li>
 *   <li>{@code iss} is accounts.google.com or https://accounts.google.com;</li>
 *   <li>{@code aud} is GOOGLE_PLAY_PUSH_AUDIENCE;</li>
 *   <li>{@code email} is GOOGLE_PLAY_PUSH_SERVICE_ACCOUNT and {@code email_verified} is true;</li>
 *   <li>{@code exp} is there and still ahead by the app's clock, 60 seconds' skew allowed (jjwt's check).</li>
 * </ul>
 * Imran's re-check 4: refused pushes are counted and logged once a minute (one WARN with the count and reasons),
 * not one WARN each.
 * The signature and expiry are checked by jjwt (io.jsonwebtoken:jjwt-api/-impl/-jackson 0.13.0, already the app's
 * sign-in library); Google's keys come from GoogleKeys.
 */
@Component
public class GooglePushTokens {

    private static final Logger log = LoggerFactory.getLogger(GooglePushTokens.class);
    private static final Set<String> ISSUERS = Set.of("accounts.google.com", "https://accounts.google.com");

    private final String audience;
    private final String serviceAccount;
    private final GoogleKeys keys;
    private final Clock clock;
    private final Map<String, LongAdder> refused = new ConcurrentHashMap<>();

    public GooglePushTokens(@Value("${app.google-play.push-audience:}") String audience,
                            @Value("${app.google-play.push-service-account:}") String serviceAccount,
                            @Value("${app.google-play.push-certs-url:https://www.googleapis.com/oauth2/v3/certs}")
                            String certsUrl, Clock clock) {
        this.audience = audience == null ? "" : audience.strip();
        this.serviceAccount = serviceAccount == null ? "" : serviceAccount.strip();
        this.keys = new GoogleKeys(certsUrl, clock);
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
                            // Google signs these with RS256 only: any other alg (none, HS256 with a public key's
                            // bytes as its secret, another RSA or EC one) is refused before any key is looked at
                            if (!"RS256".equals(header.getAlgorithm())) {
                                throw new io.jsonwebtoken.security.SecurityException("Not RS256");
                            }
                            return keys.key(header.getKeyId());
                        }
                    })
                    .clock(() -> Date.from(clock.instant()))
                    .clockSkewSeconds(60)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            // jjwt checks exp when there is one (with the skew above); a token without one is refused here
            boolean ok = ISSUERS.contains(c.getIssuer())
                    && c.getAudience() != null && c.getAudience().contains(audience)
                    && serviceAccount.equals(c.get("email", String.class))
                    && Boolean.TRUE.equals(c.get("email_verified", Boolean.class))
                    && c.getExpiration() != null;
            if (!ok) {
                count("another audience, account or issuer");
            }
            return ok;
        } catch (JwtException | IllegalArgumentException e) {
            count(e.getClass().getSimpleName());
            return false;
        }
    }

    private void count(String why) {
        refused.computeIfAbsent(why, w -> new LongAdder()).increment();
    }

    /** Once a minute: the pushes refused since, one WARN (none when there were none). */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void logRefused() {
        Map<String, Long> last = new TreeMap<>();
        refused.forEach((why, n) -> {
            long k = n.sumThenReset();
            if (k > 0) {
                last.put(why, k);
            }
        });
        if (!last.isEmpty()) {
            log.warn("Google Play pushes refused in the last minute: {} ({})",
                    last.values().stream().mapToLong(Long::longValue).sum(), last);
        }
    }
}
