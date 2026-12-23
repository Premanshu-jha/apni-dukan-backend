package in.apnidukan.salon.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** A code a customer's phone could read, on a picture as customers get it. */
class QrCodesTest {

    @Test
    void aCodeOnThePictureIsFoundAlsoASmallOne() throws IOException {
        assertThat(QrCodes.look(TestPictures.jpeg(1))).isEqualTo(QrCodes.Found.NONE);
        assertThat(QrCodes.look(TestPictures.withQr(600))).isEqualTo(QrCodes.Found.CODE);
        assertThat(QrCodes.look(TestPictures.withQr(160))).isEqualTo(QrCodes.Found.CODE);
    }

    @Test
    void aLightCodeOnADarkGroundIsFoundToo() throws IOException {
        assertThat(QrCodes.look(TestPictures.withLightQr(500))).isEqualTo(QrCodes.Found.CODE);
    }

    /** Written before the count of marks: the reader alone never came back from it. */
    @Test
    void aPictureCoveredWithCornerMarksDoesntKeepTheCheckBusy() throws IOException {
        for (int across : new int[] {40, 20, 6}) {
            byte[] marks = TestPictures.marks(across, across);
            assertThat(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> QrCodes.look(marks))).as(across + " x " + across)
                    .isEqualTo(QrCodes.Found.MANY_MARKS);
        }
        byte[] most = TestPictures.marks(5, 4);   // as many as are still tried
        assertThat(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> QrCodes.look(most))).isNotEqualTo(
                QrCodes.Found.CODE);
    }

    @Test
    void whatIsntAPictureHasNone() {
        assertThat(QrCodes.look(new byte[] {1, 2, 3})).isEqualTo(QrCodes.Found.NONE);
    }
}
