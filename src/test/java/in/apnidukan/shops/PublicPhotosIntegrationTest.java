package in.apnidukan.shops;

import in.apnidukan.common.security.AuthPrincipal;
import in.apnidukan.common.security.JwtService;
import in.apnidukan.common.security.SessionRevocations;
import in.apnidukan.shops.service.PublicPhotosJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestClock;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The public copies of a salon's photos (V288), end to end against real Postgres and S3Mock with a bucket of their own:
 * made when our team approves, replaced after a change, gone with a suspension and a closing, and never anything else than
 * the photos customers see. "Now" is Tuesday 10 Nov 2026, 10:00 in India.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({CapturingSenders.class, PublicPhotosIntegrationTest.Fakes.class})
class PublicPhotosIntegrationTest {

    static final TestClock CLOCK = new TestClock(Instant.parse("2026-11-10T04:30:00Z"));
    static final String PUBLIC = "public-photos-test";
    static final String SECRET = "a-made-up-secret-of-the-website-1";
    static final String AT = "https://photos.test/";
    static final String NOTE = "taken at home, 17.4650 78.3640";
    static final byte[] JPEG = jpeg();
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
        registry.add("app.public-photos.bucket", () -> PUBLIC);
        registry.add("app.public-photos.access-key", () -> TestContainers.S3_ACCESS_KEY);
        registry.add("app.public-photos.secret-key", () -> TestContainers.S3_SECRET_KEY);
        registry.add("app.public-photos.base-url", () -> AT);
        registry.add("app.salon.web-page.secret", () -> SECRET);
    }

    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;
    @Autowired SessionRevocations sessions;
    @Autowired PublicPhotosJob job;

    RestClient http;
    S3Client s3;
    UUID owner;
    UUID salon;
    UUID admin;
    UUID front;
    List<UUID> inside;
    int phones;

    /** A new salon (a draft) with its owner's photo, its front photo, a video and two inside photos. */
    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port") + "/api/v1")
                .build();
        s3 = TestContainers.s3Client();
        try {
            s3.createBucket(b -> b.bucket(PUBLIC));
        } catch (S3Exception there) {
            publicKeys().forEach(k -> s3.deleteObject(b -> b.bucket(PUBLIC).key(k)));
        }
        TestData.clean(jdbc);
        redis.execute((RedisCallback<Object>) (RedisConnection c) -> {
            c.serverCommands().flushAll();
            return null;
        });
        CLOCK.set(Instant.parse("2026-11-10T04:30:00Z"));
        phones = 0;
        admin = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", admin);
        owner = person();
        salon = draft(owner, "Sharma Hair");
        front = photo();
        inside = List.of(photo(), photo());
        Reply r = put("/shops/me/photos", Map.of("version", version(), "ownerPhotoFileId",
                file(salon, owner, "OWNER_PHOTO", "image/jpeg"), "shopPhotoFileId", front, "insidePhotoFileIds", inside),
                owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    @AfterEach
    void close() {
        s3.close();
    }

    @Test
    void approvedPhotosAreCopiedAndOnlyThose() throws IOException {
        waiting();
        job.runOnce();
        assertThat(publicKeys()).as("nothing before our team approved").isEmpty();
        assertThat(count("public_photo_checks")).isZero();
        assertThat(approve(true).status()).isEqualTo(200);
        assertThat(web("frontPhotoUrl")).as("no copy yet: no picture, not a broken one").isNull();
        assertThat(job.runOnce()).isEqualTo(1);

        List<String> keys = publicKeys();
        assertThat(keys).as("the front and the two inside ones; never the owner's photo or the video").hasSize(3)
                .allMatch(k -> k.matches("salons/[0-9a-f-]{36}\\.jpg"));
        String text = String.join(" ", keys);
        assertThat(text).as("the link says neither the salon nor the file").doesNotContain(salon.toString(),
                front.toString(), inside.get(0).toString());
        assertThat(jdbc.queryForList("SELECT file_id FROM public_photos WHERE put_at IS NOT NULL", UUID.class))
                .containsExactlyInAnyOrder(front, inside.get(0), inside.get(1));

        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(front));
        assertThat(web("previewPhotoUrl")).isEqualTo(AT + key(front));
        assertThat(web("insidePhotoUrls")).isEqualTo(List.of(AT + key(inside.get(0)), AT + key(inside.get(1))));

        // Drawn again: nothing the phone wrote into the file, and small enough for a phone
        var copy = s3.getObjectAsBytes(b -> b.bucket(PUBLIC).key(key(front)));
        GetObjectResponse head = copy.response();
        assertThat(head.contentType()).isEqualTo("image/jpeg");
        assertThat(head.cacheControl()).isEqualTo("public, max-age=300");
        assertThat(new String(JPEG, StandardCharsets.ISO_8859_1)).contains(NOTE);
        assertThat(new String(copy.asByteArray(), StandardCharsets.ISO_8859_1)).doesNotContain(NOTE);
        assertThat(ImageIO.read(new ByteArrayInputStream(copy.asByteArray())).getWidth()).isEqualTo(1280);

        // Nothing changed: nothing is made again
        assertThat(job.runOnce()).isZero();
        assertThat(publicKeys()).isEqualTo(keys);
    }

    @Test
    void aNewPhotoTakesTheOldOnesPlaceOnlyOnceApproved() {
        approvedFirst();
        job.runOnce();
        String old = key(front);
        UUID newFront = photo();
        assertThat(put("/shops/me/photos", Map.of("version", version(), "shopPhotoFileId", newFront), owner).status())
                .isEqualTo(200);
        job.runOnce();
        assertThat(web("frontPhotoUrl")).as("our team hasn't seen the new one").isEqualTo(AT + old);
        assertThat(count("public_photos WHERE file_id = '" + newFront + "'")).isZero();

        assertThat(post("/admin/shops/" + salon + "/approve", Map.of("version", version()), admin).status())
                .isEqualTo(200);
        assertThat(web("frontPhotoUrl")).as("the old one is gone at once").isNull();
        job.runOnce();
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(newFront));
        assertThat(publicKeys()).hasSize(3).contains(key(newFront)).doesNotContain(old);
    }

    @Test
    void anInsidePhotoTakenAwayIsDeletedAndTheOrderFollows() {
        UUID third = photo();
        assertThat(insides(List.of(inside.get(0), inside.get(1), third)).status()).isEqualTo(200);
        approvedFirst();
        job.runOnce();
        assertThat(publicKeys()).hasSize(4);
        String gone = key(inside.get(0));
        assertThat(insides(List.of(third, inside.get(1))).status()).isEqualTo(200);
        assertThat(web("insidePhotoUrls")).isEqualTo(List.of(AT + key(third), AT + key(inside.get(1))));
        job.runOnce();
        assertThat(publicKeys()).hasSize(3).doesNotContain(gone);
    }

    /** From when six were allowed: the web shows the first three, and none of the salon's own is deleted. */
    @Test
    void ofSixInsidePhotosTheWebShowsTheFirstThree() {
        approvedFirst();
        List<UUID> six = new java.util.ArrayList<>(inside);
        for (int position = 3; position <= 6; position++) {
            UUID more = photo();
            jdbc.update("INSERT INTO shop_photos (shop_id, kind, file_id, position, state, in_use, shown, added_at) VALUES (?, 'INSIDE', ?, ?, "
                    + "'OK', true, true, now())", salon, more, position);
            six.add(more);
        }
        job.runOnce();
        assertThat(web("insidePhotoUrls")).isEqualTo(six.subList(0, 3).stream().map(id -> AT + key(id)).toList());
        assertThat(publicKeys()).hasSize(4);
        assertThat(count("shop_photos WHERE kind = 'INSIDE' AND in_use")).isEqualTo(6);
        assertThat(count("files WHERE purpose = 'SHOP_PHOTO'")).isEqualTo(7);
    }

    @Test
    void theCardShowsThePublicCopyOfItsPhotoAndOneMadeWithAiIsNeverThePreview() {
        approvedFirst();
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now()) ON CONFLICT (shop_id) "
                + "DO UPDATE SET plan = 'GROW'", salon);
        card(front, true);
        assertThat(field(web("card"), "photoUrl")).as("no copy yet").isNull();
        assertThat(field(web("card"), "madeWithAi")).isEqualTo(false);
        job.runOnce();
        assertThat(field(web("card"), "photoUrl")).isEqualTo(AT + key(front));
        assertThat(field(web("card"), "madeWithAi")).isEqualTo(true);
        assertThat(web("previewPhotoUrl")).as("a preview can't say it was made with AI").isEqualTo(AT + key(inside.get(0)));
        assertThat(web("frontPhotoUrl")).as("nor do the front place and the row").isEqualTo(AT + key(inside.get(0)));
        assertThat(web("insidePhotoUrls")).isEqualTo(List.of(AT + key(inside.get(1))));
        card(inside.get(1), false);
        assertThat(field(web("card"), "photoUrl")).isEqualTo(AT + key(inside.get(1)));
        assertThat(web("previewPhotoUrl")).isEqualTo(AT + key(front));
        // That photo is taken away: the front one in its place at once, and no copy of it is left
        String gone = key(inside.get(1));
        UUID third = photo();
        assertThat(insides(List.of(inside.get(0), third)).status()).isEqualTo(200);
        assertThat(post("/admin/shops/" + salon + "/approve", Map.of("version", version()), admin).status()).isEqualTo(200);
        assertThat(field(web("card"), "photoUrl")).isEqualTo(AT + key(front));
        job.runOnce();
        assertThat(publicKeys()).hasSize(3).doesNotContain(gone);
    }

    @Test
    void aPhotoMadeWithAiSaysSoWhereverItShowsAndNeverStandsForTheSalon() {
        approvedFirst();
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now()) ON CONFLICT (shop_id) "
                + "DO UPDATE SET plan = 'GROW'", salon);
        job.runOnce();
        // He said so on the birthday card only
        Reply r = put("/salon/cards/BIRTHDAY", Map.of("design", 6, "line", "WARM", "photoFileId", front, "madeWithAi", true),
                owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(inside.get(0)));
        assertThat(web("previewPhotoUrl")).isEqualTo(AT + key(inside.get(0)));
        card(front, false);
        assertThat(field(web("card"), "madeWithAi")).as("chosen without the tick").isEqualTo(true);
        card(inside.get(0), false);
        assertThat(field(web("card"), "madeWithAi")).isEqualTo(false);
        jdbc.update("DELETE FROM shop_photos WHERE file_id = ?", inside.get(0));   // the front one goes in its place
        assertThat(field(web("card"), "photoUrl")).isEqualTo(AT + key(front));
        assertThat(field(web("card"), "madeWithAi")).as("in another's place").isEqualTo(true);
        // Our team found it: it stays so when he changes the card
        assertThat(call(HttpMethod.DELETE, "/salon/cards/BIRTHDAY", null, owner).status()).isEqualTo(200);
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(front));
        card(front, false);
        UUID card = jdbc.queryForObject("SELECT id FROM salon_cards WHERE is_current", UUID.class);
        assertThat(post("/admin/salon-cards/" + card + "/made-with-ai", null, admin).status()).isEqualTo(200);
        card(inside.get(1), false);
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(inside.get(1)));
        assertThat(web("previewPhotoUrl")).isEqualTo(AT + key(inside.get(1)));
    }

    /** The check of own pictures and words is off here, as on a server without its settings. */
    @Test
    void withTheCheckOffOwnWordsAndPicturesWaitForNobodyTheyAreRefused() {
        approvedFirst();
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now()) ON CONFLICT (shop_id) "
                + "DO UPDATE SET plan = 'GROW'", salon);
        Reply r = put("/salon/cards/NEXT_VISIT", Map.of("design", 2, "words", "Come and see"), owner);
        assertThat(r.status()).isEqualTo(409);
        assertThat(field(r.body(), "code")).isEqualTo("CARD_CHECK_OFF");
        card(front, false);   // ready cards work
    }

    private void card(UUID photo, boolean ai) {
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, "
                + "sort_order, return_after_days, icon, version, created_at, updated_at) SELECT gen_random_uuid(), ?, 'Haircut', 30, "
                + "20000, false, true, 0, 21, 'HAIRCUT', 0, now(), now() WHERE NOT EXISTS (SELECT 1 FROM salon_services WHERE "
                + "shop_id = ?)", salon, salon);   // without a come-back time no card goes out
        Reply r = put("/salon/cards/NEXT_VISIT", Map.of("design", 1, "line", "SOON", "photoFileId", photo, "madeWithAi", ai),
                owner);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    @Test
    void aSuspendedSalonsCopiesGoAndComeBackWithIt() {
        approvedFirst();
        job.runOnce();
        assertThat(publicKeys()).hasSize(3);
        assertThat(post("/admin/shops/" + salon + "/suspend", Map.of("version", version(), "reason",
                "Found shut at the visit"), admin).status()).isEqualTo(200);
        assertThat(count("public_photo_checks")).as("written down with the suspension").isEqualTo(1);
        job.runOnce();
        assertThat(publicKeys()).isEmpty();
        assertThat(count("public_photos")).isZero();
        assertThat(post("/admin/shops/" + salon + "/reinstate", Map.of("version", version()), admin).status())
                .isEqualTo(200);
        job.runOnce();
        assertThat(publicKeys()).as("our team looks at it again first").isEmpty();
        assertThat(approve(true).status()).isEqualTo(200);
        job.runOnce();
        assertThat(publicKeys()).hasSize(3);
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(front));
    }

    @Test
    void aClosedSalonsCopiesGo() {
        approvedFirst();
        job.runOnce();
        Reply closed = post("/shops/me/close", Map.of("version", version()), owner);
        assertThat(closed.status()).as(closed.text()).isEqualTo(200);
        job.runOnce();
        assertThat(publicKeys()).isEmpty();
        assertThat(count("public_photos")).isZero();
        assertThat(count("public_photo_checks")).isZero();
        // The closed store keeps its year
        assertThat(s3.headObject(b -> b.bucket(TestContainers.BUCKET).key("test/" + front))).isNotNull();
    }

    @Test
    void aPhotoThatCantBeReadHasNoCopyAndHoldsUpNothing() {
        s3.putObject(b -> b.bucket(TestContainers.BUCKET).key("test/" + inside.get(0)),
                RequestBody.fromString("not a photo"));
        approvedFirst();
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(front));
        assertThat(web("insidePhotoUrls")).isEqualTo(List.of(AT + key(inside.get(1))));
        assertThat(count("public_photo_checks")).isZero();
    }

    @Test
    void aPhotoTheStoreDoesntGiveIsTriedAgain() {
        s3.deleteObject(b -> b.bucket(TestContainers.BUCKET).key("test/" + front));
        approvedFirst();
        assertThat(job.runOnce()).isZero();
        assertThat(count("public_photo_checks WHERE attempts = 1 AND due_at > now()")).isEqualTo(1);
        s3.putObject(b -> b.bucket(TestContainers.BUCKET).key("test/" + front), RequestBody.fromBytes(JPEG));
        assertThat(job.runOnce()).as("not yet").isZero();
        jdbc.update("UPDATE public_photo_checks SET due_at = now()");
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(publicKeys()).hasSize(3);
    }

    @Test
    void anotherSalonsPhotosAreItsOwn() {
        approvedFirst();
        UUID other = draft(person(), "New Look");
        UUID theirs = file(other, owner, "SHOP_PHOTO", "image/jpeg");
        jdbc.update("UPDATE shops SET status = 'APPROVED', shop_photo_file_id = ? WHERE id = ?", theirs, other);
        assertThat(job.runOnce()).isEqualTo(2);
        assertThat(web("frontPhotoUrl")).isEqualTo(AT + key(front));
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", other);
        job.runOnce();
        assertThat(count("public_photos WHERE shop_id = '" + other + "'")).isZero();
        assertThat(publicKeys()).hasSize(3);
    }

    // ---------- helpers ----------

    /** A field of the salon's web page, half a minute after the last read (nothing kept is seen). */
    private Object web(String name) {
        CLOCK.advance(Duration.ofSeconds(31));
        Reply r = http.get().uri("/web/salons/" + salon).header("X-Clozest-Web-Page", SECRET)
                .exchange((rq, res) -> read(res));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
        return field(r.body(), name);
    }

    private String key(UUID file) {
        return jdbc.queryForObject("SELECT object_key FROM public_photos WHERE file_id = ?", String.class, file);
    }

    private List<String> publicKeys() {
        return s3.listObjectsV2(b -> b.bucket(PUBLIC)).contents().stream().map(S3Object::key).toList();
    }

    private static byte[] jpeg() {
        BufferedImage image = new BufferedImage(1600, 1200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.RED);
        g.fillRect(0, 0, 1600, 1200);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "jpg", out);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        // A comment (FF FE, its length) right after the start of the picture (FF D8), as phones write things there
        byte[] plain = out.toByteArray();
        byte[] note = NOTE.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream with = new ByteArrayOutputStream();
        with.write(plain, 0, 2);
        with.write(0xFF);
        with.write(0xFE);
        with.write(0);
        with.write(note.length + 2);
        with.write(note, 0, note.length);
        with.write(plain, 2, plain.length - 2);
        return with.toByteArray();
    }

    private UUID draft(UUID who, String name) {
        UUID id = UUID.randomUUID();
        TestData.salon(jdbc, id, who);
        jdbc.update("UPDATE shops SET name = ?, owner_name = 'Ravi Sharma' WHERE id = ?", name, id);
        TestData.setUpForVisit(jdbc, id, who);
        jdbc.update("UPDATE shops SET registration_doc_type = NULL, registration_doc_file_id = NULL, licence_check_status "
                + "= NULL, licence_check_due_at = NULL WHERE id = ?", id);
        jdbc.update("UPDATE shops SET shop_video_file_id = ? WHERE id = ?", file(id, who, "SHOP_VIDEO", "video/mp4"), id);
        return id;
    }

    private void waiting() {
        Reply r = submit();
        assertThat(field(r.body(), "status")).as(r.text()).isEqualTo("PENDING_VISIT");
    }

    private void approvedFirst() {
        waiting();
        Reply r = approve(true);
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    private Reply submit() {
        return post("/shops/me/submit", Map.of("version", version()), owner);
    }

    private Reply approve(boolean sameOwner) {
        return post("/admin/shops/" + salon + "/approve", Map.of("version", version(), "sameOwner", sameOwner), admin);
    }

    private Reply insides(List<UUID> ids) {
        return put("/shops/me/photos", Map.of("version", version(), "insidePhotoFileIds", ids), owner);
    }

    private UUID photo() {
        return file(salon, owner, "SHOP_PHOTO", "image/jpeg");
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon);
    }

    /** A photo as a phone sends it, in the closed store: red, 1600 x 1200, with a note inside the file. */
    private UUID file(UUID shop, UUID by, String purpose, String contentType) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, "
                        + "uploaded_by, created_at) VALUES (?, ?, ?, ?, ?, 10, ?, ?, now())",
                id, shop, purpose, "test/" + id, contentType, id.toString().replace("-", "") + "0".repeat(32), by);
        s3.putObject(b -> b.bucket(TestContainers.BUCKET).key("test/" + id), RequestBody.fromBytes(JPEG));
        return id;
    }

    private UUID person() {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, "92" + String.format("%08d", ++phones));
        return id;
    }

    private int count(String tableAndWhere) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + tableAndWhere, Integer.class);
        return n == null ? 0 : n;
    }

    private String token(UUID who) {
        boolean admin = !"NONE".equals(jdbc.queryForObject("SELECT admin_role FROM users WHERE id = ?", String.class,
                who));
        return jwt.issue(new AuthPrincipal(who, null, null, admin), sessions.currentGeneration(who)).token();
    }

    private Reply get(String path, UUID who) {
        return call(HttpMethod.GET, path, null, who);
    }

    private Reply post(String path, Object body, UUID who) {
        return call(HttpMethod.POST, path, body, who);
    }

    private Reply put(String path, Object body, UUID who) {
        return call(HttpMethod.PUT, path, body, who);
    }

    private Reply call(HttpMethod method, String path, Object body, UUID who) {
        if (path.startsWith("/shops/me") && method != HttpMethod.GET) {
            TestData.unlockEditing(jdbc, redis);   // the code before editing a verified shop: tested in AdminIT
        }
        RestClient.RequestBodySpec spec = http.method(method).uri(path).headers(h -> {
            if (who != null) {
                h.setBearerAuth(token(who));
            }
        });
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((rq, res) -> read(res));
    }

    private static Reply read(org.springframework.http.client.ClientHttpResponse res) throws java.io.IOException {
        int status = res.getStatusCode().value();
        String text = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed = text.isBlank() ? Map.of() : JSON.readValue(text, Object.class);
        return new Reply(status, parsed, text);
    }

    private static Object field(Object json, String name) {
        return ((Map<?, ?>) json).get(name);
    }

    private record Reply(int status, Object body, String text) {
    }
}
