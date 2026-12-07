import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/** Exact RGB comparison. A mismatch is pink over the dimmed actual screenshot. */
class CompareImages {
    private static BufferedImage read(String file) throws IOException {
        BufferedImage image = ImageIO.read(Path.of(file).toFile());
        if (image == null) throw new IOException("Not a readable image: " + file);
        return image;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Expected: reference.png actual.png diff.png");
        var expected = read(args[0]);
        var actual = read(args[1]);
        int width = Math.max(expected.getWidth(), actual.getWidth());
        int height = Math.max(expected.getHeight(), actual.getHeight());
        var diff = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int changed = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                boolean inActual = x < actual.getWidth() && y < actual.getHeight();
                boolean inExpected = x < expected.getWidth() && y < expected.getHeight();
                int pixel = inActual ? actual.getRGB(x, y) & 0xFFFFFF : 0;
                if (inActual && inExpected && pixel == (expected.getRGB(x, y) & 0xFFFFFF)) {
                    diff.setRGB(x, y, (pixel & 0xFCFCFC) >>> 2);
                } else {
                    diff.setRGB(x, y, 0xFF4081);
                    changed++;
                }
            }
        }
        if (changed != 0) {
            ImageIO.write(diff, "png", Path.of(args[2]).toFile());
            System.err.printf("FAIL: %d changed pixels; diff: %s%n", changed, args[2]);
            System.exit(1);
        }
        System.out.printf("PASS: %s matches %s (%dx%d)%n", args[1], args[0], width, height);
    }
}
