package in.apnidukan.salon;

import in.apnidukan.salon.service.TestPictures;
import in.apnidukan.shops.service.PublicPhotosJob;
import in.apnidukan.support.TestContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What the salon's web page says of its profile (SalonWebPageViews.WebProfile), with its public photos in a bucket of their own. */
class WebProfileIntegrationTest extends SalonPageTestBase {

    private static final String PUBLIC = "web-profile-test";
    private static final String SECRET = "a-made-up-secret-of-the-website-1";

    @DynamicPropertySource
    static void web(DynamicPropertyRegistry registry) {
        registry.add("app.public-photos.bucket", () -> PUBLIC);
        registry.add("app.public-photos.access-key", () -> TestContainers.S3_ACCESS_KEY);
        registry.add("app.public-photos.secret-key", () -> TestContainers.S3_SECRET_KEY);
        registry.add("app.public-photos.base-url", () -> "https://photos.test/");
        registry.add("app.salon.web-page.secret", () -> SECRET);
        registry.add("app.policy.partner-version", () -> "2026-12-28");
    }

    @Autowired PublicPhotosJob copies;

    @BeforeEach
    void emptyBucket() {
        try (S3Client s3 = TestContainers.s3Client()) {
            try {
                s3.createBucket(b -> b.bucket(PUBLIC));
            } catch (S3Exception there) {
                keys().forEach(k -> s3.deleteObject(b -> b.bucket(PUBLIC).key(k)));
            }
        }
    }

    private static List<String> keys() {
        try (S3Client s3 = TestContainers.s3Client()) {
            return s3.listObjectsV2(b -> b.bucket(PUBLIC)).contents().stream().map(S3Object::key).toList();
        }
    }

    /** Half a minute after the last read, so nothing kept is seen. */
    private Reply page() {
        CLOCK.advance(Duration.ofSeconds(31));
        return http.get().uri("/web/salons/" + salon).header("X-Clozest-Web-Page", SECRET).exchange((rq, res) -> read(res));
    }

    private Object profile() {
        return field(ok(page()), "profile");
    }

    private Object version() {
        return field(ok(get("/salon/page", owner)), "version");
    }

    private UUID work(int number) throws IOException {
        UUID file = UUID.fromString((String) field(ok(upload("WORK_PHOTO", owner, TestPictures.jpeg(number))), "id"));
        List<?> all = (List<?>) field(ok(post("/salon/page/photos", map("photos", List.of(map("fileId", file, "serviceId", haircut)), "agreed",
                true), owner)), "photos");
        checks.runOnce();
        return UUID.fromString((String) field(all.get(all.size() - 1), "id"));
    }

    @Test
    void theProfileWithTheNumberOnceTheOwnerAgreedAndNeverWhoWorksThere() throws IOException {
        ok(put("/salon/page/says", map("version", version(), "readyLine", "ready1"), owner));
        ok(put("/salon/page/known-for", map("version", version(), "serviceIds", List.of(facial)), owner));
        ok(put("/salon/page/good-to-know", map("version", version(), "goodToKnow", List.of("AC"), "womenStaff",
                map("staffIds", List.of(lakshmi), "saidYes", true)), owner));
        ok(put("/salon/page/landmark", map("version", version(), "landmark", "Opposite the water tank"), owner));
        UUID photo = work(1);
        copies.runOnce();
        assertThat(profile()).as("he hasn't agreed to it").isNull();
        assertThat(keys()).as("nor is a copy made").isEmpty();

        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        agree(owner, "2026-12-28");
        copies.runOnce();
        Reply r = page();
        Object p = field(ok(r), "profile");
        assertThat(field(p, "says")).isEqualTo(map("readyLine", "ready1", "ownWords", null));
        assertThat((List<?>) field(p, "knownFor")).extracting(k -> field(k, "name")).containsExactly("Facial");
        assertThat(field(p, "goodToKnow")).isEqualTo(List.of("WOMEN_STAFF", "AC"));
        assertThat(field(p, "landmark")).isEqualTo("Opposite the water tank");
        assertThat(field(p, "publicPhone")).isEqualTo(phone(owner));
        assertThat(((Map<?, ?>) p).keySet()).asString().contains("priceGroup");
        Object shown = ((List<?>) field(p, "workPhotos")).get(0);
        assertThat(field(shown, "id")).isEqualTo(photo.toString());
        assertThat(field(shown, "serviceName")).isEqualTo("Haircut");
        assertThat((String) field(shown, "url")).startsWith("https://photos.test/salons/");
        assertThat(keys()).hasSize(1);
        assertThat(r.text()).doesNotContain("Lakshmi", "Ravi", lakshmi.toString(), ravi.toString(), "bestAt", "\"woman\"", "people");
        assertThat(field(r.body(), "insidePhotoUrls")).as("not among the salon's own photos").isEqualTo(List.of());
    }

    @Test
    void aPhotoHiddenRefusedOrTakenAwayLeavesTheWebAndItsCopyGoes() throws IOException {
        agree(owner, "2026-12-28");
        UUID one = work(1);
        UUID two = work(2);
        copies.runOnce();
        assertThat((List<?>) field(profile(), "workPhotos")).hasSize(2);
        ok(post("/salons/" + salon + "/work-photos/" + one + "/reports", map("reason", "ME"), asha));
        assertThat((List<?>) field(profile(), "workPhotos")).as("at once, before the job").hasSize(1);
        assertThat(keys()).hasSize(2);
        copies.runOnce();
        assertThat(keys()).hasSize(1);
        ok(call(HttpMethod.DELETE, "/salon/page/photos/" + two, null, owner));
        assertThat((List<?>) field(profile(), "workPhotos")).isEmpty();
        copies.runOnce();
        assertThat(keys()).isEmpty();
    }

    /** Siddharth's S4: the server before knows no work photos. It deletes their copies and calls the salon done. */
    @Test
    void whatAnOlderServerTookAwayComesBackByItself() throws IOException {
        agree(owner, "2026-12-28");
        work(1);
        copies.runOnce();
        assertThat(copies.queueMissing()).as("nothing is missing").isZero();
        String key = keys().get(0);
        try (S3Client s3 = TestContainers.s3Client()) {
            s3.deleteObject(b -> b.bucket(PUBLIC).key(key));
        }
        jdbc.update("DELETE FROM public_photos");
        jdbc.update("DELETE FROM public_photo_checks");
        copies.runOnce();
        assertThat(keys()).as("nobody would look again").isEmpty();
        assertThat(copies.queueMissing()).isEqualTo(1);
        copies.runOnce();
        assertThat(keys()).hasSize(1);
        assertThat((List<?>) field(profile(), "workPhotos")).hasSize(1);
        assertThat(copies.queueMissing()).isZero();
    }

    @Test
    void theOldShowMyNumberIsNoYesForTheWeb() {
        agree(owner, "2026-12-28");
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", salon);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        jdbc.update("UPDATE salon_services SET return_after_days = 21 WHERE shop_id = ?", salon);
        ok(put("/salon/cards/NEXT_VISIT", map("design", 2, "line", "SOON", "showPhone", true), owner));
        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).as("in the app, as before").isEqualTo(phone(owner));
        Reply r = page();
        assertThat(field(field(ok(r), "profile"), "publicPhone")).isNull();
        assertThat(r.text()).doesNotContain(phone(owner));
    }
}
