package in.apnidukan.auth.service;

import in.apnidukan.common.google.GoogleKeys;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.LocatorAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.Key;
import java.time.Clock;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The ID token "Continue with Google" gives an app, for the email it proves. It counts only when its alg is RS256 and
 * its signature checks against one of Google's keys, its issuer is Google, its audience is one of our client ids
 * (GOOGLE_SIGN_IN_CLIENT_IDS: none set, the whole step is off), it has not run out by the app's clock (60 seconds'
 * skew), and Google says the email is verified. The token, the email and why one was refused are never logged with each
 * other: only a refused token's kind of failure is given to the caller, who tells nobody.
 */
@Component
public class GoogleIdTokens {

    private static final Set<String> ISSUERS = Set.of("accounts.google.com", "https://accounts.google.com");
    /** Longer than any Google sends (about 1,200 characters): nothing bigger is even parsed. */
    static final int MAX_LENGTH = 4096;

    private final Set<String> clientIds;
    private final GoogleKeys keys;
    private final Clock clock;

    /** What a token proves. @param ours Google is the authority for this address: a gmail.com one, or a Workspace's */
    public record Proven(String email, String nonce, boolean ours) {
    }

    /** Google's keys couldn't be read, so nothing can be said of the token: try again. */
    public static final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unavailable() {
            super("Google's keys aren't known yet");
        }
    }

    public GoogleIdTokens(@Value("${app.google-sign-in.client-ids:}") String clientIds,
                          @Value("${app.google-sign-in.certs-url:" + GoogleKeys.URL + "}") String certsUrl,
                          Clock clock) {
        this.clientIds = Arrays.stream(clientIds.split(",", -1)).map(String::strip).filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.keys = new GoogleKeys(certsUrl, clock);
        this.clock = clock;
    }

    /** Whether "Continue with Google" is set up on this server. */
    public boolean configured() {
        return !clientIds.isEmpty();
    }

    /** What this token proves; empty when any check fails. */
    public Optional<Proven> read(String token) {
        if (!configured() || token == null || token.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        try {
            Claims c = Jwts.parser()
                    .keyLocator(new LocatorAdapter<Key>() {
                        @Override
                        protected Key locate(JwsHeader header) {
                            // RS256 only, before any key is looked at (never none, or HS256 with a public key's bytes)
                            if (!"RS256".equals(header.getAlgorithm())) {
                                throw new io.jsonwebtoken.security.SecurityException("Not RS256");
                            }
                            try {
                                return keys.key(header.getKeyId());
                            } catch (JwtException unknownKey) {
                                if (!keys.known()) {
                                    throw new Unavailable();   // Google didn't answer: not the token's fault
                                }
                                throw unknownKey;
                            }
                        }
                    })
                    .clock(() -> Date.from(clock.instant()))
                    .clockSkewSeconds(60)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            String email = c.get("email", String.class);
            String nonce = c.get("nonce", String.class);
            if (!ISSUERS.contains(c.getIssuer()) || c.getAudience() == null
                    || c.getAudience().stream().noneMatch(clientIds::contains) || c.getExpiration() == null
                    || !Boolean.TRUE.equals(c.get("email_verified", Boolean.class))
                    || email == null || email.isBlank() || nonce == null || nonce.isBlank()) {
                return Optional.empty();
            }
            // Another company's address on a Google account was checked by Google once; whose it is now, only a code
            // sent there can say (Google's own advice: rely on email_verified for gmail.com and for a Workspace, hd)
            String domain = c.get("hd", String.class);
            boolean ours = email.toLowerCase(Locale.ROOT).endsWith("@gmail.com")
                    || (domain != null && !domain.isBlank());
            return Optional.of(new Proven(email, nonce, ours));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();   // also a text that isn't a token, before any key was ever needed
        }
    }
}
