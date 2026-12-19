package cd.gouv.finances.signalements.report.source;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;

/** Run the native decoder outside the JVM. No paths, credentials or original metadata leave the server. */
@Slf4j
public final class HeifDecoder {
    private static final Semaphore DECODER = new Semaphore(1, true);

    private HeifDecoder() {}

    public static boolean matches(byte[] input) {
        if (input == null || input.length < 16
                || input[4] != 'f' || input[5] != 't' || input[6] != 'y' || input[7] != 'p') return false;
        return switch (new String(input, 8, 4, StandardCharsets.US_ASCII)) {
            case "heic", "heix", "hevc", "hevx", "mif1", "msf1", "heif", "heim", "heis" -> true;
            default -> false;
        };
    }

    public static SourcedPhoto convert(String uid, byte[] original) {
        if (original.length > InvoiceImage.MAX_BYTES) return SourcedPhoto.failed(uid, "oversized");
        try {
            if (!DECODER.tryAcquire(20, TimeUnit.SECONDS)) return SourcedPhoto.failed(uid, "unavailable");
            try {
                var jpeg = decode(original);
                if (jpeg.length <= InvoiceImage.MAX_BYTES && "image/jpeg".equals(InvoiceImage.type(jpeg))) {
                    return new SourcedPhoto(uid, "image/jpeg", jpeg, false, original, null);
                }
            } finally {
                DECODER.release();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return SourcedPhoto.failed(uid, "unavailable");
        } catch (IOException | ExecutionException | TimeoutException failure) {
            log.warn("HEIF conversion unavailable: {}", failure.getClass().getSimpleName());
            return SourcedPhoto.failed(uid, "unavailable");
        }
        return SourcedPhoto.failed(uid, "heif");
    }

    private static byte[] decode(byte[] input) throws IOException, InterruptedException, ExecutionException, TimeoutException {
        String script;
        try (var resource = HeifDecoder.class.getResourceAsStream("/heif_to_jpeg.py")) {
            if (resource == null) throw new IOException("HEIF decoder missing");
            script = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
        var builder = new ProcessBuilder("python3", "-I", "-c", script);
        builder.environment().clear();
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        var process = builder.start();
        // Bound the entire exchange, including a blocked pipe or a hung native codec.
        try {
            var exchange = new FutureTask<byte[]>(() -> {
                try (var sink = process.getOutputStream()) {
                    sink.write(input);
                }
                try (var source = process.getInputStream()) {
                    var jpeg = source.readNBytes(InvoiceImage.MAX_BYTES + 1);
                    if (jpeg.length > InvoiceImage.MAX_BYTES || process.waitFor() != 0) return new byte[0];
                    return jpeg;
                }
            });
            Thread.startVirtualThread(exchange);
            return exchange.get(20, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
