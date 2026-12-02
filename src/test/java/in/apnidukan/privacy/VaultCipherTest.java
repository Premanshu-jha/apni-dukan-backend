package in.apnidukan.privacy;

import in.apnidukan.privacy.service.VaultCipher;
import org.junit.jupiter.api.Test;

import javax.crypto.AEADBadTagException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The locked copy's encryption: round trip, bound to its row, and the key rules. */
class VaultCipherTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void whatIsEncryptedComesBackOnlyForTheSameRow() throws Exception {
        VaultCipher cipher = new VaultCipher(KEY, true);
        byte[] sealed = cipher.encrypt("{\"phone\":\"9848012345\"}".getBytes(StandardCharsets.UTF_8),
                VaultCipher.context("USER", "u1", "ACCOUNT_DELETED"));
        assertThat(new String(sealed, StandardCharsets.UTF_8)).doesNotContain("9848012345");
        assertThat(new String(cipher.decrypt(sealed, VaultCipher.context("USER", "u1", "ACCOUNT_DELETED")),
                StandardCharsets.UTF_8)).isEqualTo("{\"phone\":\"9848012345\"}");
        // Moved to another person's row, it doesn't decrypt
        assertThatThrownBy(() -> cipher.decrypt(sealed, VaultCipher.context("USER", "u2", "ACCOUNT_DELETED")))
                .isInstanceOf(AEADBadTagException.class);
        // A fresh nonce each time: the same text never encrypts the same way twice
        assertThat(cipher.encrypt(new byte[] {1}, "c")).isNotEqualTo(cipher.encrypt(new byte[] {1}, "c"));
        assertThat(cipher.keyId()).hasSize(16);
    }

    @Test
    void productionNeedsARealKeyOf32Bytes() throws Exception {
        assertThatThrownBy(() -> new VaultCipher("", true)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PRIVACY_VAULT_KEY");
        assertThatThrownBy(() -> new VaultCipher("not base64!", false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new VaultCipher(Base64.getEncoder().encodeToString(new byte[16]), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("32 bytes");
        // The published development key, set by hand, is refused in production
        String dev = Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                .digest(VaultCipher.DEV_PHRASE.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> new VaultCipher(dev, true)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("development key");
        // Elsewhere the development key works, and differs from a real one
        assertThat(new VaultCipher("", false).keyId()).isNotEqualTo(new VaultCipher(KEY, false).keyId());
    }
}
