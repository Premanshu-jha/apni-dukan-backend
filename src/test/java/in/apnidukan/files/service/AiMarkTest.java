package in.apnidukan.files.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** The mark AI picture tools leave in a file. */
class AiMarkTest {

    @Test
    void theMarkIsFoundWhereverItIsInTheFile() {
        for (String said : new String[] {
            "http://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia",
            "xx compositeWithTrainedAlgorithmicMedia yy", "trainedAlgorithmicMedia"}) {
            assertThat(AiMark.in(said.getBytes(StandardCharsets.US_ASCII))).as(said).isTrue();
        }
    }

    @Test
    void aCamerasOwnMarkOrNoneSaysNothing() {
        for (String said : new String[] {"", "c2pa digitalCapture", "trainedAlgorithmicMedi", "trainedAlgorithmicMedi4"}) {
            assertThat(AiMark.in(said.getBytes(StandardCharsets.US_ASCII))).as(said).isFalse();
        }
    }
}
