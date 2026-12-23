package in.apnidukan.salon.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.qrcode.QRCodeMultiReader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Whether a phone could read a QR code on a picture, as large as customers get it. Read by code, not by the AI: a customer
 * who scans one leaves for a page or a payment nobody checked. What it says is never kept.
 */
final class QrCodes {

    private QrCodes() {
    }

    static boolean readable(byte[] jpeg) {
        BufferedImage image;
        try {
            image = ImageIO.read(new ByteArrayInputStream(jpeg));
        } catch (IOException e) {
            return false;
        }
        if (image == null) {
            return false;
        }
        int w = image.getWidth();
        int h = image.getHeight();
        RGBLuminanceSource pixels = new RGBLuminanceSource(w, h, image.getRGB(0, 0, w, h, null, 0, w));
        try {
            return new QRCodeMultiReader().decodeMultiple(new BinaryBitmap(new HybridBinarizer(pixels)),
                    Map.of(DecodeHintType.TRY_HARDER, true, DecodeHintType.POSSIBLE_FORMATS,
                            List.of(BarcodeFormat.QR_CODE))).length > 0;
        } catch (ReaderException e) {
            return false;   // none found
        }
    }
}
