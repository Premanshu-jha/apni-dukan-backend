package in.apnidukan.support;

import in.apnidukan.privacy.service.VaultCipher;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads the locked copies (retained_personal_data) back in tests, as the lawful-request tool would. */
public final class LockedCopies {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> DOCUMENT = new TypeReference<>() {
    };

    /** One locked copy, decrypted: its row's reason and when it is erased, and its JSON document. */
    public record Copy(String reason, Instant keptAt, Instant eraseAfter, Map<String, Object> document) {

        /** The kept data ("data" in the document). */
        @SuppressWarnings("unchecked")
        public Map<String, Object> data() {
            return (Map<String, Object>) document.get("data");
        }
    }

    private LockedCopies() {
    }

    /** Every locked copy of this subject (USER, SHOP or LEAD), oldest first. */
    public static List<Copy> of(JdbcTemplate jdbc, VaultCipher cipher, String kind, String subjectId) {
        List<Copy> out = new ArrayList<>();
        jdbc.query("SELECT reason, payload, kept_at, erase_after FROM retained_personal_data WHERE subject_kind = ? "
                + "AND subject_id = ? ORDER BY id", rs -> {
                    String reason = rs.getString(1);
                    try {
                        byte[] plain = cipher.decrypt(rs.getBytes(2), VaultCipher.context(kind, subjectId, reason));
                        out.add(new Copy(reason, rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(),
                                JSON.readValue(new String(plain, StandardCharsets.UTF_8), DOCUMENT)));
                    } catch (GeneralSecurityException e) {
                        throw new IllegalStateException("A locked copy that doesn't decrypt", e);
                    }
                }, kind, subjectId);
        return out;
    }

    /** The one locked copy of this subject with this reason. */
    public static Copy one(JdbcTemplate jdbc, VaultCipher cipher, String kind, String subjectId, String reason) {
        List<Copy> found = of(jdbc, cipher, kind, subjectId).stream().filter(c -> c.reason().equals(reason)).toList();
        if (found.size() != 1) {
            throw new AssertionError("Expected one locked copy " + kind + "/" + subjectId + "/" + reason + ", found "
                    + found.size());
        }
        return found.get(0);
    }
}
