import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;
public class QrFixture {
    public static void main(String[] args) throws Exception {
        var matrix = new QRCodeWriter().encode(args[0], BarcodeFormat.QR_CODE, 208, 208);
        var image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 480; y++) {
            for (int x = 0; x < 640; x++) {
                boolean point = x >= 64 && x < 272 && y >= 136 && y < 344 && matrix.get(x-64,y-136);
                image.setRGB(x, y, point ? 0x000000 : 0xffffff);
            }
        }
        ImageIO.write(image, "png", new File(args[1]));
    }
}
