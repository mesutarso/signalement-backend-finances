package cd.gouv.finances.signalements.report.export;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

/** A private, short-lived snapshot. PDFBox reads one image at a time after the transaction ends. */
final class TaxpayerPhotos implements AutoCloseable {
    private record Location(long offset, int length) { }

    private final Map<UUID, Location> locations = new HashMap<>();
    private final FileChannel file;

    TaxpayerPhotos() throws IOException {
        var path = Files.createTempFile("signalements-pieces-", ".tmp");
        try {
            file = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
        } catch (IOException failure) {
            Files.deleteIfExists(path);
            throw failure;
        }
    }

    void capture(JdbcTemplate jdbc, List<UUID> ids) {
        if (ids.isEmpty()) return;
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("select id, content from app.report_photo where id = any (?)");
            statement.setArray(1, connection.createArrayOf("uuid", ids.toArray()));
            // Bound the number of binary rows held at once by the PostgreSQL cursor.
            statement.setFetchSize(2);
            return statement;
        }, (RowCallbackHandler) row -> {
            try {
                var content = row.getBytes(2);
                locations.put(row.getObject(1, UUID.class), new Location(file.position(), content.length));
                var buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) file.write(buffer);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
        if (locations.size() != ids.size()) {
            throw new UncheckedIOException(new IOException("Incomplete photo snapshot"));
        }
    }

    byte[] read(UUID id) {
        var location = locations.get(id);
        try {
            file.position(location.offset());
            var buffer = ByteBuffer.allocate(location.length());
            while (buffer.hasRemaining()) {
                if (file.read(buffer) < 0) throw new IOException("Truncated photo snapshot");
            }
            return buffer.array();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    int size() {
        return locations.size();
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
