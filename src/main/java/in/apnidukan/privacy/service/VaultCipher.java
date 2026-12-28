package in.apnidukan.privacy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Encrypts the locked copy with AES-256-GCM under {@code PRIVACY_VAULT_KEY} (32 random bytes, base64; make one with
 * {@code openssl rand -base64 32}). Each payload is a fresh 12-byte nonce, then the ciphertext with its 16-byte tag;
 * the subject and reason are bound in as associated data, so a payload can't be moved to another person's row.
 *
 * Production (APP_PRODUCTION=true) refuses to start without a valid key. Elsewhere (a laptop, the tests) a fixed
 * development key is used, with a warning: never real data under it.
 */
@Component
public class VaultCipher {

    private static final Logger log = LoggerFactory.getLogger(VaultCipher.class);
    /** Development and tests only: the key is made from this published phrase, so it protects nothing. */
    public static final String DEV_PHRASE = "clozest development vault key, never for real data";
    private static final int NONCE = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final String keyId;
    private final SecureRandom random = new SecureRandom();

    public VaultCipher(@Value("${app.privacy.vault-key:}") String configured,
                       @Value("${app.production:false}") boolean production) {
        String base64 = configured == null ? "" : configured.strip();
        if (base64.isEmpty()) {
            if (production) {
                throw new IllegalStateException("APP_PRODUCTION=true but PRIVACY_VAULT_KEY is not set: personal data "
                        + "taken out of use must be kept encrypted for a year (DPDP). Make a key with "
                        + "`openssl rand -base64 32`, set it on the server and keep a copy somewhere safe.");
            }
            log.warn("PRIVACY_VAULT_KEY is not set: using the development key (never use this with real data)");
        }
        byte[] bytes;
        if (base64.isEmpty()) {
            bytes = sha256(DEV_PHRASE.getBytes(StandardCharsets.UTF_8));
        } else {
            try {
                bytes = Base64.getDecoder().decode(base64);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("PRIVACY_VAULT_KEY is not valid base64", e);
            }
        }
        if (production && java.security.MessageDigest.isEqual(bytes, sha256(DEV_PHRASE.getBytes(StandardCharsets.UTF_8)))) {
            throw new IllegalStateException("PRIVACY_VAULT_KEY is the published development key: make a real one with "
                    + "`openssl rand -base64 32`");
        }
        if (bytes.length != 32) {
            throw new IllegalStateException("PRIVACY_VAULT_KEY must be 32 bytes (base64 of `openssl rand -base64 32`), "
                    + "not " + bytes.length);
        }
        this.key = new SecretKeySpec(bytes, "AES");
        this.keyId = keyId(bytes);
    }

    /** The first 16 hex characters of the key's SHA-256: says which key a row was encrypted with. */
    public String keyId() {
        return keyId;
    }

    /** nonce ‖ ciphertext ‖ tag, with {@code context} as associated data (it must be given again to decrypt). */
    public byte[] encrypt(byte[] plain, String context) {
        byte[] nonce = new byte[NONCE];
        random.nextBytes(nonce);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = c.doFinal(plain);
            return ByteBuffer.allocate(NONCE + sealed.length).put(nonce).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is always available in Java", e);
        }
    }

    /**
     * The reverse of {@link #encrypt}, for tests: the app itself never reads the locked copy back (a lawful request
     * uses docs/tools/vault_read.py, outside the app).
     */
    public byte[] decrypt(byte[] payload, String context) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, payload, 0, NONCE));
        c.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return c.doFinal(payload, NONCE, payload.length - NONCE);
    }

    /** HMAC-SHA256 of the value, in hex, under a key of its own for each purpose, made from the vault's key (see PrivacyVault.mark). */
    public String mark(String purpose, String value) {
        byte[] own = hmac(key.getEncoded(), "mark:" + purpose);
        return HexFormat.of().formatHex(hmac(own, value));
    }

    private static byte[] hmac(byte[] key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is always available in Java", e);
        }
    }

    static String keyId(byte[] key) {
        return HexFormat.of().formatHex(sha256(key)).substring(0, 16);
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is always available in Java", e);
        }
    }

    /** What a payload is bound to: "USER/1f0c…/ACCOUNT_DELETED". The reading tool rebuilds it from the row. */
    public static String context(String subjectKind, String subjectId, String reason) {
        return subjectKind + "/" + subjectId + "/" + reason;
    }
}
