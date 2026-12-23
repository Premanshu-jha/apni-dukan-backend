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
        return withQr(side, 0x000000, 0xFFFFFF);
    }

    public static byte[] withLightQr(int side) throws IOException {
        return withQr(side, 0xFFFFFF, 0x101010);
    }

    private static byte[] withQr(int side, int code1, int code0) throws IOException {
        BufferedImage image = picture(7);
        try {
            BitMatrix code = new QRCodeWriter().encode("https://example.com/pay", BarcodeFormat.QR_CODE, side, side);
            for (int x = 0; x < side; x++) {
                for (int y = 0; y < side; y++) {
                    image.setRGB(300 + x, 200 + y, code.get(x, y) ? code1 : code0);
                }
            }
        } catch (WriterException e) {
            throw new IllegalStateException(e);
        }
        return jpeg(image);
    }

    /** Covered with the square corner marks of QR codes, but no code: made to keep a reader busy. */
    public static byte[] marks(int across, int down) throws IOException {
        BufferedImage image = new BufferedImage(1280, 1280, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 1280, 1280);
        int step = 1280 / Math.max(across, down);
        int unit = Math.max(1, (step - 4) / 7);
        for (int i = 0; i < across; i++) {
            for (int j = 0; j < down; j++) {
                int x = i * step + 2;
                int y = j * step + 2;
                g.setColor(Color.BLACK);
                g.fillRect(x, y, 7 * unit, 7 * unit);
                g.setColor(Color.WHITE);
                g.fillRect(x + unit, y + unit, 5 * unit, 5 * unit);
                g.setColor(Color.BLACK);
                g.fillRect(x + 2 * unit, y + 2 * unit, 3 * unit, 3 * unit);
            }
        }
        g.dispose();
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
