package in.apnidukan.privacy;

import in.apnidukan.privacy.service.RetentionEraseJob;
import in.apnidukan.privacy.service.VaultCipher;
import in.apnidukan.shops.service.ClosedShopRetirementJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.LockedCopies;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static in.apnidukan.support.CapturingSenders.codeSentTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Privacy (DPDP) end to end against real Postgres and Redis: consent to each app's privacy policy, the security log,
 * the locked copy of a deleted account, closed shops taken out of use, and erasing after a year.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(CapturingSenders.class)
class PrivacyIntegrationTest {

    private static final String PHONE = "9848012345";
    private static final String VERSION = "2026-12-03";

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.cleanup.batch", () -> "2");   // the erase job deletes in slices
        registry.add("app.privacy.consent-required", () -> "true");   // as in production
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired VaultCipher cipher;
    @Autowired RetentionEraseJob eraser;
    @Autowired ClosedShopRetirementJob retirements;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1").build();
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
        LAST_SMS.clear();
    }

    // ---------- consent ----------

    @Test
    void eachAppAsksForConsentToItsOwnPolicyOncePerVersionWithTheAdultConfirmation() {
        Reply signedIn = signIn(PHONE, "customer-app");
        Map<?, ?> user = (Map<?, ?>) signedIn.body().get("user");
        assertThat(user.get("consentNeeded")).isEqualTo(true);
        assertThat(user.get("policyVersion")).isEqualTo(VERSION);
        String token = (String) signedIn.body().get("accessToken");

        Reply old = post("/auth/me/consent", body("2020-01-01", true), token, "customer-app");
        assertThat(old.status()).isEqualTo(409);
        assertThat(old.body().get("code")).isEqualTo("POLICY_CHANGED");
        assertThat(((Map<?, ?>) old.body().get("details")).get("version")).isEqualTo(VERSION);
        Reply child = post("/auth/me/consent", body(VERSION, false), token, "customer-app");
        assertThat(child.status()).isEqualTo(400);
        assertThat(((Map<?, ?>) child.body().get("details")).containsKey("adult")).isTrue();
        assertThat(post("/auth/me/consent", body(VERSION, null), token, "customer-app").status()).isEqualTo(400);
        Reply noApp = post("/auth/me/consent", body(VERSION, true), token, null);
        assertThat(noApp.body().get("code")).isEqualTo("UNKNOWN_APP");
        assertThat(count("policy_consents")).isZero();

        Reply agreed = post("/auth/me/consent", body(VERSION, true), token, "customer-app");
        assertThat(agreed.status()).isEqualTo(200);
        assertThat(agreed.body().get("consentNeeded")).isEqualTo(false);
        // Again (a double tap): fine, recorded once
        assertThat(post("/auth/me/consent", body(VERSION, true), token, "customer-app").status()).isEqualTo(200);
        assertThat(count("policy_consents")).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT side, version, adult FROM policy_consents")).containsEntry("side", "CUSTOMER")
                .containsEntry("version", VERSION).containsEntry("adult", true);
        assertThat(count("security_events WHERE kind = 'CONSENT_GIVEN'")).isEqualTo(1);

        // The same person in the partner app: its own policy, asked separately; the website counts as the same side
        assertThat(get("/auth/me", token, "customer-web").body().get("consentNeeded")).isEqualTo(false);
        assertThat(get("/auth/me", token, "partner-web").body().get("consentNeeded")).isEqualTo(true);
        assertThat(post("/auth/me/consent", body(VERSION, true), token, "partner-app").body().get("consentNeeded"))
                .isEqualTo(false);
        // The admin website asks nothing
        Map<?, ?> admin = get("/auth/me", token, "admin-web").body();
        assertThat(admin.get("consentNeeded")).isEqualTo(false);
        assertThat(admin.get("policyVersion")).isNull();
        // A refresh says it too
        Reply refreshed = post("/auth/refresh", Map.of("refreshToken", signedIn.body().get("refreshToken")), null,
                "partner-app");
        assertThat(((Map<?, ?>) refreshed.body().get("user")).get("consentNeeded")).isEqualTo(false);
        // A new version of the customer policy asks again
        jdbc.update("UPDATE policy_consents SET version = '2026-01-01' WHERE side = 'CUSTOMER'");
        assertThat(get("/auth/me", token, "customer-app").body().get("consentNeeded")).isEqualTo(true);

        // ...and until then the server refuses everything else (an old app, a script), also when the request claims
        // to be the admin website: only the account screens (/auth) stay open
        Reply refused = get("/me/notifications/unread-count?app=customer", token, "customer-app");
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("code")).isEqualTo("CONSENT_NEEDED");
        assertThat(get("/me/notifications/unread-count?app=customer", token, "admin-web").body().get("code")).isEqualTo("CONSENT_NEEDED");
        assertThat(get("/me/notifications/unread-count?app=customer", token, null).body().get("code")).isEqualTo("CONSENT_NEEDED");
        // The partner app's policy was agreed to: its own side is open
        assertThat(get("/me/notifications/unread-count?app=customer", token, "partner-app").status()).isEqualTo(200);
        assertThat(post("/auth/me/consent", body(VERSION, true), token, "customer-app").status()).isEqualTo(200);
        assertThat(get("/me/notifications/unread-count?app=customer", token, "customer-app").status()).isEqualTo(200);
    }

    // ---------- the security log ----------

    @Test
    void signingInAndChangingTheNameAreLoggedWithTheAddressAndTheApp() {
        Reply signedIn = signIn(PHONE, "partner-app");
        String token = (String) signedIn.body().get("accessToken");
        assertThat(patch("/auth/me", Map.of("name", "Lakshmi"), token).status()).isEqualTo(200);

        List<Map<String, Object>> lines = jdbc.queryForList("SELECT kind, user_id, ip, client, detail::text AS detail "
                + "FROM security_events ORDER BY id");
        assertThat(lines).extracting(l -> l.get("kind")).containsExactly("CODE_SENT", "SIGNED_IN", "NAME_CHANGED");
        assertThat(lines.get(0)).containsEntry("user_id", null).containsEntry("client", "partner-app")
                .containsEntry("ip", "203.0.113.7");
        // Never a whole number or a name: the log is plain text for a year, also after the account is deleted
        String last4 = PHONE.substring(PHONE.length() - 4);
        assertThat((String) lines.get(0).get("detail")).contains("******" + last4).doesNotContain(PHONE);
        assertThat((String) lines.get(1).get("detail")).contains("\"newUser\": true").contains("Test phone")
                .doesNotContain(PHONE);
        assertThat((String) lines.get(2).get("detail")).contains("\"hadName\": false").doesNotContain("Lakshmi");
        assertThat(lines).allSatisfy(l -> assertThat(l).containsEntry("ip", "203.0.113.7"));
        assertThat(lines.get(2)).containsEntry("client", "customer-app");   // renamed from the customer app
    }

    // ---------- a deleted account ----------

    @Test
    void aDeletedAccountsDetailsAndPlacesGoIntoTheLockedCopyForAYear() {
        Reply signedIn = signIn(PHONE, "customer-app");
        String token = (String) signedIn.body().get("accessToken");
        UUID id = UUID.fromString((String) ((Map<?, ?>) signedIn.body().get("user")).get("id"));
        patch("/auth/me", Map.of("name", "Lakshmi"), token);
        jdbc.update("INSERT INTO customer_places (id, user_id, kind, name, address_line, area, city, pincode, latitude, "
                + "longitude, created_at, updated_at) VALUES (?, ?, 'HOME', NULL, 'Flat 4, G.K. Habitat Royale', "
                + "'Yapral', 'Secunderabad', '500087', 17.501, 78.548, now(), now())", UUID.randomUUID(), id);

        assertThat(post("/auth/me/delete-code", Map.of(), token, "customer-app").status()).isEqualTo(202);
        assertThat(post("/auth/me/delete", Map.of("code", codeSentTo(LAST_SMS, PHONE)), token, "customer-app")
                .status()).isEqualTo(204);

        // Out of use at once
        assertThat(jdbc.queryForMap("SELECT phone, name FROM users WHERE id = ?", id)).containsEntry("phone", null)
                .containsEntry("name", null);
        assertThat(count("customer_places")).isZero();
        // Kept, locked, for a year
        LockedCopies.Copy identity = LockedCopies.one(jdbc, cipher, "USER", id.toString(), "ACCOUNT_DELETED");
        assertThat(identity.data()).containsEntry("phone", PHONE).containsEntry("name", "Lakshmi");
        assertThat(Duration.between(identity.keptAt(), identity.eraseAfter()).toDays()).isEqualTo(366);
        assertThat(LockedCopies.one(jdbc, cipher, "USER", id.toString(), "ACCOUNT_DELETED_PLACES").data().toString())
                .contains("G.K. Habitat Royale").contains("500087");
        // The payload itself never shows the number
        assertThat(new String(jdbc.queryForObject("SELECT payload FROM retained_personal_data WHERE reason = "
                + "'ACCOUNT_DELETED'", byte[].class), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(PHONE);
        assertThat(count("security_events WHERE kind = 'ACCOUNT_DELETED' AND user_id = '" + id + "'")).isEqualTo(1);
    }

    // ---------- erasing after the year ----------

    @Test
    void lockedCopiesAndLogLinesAreErasedOnceTheirYearIsOver() {
        Reply signedIn = signIn(PHONE, "customer-app");
        String token = (String) signedIn.body().get("accessToken");
        assertThat(post("/auth/me/delete-code", Map.of(), token, "customer-app").status()).isEqualTo(202);
        post("/auth/me/delete", Map.of("code", codeSentTo(LAST_SMS, PHONE)), token, "customer-app");
        int copies = count("retained_personal_data");
        int lines = count("security_events");
        assertThat(copies).isPositive();
        assertThat(lines).isEqualTo(3);   // the code sent, the sign-in, the deletion

        assertThat(eraser.runOnce()).isZero();   // nothing is due yet
        // A year on: all of them, in slices of 2
        jdbc.update("UPDATE retained_personal_data SET kept_at = now() - interval '367 days', "
                + "erase_after = now() - interval '1 minute'");
        jdbc.update("UPDATE security_events SET at = at - interval '367 days' WHERE kind <> 'ACCOUNT_DELETED'");
        assertThat(eraser.runOnce()).isEqualTo(copies + lines - 1);
        assertThat(count("retained_personal_data")).isZero();
        assertThat(jdbc.queryForList("SELECT kind FROM security_events", String.class)).containsExactly("ACCOUNT_DELETED");
    }

    // ---------- shops closed before retiring existed ----------

    @Test
    void aShopClosedEarlierIsTakenOutOfUseByTheJobOnce() {
        UUID owner = UUID.randomUUID();
        UUID shop = UUID.randomUUID();
        UUID photo = UUID.randomUUID();
        UUID barberPhoto = UUID.randomUUID();
        UUID bill = UUID.randomUUID();
        TestData.user(jdbc, owner, "9000000001");
        TestData.salon(jdbc, shop, owner);
        file(photo, shop, "OWNER_PHOTO", owner);
        file(barberPhoto, shop, "STAFF_PHOTO", owner);
        file(bill, shop, "BILL", owner);
        jdbc.update("UPDATE shops SET owner_photo_file_id = ?, gstin = '36AABCU9603R1ZX', status = 'CLOSED' WHERE id = ?",
                photo, shop);
        jdbc.update("INSERT INTO salon_staff (id, shop_id, name, photo_file_id, active, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Raju', ?, true, 0, now(), now())", UUID.randomUUID(), shop, barberPhoto);

        assertThat(retirements.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT owner_name, address_line, gstin, owner_photo_file_id, latitude, "
                + "personal_data_retired_at IS NOT NULL AS retired, name, area FROM shops WHERE id = ?", shop))
                .containsEntry("owner_name", "Removed").containsEntry("address_line", "Removed")
                .containsEntry("gstin", null).containsEntry("owner_photo_file_id", null)
                .containsEntry("latitude", new java.math.BigDecimal("17.470000")).containsEntry("retired", true)
                .containsEntry("name", "Test Shop").containsEntry("area", "Kondapur");
        assertThat(jdbc.queryForMap("SELECT name, photo_file_id FROM salon_staff WHERE shop_id = ?", shop))
                .containsEntry("name", "Barber").containsEntry("photo_file_id", null);
        // The photos' rows go and their bytes wait a year; the bill (a business record) stays
        assertThat(jdbc.queryForList("SELECT id FROM files", UUID.class)).containsExactly(bill);
        Instant due = jdbc.queryForObject("SELECT min(next_try_at) FROM file_deletions", java.time.OffsetDateTime.class)
                .toInstant();
        assertThat(Duration.between(Instant.now(), due).toDays()).isBetween(365L, 366L);
        assertThat(count("file_deletions")).isEqualTo(2);
        LockedCopies.Copy copy = LockedCopies.one(jdbc, cipher, "SHOP", shop.toString(), "SHOP_CLOSED");
        assertThat(copy.data()).containsEntry("ownerName", "Test Owner").containsEntry("gstin", "36AABCU9603R1ZX")
                .containsEntry("addressLine", "Shop 4, Main Road");
        assertThat(copy.data().toString()).contains("Raju").contains("test/" + photo + ".jpg");
        assertThat(retirements.runOnce()).isZero();   // once only
    }

    // ---------- helpers ----------

    private void file(UUID id, UUID shop, String purpose, UUID by) {
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, "
                + "created_at) VALUES (?, ?, ?, ?, 'image/jpeg', 10, ?, ?, now())", id, shop, purpose,
                "test/" + id + ".jpg", id.toString().replace("-", "") + "0".repeat(32), by);
    }

    private static Map<String, Object> body(String version, Boolean adult) {
        Map<String, Object> b = new HashMap<>();
        b.put("version", version);
        b.put("adult", adult);
        return b;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private Reply signIn(String phone, String client) {
        assertThat(post("/auth/otp/send", Map.of("phone", phone), null, client).status()).isEqualTo(202);
        Reply r = post("/auth/otp/verify", Map.of("phone", phone, "code", codeSentTo(LAST_SMS, phone),
                "device", "Test phone"), null, client);
        assertThat(r.status()).isEqualTo(200);
        return r;
    }

    private Reply post(String path, Object body, String token, String client) {
        return http.post().uri(path).headers(h -> headers(h, token, client)).contentType(MediaType.APPLICATION_JSON)
                .body(body).exchange((rq, res) -> reply(res));
    }

    private Reply patch(String path, Object body, String token) {
        return http.patch().uri(path).headers(h -> headers(h, token, "customer-app"))
                .contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> reply(res));
    }

    private Reply get(String path, String token, String client) {
        return http.get().uri(path).headers(h -> headers(h, token, client)).exchange((rq, res) -> reply(res));
    }

    private static void headers(org.springframework.http.HttpHeaders h, String token, String client) {
        h.set("X-Forwarded-For", "203.0.113.7");
        if (token != null) {
            h.setBearerAuth(token);
        }
        if (client != null) {
            h.set("X-Clozest-Client", client);
        }
    }

    private static Reply reply(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse res)
            throws java.io.IOException {
        int status = res.getStatusCode().value();
        Map<?, ?> body = status == 202 || status == 204 ? Map.of() : res.bodyTo(Map.class);
        return new Reply(status, body == null ? Map.of() : body);
    }

    private record Reply(int status, Map<?, ?> body) {
    }
}
