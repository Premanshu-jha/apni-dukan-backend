package in.apnidukan.privacy.service;

import in.apnidukan.common.privacy.PrivacyVault;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.privacy.repo.RetainedDataStore;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The locked copy (see {@link PrivacyVault}): the data becomes JSON ({@code {"subject":…, "reason":…, "keptAt":…,
 * "data":{…}}}), is encrypted by {@link VaultCipher} and written to retained_personal_data in the caller's transaction,
 * due to be erased {@link Retention#KEEP} later (RetentionEraseJob). Small: one person's or one salon's details.
 */
@Service
public class PrivacyVaultService implements PrivacyVault {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RetainedDataStore store;
    private final VaultCipher cipher;

    public PrivacyVaultService(RetainedDataStore store, VaultCipher cipher) {
        this.store = store;
        this.cipher = cipher;
    }

    @Override
    public String mark(String purpose, String value) {
        return cipher.mark(purpose, value);
    }

    @Override
    public void keep(Subject subject, String subjectId, String reason, Map<String, ?> data, Instant now) {
        if (data == null || data.isEmpty()) {
            return;
        }
        if (subjectId == null || subjectId.isBlank() || reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("A locked copy needs a subject and a reason");
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("subject", subject.name());
        doc.put("subjectId", subjectId);
        doc.put("reason", reason);
        doc.put("keptAt", now.toString());
        doc.put("data", data);
        byte[] plain = JSON.writeValueAsString(doc).getBytes(StandardCharsets.UTF_8);
        byte[] sealed = cipher.encrypt(plain, VaultCipher.context(subject.name(), subjectId, reason));
        store.insert(subject.name(), subjectId, reason, cipher.keyId(), sealed, now, now.plus(Retention.KEEP));
    }
}
