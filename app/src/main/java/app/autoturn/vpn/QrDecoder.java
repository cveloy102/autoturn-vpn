package app.autoturn.vpn;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Map;

/** Used on a single worker thread. Only the luminance plane of a camera frame is needed. */
final class QrDecoder {
    private final QRCodeReader reader = new QRCodeReader();
    private byte[] luminance = new byte[0];

    String frame(ByteBuffer plane, int width, int height, int rowStride, int pixelStride) {
        int side = Math.min(width, height);
        int start = plane.position() + (height - side) / 2 * rowStride + (width - side) / 2 * pixelStride;
        if (luminance.length != side * side) luminance = new byte[side * side];
        for (int y = 0; y < side; y++) {
            int row = start + y * rowStride;
            if (pixelStride == 1) {
                plane.position(row);
                plane.get(luminance, y * side, side);
            }
            else for (int x = 0; x < side; x++) luminance[y * side + x] = plane.get(row + x * pixelStride);
        }
        return read(new PlanarYUVLuminanceSource(luminance, side, side, 0, 0, side, side, false), false);
    }

    String image(int[] pixels, int width, int height) {
        return read(new RGBLuminanceSource(width, height, pixels), true);
    }

    private String read(LuminanceSource source, boolean thorough) {
        Map<DecodeHintType, ?> hints = thorough ? Map.of(DecodeHintType.TRY_HARDER, true) : Map.of();
        String text = decode(source, hints);
        return text != null ? text : decode(source.invert(), hints);
    }

    private String decode(LuminanceSource source, Map<DecodeHintType, ?> hints) {
        try {
            return reader.decode(new BinaryBitmap(new HybridBinarizer(source)), hints).getText();
        } catch (ReaderException e) {
            return null;
        }
    }
}
