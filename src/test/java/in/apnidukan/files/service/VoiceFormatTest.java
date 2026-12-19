package in.apnidukan.files.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** What a voice message is and how long it plays, from real 2-second recordings of each kind (src/test/resources/voice). */
class VoiceFormatTest {

    static byte[] recording(String name) {
        try (InputStream in = VoiceFormatTest.class.getResourceAsStream("/voice/" + name)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void everyKindPhonesRecordIsKnownWithItsLength() {
        Map<String, VoiceFormat> kinds = Map.of("chrome.webm", VoiceFormat.WEBM, "firefox.ogg", VoiceFormat.OGG,
                "recorder.m4a", VoiceFormat.MP4, "iphone.mp4", VoiceFormat.MP4, "android.aac", VoiceFormat.AAC);
        kinds.forEach((file, kind) -> {
            VoiceFormat.Voice v = VoiceFormat.read(recording(file)).orElseThrow(() -> new AssertionError(file));
            assertThat(v.format()).as(file).isEqualTo(kind);
            assertThat(v.length().toMillis()).as(file).isBetween(1_950L, 2_150L);
        });
    }

    @Test
    void aVideoATextOrAPhotoNamedLikeAVoiceMessageIsNone() {
        assertThat(VoiceFormat.read(recording("picture.webm"))).isEmpty();
        assertThat(VoiceFormat.read(recording("picture.mp4"))).isEmpty();
        assertThat(VoiceFormat.read("<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8)))
                .isEmpty();
        assertThat(VoiceFormat.read(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F',
                'I', 'F', 0, 1, 1, 0, 0, 1, 0, 1})).isEmpty();
        assertThat(VoiceFormat.read(new byte[0])).isEmpty();
        assertThat(VoiceFormat.read(new byte[64])).isEmpty();
    }

    @Test
    void aLongOneCountsEveryPiece() {
        byte[] two = recording("android.aac");
        ByteArrayOutputStream long_ = new ByteArrayOutputStream();
        for (int i = 0; i < 100; i++) {
            long_.writeBytes(two);
        }
        assertThat(VoiceFormat.read(long_.toByteArray()).orElseThrow().length().toSeconds()).isBetween(200L, 215L);
    }

    @Test
    void cutOffOrScrambledFilesNeverFailOrHang() {
        List<byte[]> all = List.of(recording("chrome.webm"), recording("firefox.ogg"), recording("recorder.m4a"),
                recording("iphone.mp4"), recording("android.aac"), recording("picture.mp4"));
        Random random = new Random(20261219);
        for (int i = 0; i < 20_000; i++) {
            byte[] b = all.get(random.nextInt(all.size()));
            b = Arrays.copyOf(b, 1 + random.nextInt(b.length));
            for (int k = random.nextInt(12); k > 0; k--) {
                b[random.nextInt(Math.min(b.length, 600))] = (byte) random.nextInt();
            }
            VoiceFormat.read(b).ifPresent(v -> assertThat(v.length()).isPositive());
        }
    }
}
