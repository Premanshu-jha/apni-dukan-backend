package in.apnidukan.salon.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/** A code a customer's phone could read, on a picture as customers get it. */
class QrCodesTest {

    @Test
    void aCodeOnThePictureIsFoundAlsoASmallOne() throws IOException {
        assertThat(QrCodes.readable(TestPictures.jpeg(1))).isFalse();
        assertThat(QrCodes.readable(TestPictures.withQr(600))).isTrue();
        assertThat(QrCodes.readable(TestPictures.withQr(160))).isTrue();
    }

    @Test
    void aPictureCoveredWithCornerMarksDoesntKeepTheCheckBusy() throws IOException {
        byte[] marks = TestPictures.marks(40, 40);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> QrCodes.readable(marks));
    }

    @Test
    void whatIsntAPictureHasNone() {
        assertThat(QrCodes.readable(new byte[] {1, 2, 3})).isFalse();
    }
}
