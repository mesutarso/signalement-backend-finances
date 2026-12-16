package cd.gouv.finances.signalements.report.source;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** Inspect dimensions without decoding the full raster or writing a temporary file. */
public final class InvoiceImage {
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    private InvoiceImage() {}

    public static String type(byte[] bytes) {
        if (bytes == null || bytes.length < 12) return null;
        if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F') return webp(bytes);
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                var mime = switch (reader.getFormatName().toLowerCase(java.util.Locale.ROOT)) {
                    case "jpeg" -> "image/jpeg";
                    case "png" -> "image/png";
                    default -> null;
                };
                if (mime == null) return null;
                reader.setInput(input, true, true);
                return valid(reader.getWidth(0), reader.getHeight(0)) ? mime : null;
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    private static boolean valid(int width, int height) {
        return width > 0 && height > 0 && width <= 16384 && height <= 16384 && (long) width * height <= 50_000_000;
    }

    private static String webp(byte[] bytes) {
        if (bytes.length < 30) return null;
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.getInt(4) != bytes.length - 8 || buffer.getInt(8) != 0x50424557
                || buffer.getInt(16) < 5 || buffer.getInt(16) > bytes.length - 20) return null;
        boolean ok = switch (new String(bytes, 12, 4, java.nio.charset.StandardCharsets.US_ASCII)) {
            case "VP8 " -> bytes[23] == (byte) 0x9d && bytes[24] == 1 && bytes[25] == 42
                    && valid(buffer.getShort(26) & 0x3fff, buffer.getShort(28) & 0x3fff);
            case "VP8L" -> bytes[20] == 47 && valid(1 + (buffer.getInt(21) & 0x3fff), 1 + ((buffer.getInt(21) >>> 14) & 0x3fff));
            case "VP8X" -> buffer.getInt(16) == 10 && bytes.length > 38 && (bytes[20] & 2) == 0
                    && valid(1 + (buffer.getInt(24) & 0xffffff), 1 + (buffer.getInt(27) & 0xffffff));
            default -> false;
        };
        return ok ? "image/webp" : null;
    }
}
