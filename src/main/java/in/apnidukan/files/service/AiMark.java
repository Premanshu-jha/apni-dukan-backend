package in.apnidukan.files.service;

import java.nio.charset.StandardCharsets;

/**
 * The mark AI picture tools leave inside a file: the IPTC "digital source type" trainedAlgorithmicMedia, or
 * compositeWithTrainedAlgorithmicMedia for a photo partly made so. It is plain text both in XMP and in Content Credentials
 * (C2PA), so it is looked for as text, in any case of letters. A file without it says nothing either way.
 */
final class AiMark {

    private static final byte[] MARK = "trainedalgorithmicmedia".getBytes(StandardCharsets.US_ASCII);

    private AiMark() {
    }

    static boolean in(byte[] file) {
        for (int i = 0; i <= file.length - MARK.length; i++) {
            int j = 0;
            while (j < MARK.length && lower(file[i + j]) == MARK[j]) {
                j++;
            }
            if (j == MARK.length) {
                return true;
            }
        }
        return false;
    }

    private static byte lower(byte b) {
        return b >= 'A' && b <= 'Z' ? (byte) (b + 32) : b;
    }
}
