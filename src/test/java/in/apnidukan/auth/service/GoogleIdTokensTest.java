package in.apnidukan.auth.service;

import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A token while Google's keys can't be read (the rest, with keys, is in GoogleEmailIntegrationTest). */
class GoogleIdTokensTest {

    private static final Instant NOW = Instant.parse("2026-12-19T06:30:00Z");

    private final GoogleIdTokens tokens = new GoogleIdTokens("ours.apps.googleusercontent.test",
            "http://127.0.0.1:1/certs", Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void aRealLookingTokenIsTryAgainWhileNoKeyIsKnown() throws NoSuchAlgorithmException {
        String token = Jwts.builder().header().keyId("k1").and().issuer("https://accounts.google.com")
                .expiration(Date.from(NOW.plusSeconds(600)))
                .signWith(KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate(), Jwts.SIG.RS256).compact();
        assertThatThrownBy(() -> tokens.read(token)).isInstanceOf(GoogleIdTokens.Unavailable.class);
    }

    @Test
    void whatIsNoTokenIsRefusedWithoutAskingForAKey() {
        assertThat(tokens.read("abc")).isEmpty();
        assertThat(tokens.read("a.b.c")).isEmpty();
        assertThat(tokens.read("")).isEmpty();
    }
}
