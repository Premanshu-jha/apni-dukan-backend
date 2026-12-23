package in.apnidukan.files.storage;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The public bucket's settings: never the main bucket, and off until all of them are there. */
class PublicPhotoBucketTest {

    private static PublicPhotoBucket bucket(String bucket, String key, String secret, String url) {
        return new PublicPhotoBucket(bucket, key, secret, url, "main-files", "http://localhost:1", "auto",
                Duration.ofSeconds(1), Duration.ofSeconds(1));
    }

    @Test
    void theMainBucketIsRefusedAtTheStart() {
        assertThatThrownBy(() -> bucket(" main-files ", "", "", "")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLIC_PHOTOS_BUCKET");
    }

    @Test
    void anySettingMissingAndItIsOff() {
        assertThat(bucket("", "", "", "").on()).isFalse();
        assertThat(bucket("photos", "k", "s", " ").on()).isFalse();
        assertThat(bucket("photos", "", "s", "https://photos.test").on()).isFalse();
        PublicPhotoBucket off = bucket("photos", "k", "", "https://photos.test");
        assertThatThrownBy(() -> off.delete("x")).isInstanceOf(IllegalStateException.class);
        off.destroy();
    }

    @Test
    void theLinkIsTheAddressAndTheName() {
        PublicPhotoBucket on = bucket("photos", "k", "s", "https://photos.test/");
        assertThat(on.on()).isTrue();
        assertThat(on.url("salons/a.jpg")).isEqualTo("https://photos.test/salons/a.jpg");
        on.destroy();
    }
}
