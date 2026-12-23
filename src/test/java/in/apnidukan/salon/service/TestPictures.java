package in.apnidukan.salon.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Pictures for the tests of own card pictures. */
public final class TestPictures {

    private TestPictures() {
    }

    /** Another picture for every number. */
    public static byte[] jpeg(int number) throws IOException {
        return jpeg(picture(number));
    }

    public static byte[] withQr(int side) throws IOException {
        BufferedImage image = picture(7);
        try {
            BitMatrix code = new QRCodeWriter().encode("https://example.com/pay", BarcodeFormat.QR_CODE, side, side);
            for (int x = 0; x < side; x++) {
                for (int y = 0; y < side; y++) {
                    image.setRGB(300 + x, 200 + y, code.get(x, y) ? 0x000000 : 0xFFFFFF);
                }
            }
        } catch (WriterException e) {
            throw new IllegalStateException(e);
        }
        return jpeg(image);
    }

    private static BufferedImage picture(int number) {
        BufferedImage image = new BufferedImage(1200, 1000, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(150, 170, 200));
        g.fillRect(0, 0, 1200, 1000);
        g.setColor(Color.ORANGE);
        g.fillOval(20 + 9 * number, 30, 90, 90);
        g.dispose();
        return image;
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    /** The same picture with a text inside the file, after its first two bytes, as tools and phones write there. */
    public static byte[] saying(byte[] jpeg, String text) {
        byte[] note = text.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        out.write(0xFF);
        out.write(0xFE);
        out.write(0);
        out.write(note.length + 2);
        out.write(note, 0, note.length);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }
}
