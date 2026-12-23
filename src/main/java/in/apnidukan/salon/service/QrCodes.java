package in.apnidukan.salon.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.NotFoundException;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.qrcode.QRCodeMultiReader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Whether a phone could read a QR code on a picture, as large as customers get it, dark on light or light on dark. Read by
 * code, not by the AI: a customer who scans one leaves for a page or a payment nobody checked. What it says is never kept.
 *
 * <p>The reader tries every three of the square corner marks it finds and has no limit of its own: a picture covered with
 * marks would keep it busy for hours. So we count the marks first, more generously than it does, and don't ask it above
 * {@link #MOST_MARKS}: such a picture isn't plainly fine, and the bigger model looks at it.
 */
final class QrCodes {

    /** Six codes have 18. */
    static final int MOST_MARKS = 20;

    enum Found {
        NONE, CODE,
        /** Too many corner marks to try them all. */
        MANY_MARKS
    }

    private QrCodes() {
    }

    static Found look(byte[] jpeg) {
        BufferedImage image;
        try {
            image = ImageIO.read(new ByteArrayInputStream(jpeg));
        } catch (IOException e) {
            return Found.NONE;
        }
        if (image == null) {
            return Found.NONE;
        }
        int w = image.getWidth();
        int h = image.getHeight();
        LuminanceSource pixels = new RGBLuminanceSource(w, h, image.getRGB(0, 0, w, h, null, 0, w));
        Found dark = look(pixels);
        Found light = dark == Found.CODE ? dark : look(pixels.invert());
        return light == Found.NONE ? dark : light;
    }

    private static Found look(LuminanceSource pixels) {
        BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(pixels));
        try {
            int marks = marks(bitmap.getBlackMatrix());
            if (marks < 3) {
                return Found.NONE;
            }
            if (marks > MOST_MARKS) {
                return Found.MANY_MARKS;
            }
            return new QRCodeMultiReader().decodeMultiple(bitmap, Map.of(DecodeHintType.TRY_HARDER, true,
                    DecodeHintType.POSSIBLE_FORMATS, List.of(BarcodeFormat.QR_CODE))).length > 0 ? Found.CODE : Found.NONE;
        } catch (NotFoundException e) {
            return Found.NONE;
        } catch (ReaderException e) {
            return Found.NONE;   // looked like one, and isn't
        }
    }

    /** Dark, light, dark (three times as wide), light, dark: across, and down through its middle. Stops one above the most. */
    static int marks(BitMatrix black) {
        List<double[]> found = new ArrayList<>();
        int w = black.getWidth();
        int[] run = new int[5];
        for (int y = 0; y < black.getHeight(); y++) {
            java.util.Arrays.fill(run, 0);
            int state = 0;
            for (int x = 0; x <= w; x++) {
                boolean dark = x < w && black.get(x, y);
                if (dark == (state % 2 == 0) && x < w) {
                    run[state]++;
                    continue;
                }
                if (state == 0 && run[0] == 0) {
                    continue;   // light before the first dark
                }
                if (state < 4) {
                    run[++state] = 1;
                    continue;
                }
                double unit = unit(run);
                if (unit > 0) {
                    int middle = x - run[4] - run[3] - run[2] / 2 - 1;
                    if (down(black, middle, y, unit) && isNew(found, middle, y, unit)) {
                        found.add(new double[] {middle, y, unit});
                        if (found.size() > MOST_MARKS) {
                            return found.size();
                        }
                    }
                }
                // The next one may begin with this one's last two dark runs
                run[0] = run[2];
                run[1] = run[3];
                run[2] = run[4];
                run[3] = 1;
                run[4] = 0;
                state = 3;
            }
        }
        return found.size();
    }

    /** The width of one unit when the five runs are 1:1:3:1:1, give or take a good half; else 0. */
    private static double unit(int[] run) {
        int total = 0;
        for (int r : run) {
            if (r == 0) {
                return 0;
            }
            total += r;
        }
        if (total < 7) {
            return 0;
        }
        double unit = total / 7.0;
        double most = unit * 0.6;
        return Math.abs(unit - run[0]) < most && Math.abs(unit - run[1]) < most && Math.abs(3 * unit - run[2]) < 3 * most
                && Math.abs(unit - run[3]) < most && Math.abs(unit - run[4]) < most ? unit : 0;
    }

    private static boolean down(BitMatrix black, int x, int y, double unit) {
        if (x < 0 || x >= black.getWidth() || !black.get(x, y)) {
            return false;
        }
        int[] run = new int[5];
        int most = (int) Math.ceil(unit * 8);
        int at = y;
        for (int part = 2; part >= 0; part--) {
            boolean dark = part % 2 == 0;
            while (at >= 0 && black.get(x, at) == dark && run[part] <= most) {
                run[part]++;
                at--;
            }
        }
        at = y + 1;
        for (int part = 2; part < 5; part++) {
            boolean dark = part % 2 == 0;
            while (at < black.getHeight() && black.get(x, at) == dark && run[part] <= most) {
                run[part]++;
                at++;
            }
        }
        return unit(run) > 0;
    }

    private static boolean isNew(List<double[]> found, int x, int y, double unit) {
        return found.stream().noneMatch(f -> Math.abs(f[0] - x) <= f[2] + unit && Math.abs(f[1] - y) <= 3 * (f[2] + unit) / 2);
    }
}
