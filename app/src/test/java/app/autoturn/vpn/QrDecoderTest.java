package app.autoturn.vpn;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import org.junit.Test;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.Assert.*;

public class QrDecoderTest {
    private static final String LINK = "qwdtt://config?peer=vpn.example%3A56002&hashes=abcdefgh_12345678&pass=fixture-only&name=Router";
    private final QrDecoder decoder = new QrDecoder();

    @Test public void cameraWithPaddingRotationAndStride() throws Exception {
        BitMatrix code = new QRCodeWriter().encode(LINK, BarcodeFormat.QR_CODE, 400, 400);
        for (int stride : new int[]{1, 2}) {
            int row = 640 * stride + 16;
            byte[] data = new byte[row * 480];
            Arrays.fill(data, (byte) 255);
            for (int y = 0; y < 400; y++) for (int x = 0; x < 400; x++)
                if (code.get(y, 399 - x)) data[(y + 40) * row + (120 + x) * stride] = 0;
            assertEquals(LINK, decoder.frame(ByteBuffer.wrap(data), 640, 480, row, stride));
        }
    }

    @Test public void screenshotAndInvertedScreenshot() throws Exception {
        BitMatrix code = new QRCodeWriter().encode(LINK, BarcodeFormat.QR_CODE, 400, 400);
        int[] pixels = new int[720 * 1280];
        assertNull(decoder.image(pixels, 720, 1280));
        for (int background : new int[]{0xff111111, 0xffeeeeee}) {
            Arrays.fill(pixels, background);
            for (int y = 0; y < 400; y++) for (int x = 0; x < 400; x++)
                if (code.get(x, y)) pixels[(y + 560) * 720 + x + 160] = background ^ 0xffffff;
            String value = decoder.image(pixels, 720, 1280);
            assertEquals(LINK, value);
            assertTrue(ProfileImporter.parseQr(value).lastResort);
        }
    }

    @Test public void rejectsUrlsBundlesAndLists() {
        for (String value : new String[]{"https://example.com", "vpn://example", LINK + "\n" + LINK,
                "{\"autoturnProfiles\":[]}", " "}) {
            assertThrows(Exception.class, () -> ProfileImporter.parseQr(value));
        }
    }
}
