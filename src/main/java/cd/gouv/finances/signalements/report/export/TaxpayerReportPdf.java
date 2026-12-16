package cd.gouv.finances.signalements.report.export;

import cd.gouv.finances.signalements.report.export.WriteTaxpayerReport.Export;
import cd.gouv.finances.signalements.report.export.WriteTaxpayerReport.Invoice;
import cd.gouv.finances.signalements.report.letter.LetterAnnexDocument;
import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination;
import org.springframework.stereotype.Component;

@Component
public class TaxpayerReportPdf {
    private static final float WIDTH = PDRectangle.A4.getWidth();
    private static final float MARGIN = 44;
    private static final float CONTENT = WIDTH - 2 * MARGIN;
    private static final float RIGHT = WIDTH - MARGIN;
    private static final float CELL_PADDING = 8;
    private static final float LINE_HEIGHT = 12.5f;
    private static final float ROW_PADDING = 13;
    private static final float TABLE_HEADER_HEIGHT = 26;
    private static final float TABLE_BOTTOM = 55;
    private static final List<Column> COLUMNS = List.of(
            new Column("Facture", 116, false),
            new Column("Montant TTC", 89, true),
            new Column("Constat", 230, false),
            new Column("Pièces", CONTENT - 435, false));
    private static final Color INK = new Color(0x212321);
    private static final Color MUTED = new Color(0x50534F);
    private static final Color RULE = new Color(0xC9CBC7);
    private static final Color TABLE_HEADER = new Color(0xEFF0ED);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu");
    private static final DateTimeFormatter EDITION = DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.FRENCH)
            .withZone(WriteTaxpayerReport.KINSHASA);
    private static final long MAX_IMAGE_PIXELS = 24_000_000;

    private record Fonts(PDFont body, PDFont bold) { }
    private record Column(String label, float width, boolean alignRight) { }
    private record TextLine(String value, PDFont font, float size, Color color) { }
    private record Photo(PDImageXObject image, PDPage page) { }
    private record Row(Invoice invoice, List<List<TextLine>> cells, List<Photo> photos) {
        int lineCount() {
            return cells.stream().mapToInt(List::size).max().orElseThrow();
        }
    }
    private record RowFragment(Row row, int offset, int lines) {
        float height() {
            return ROW_PADDING + lines * LINE_HEIGHT;
        }
    }

    public void write(OutputStream output, Export export, List<Invoice> invoices,
                      Function<UUID, byte[]> readPhoto) throws IOException {
        try (var document = new PDDocument(IOUtils.createTempFileOnlyStreamCache());
             var fontData = PDDocument.class.getResourceAsStream("/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
            if (fontData == null) throw new IOException("The PDF text font could not be loaded");
            var fonts = new Fonts(PDType0Font.load(document, fontData),
                    new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD));
            var taxpayer = show(export.company(), export.nif() == null ? "Contribuable" : "Contribuable " + export.nif());
            document.getDocumentInformation().setTitle("Factures signalées - " + taxpayer);
            document.getDocumentInformation().setCustomMetadataValue("ReportReference", export.reference().toString());

            var rows = new ArrayList<Row>();
            for (var invoice : invoices) {
                rows.add(row(document, fonts, invoice, readPhoto));
            }

            var firstPage = new PDPage(PDRectangle.A4);
            document.addPage(firstPage);
            float firstTableTop;
            try (var canvas = new PDPageContentStream(document, firstPage)) {
                firstTableTop = opening(canvas, fonts, export, taxpayer, rows.size());
            }
            var taxpayerLines = lines(fonts.body(), 13, INK, CONTENT, taxpayer);
            var continuationTop = 753 - 15 * taxpayerLines.size();
            var sheets = paginate(rows, firstTableTop, continuationTop);
            var tablePages = new ArrayList<PDPage>();
            tablePages.add(firstPage);
            for (var index = 1; index < sheets.size(); index++) {
                var page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                tablePages.add(page);
            }

            var annexNumbers = new HashMap<PDPage, Integer>();
            for (var row : rows) {
                for (var photo : row.photos()) {
                    document.addPage(photo.page());
                    annexNumbers.put(photo.page(), document.getNumberOfPages());
                }
            }
            for (var index = 0; index < sheets.size(); index++) {
                var page = tablePages.get(index);
                try (var canvas = new PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                    if (index > 0) {
                        text(canvas, fonts.bold(), 10, MARGIN, 788, "FACTURES SIGNALÉES", MUTED);
                        drawLines(canvas, taxpayerLines, MARGIN, 765, 15);
                    }
                    var y = tableHeader(canvas, fonts, index == 0 ? firstTableTop : continuationTop);
                    for (var fragment : sheets.get(index)) {
                        var photos = fragment.row().photos();
                        var firstAnnex = photos.isEmpty() ? 0 : annexNumbers.get(photos.getFirst().page());
                        y = tableRow(canvas, page, fonts, fragment, y, firstAnnex);
                    }
                    footer(canvas, fonts, export.nif(), index + 1, document.getNumberOfPages());
                }
            }
            for (var row : rows) {
                writeAnnexes(document, fonts, export.nif(), row, annexNumbers);
            }
            document.save(output);
        }
    }

    private static float opening(PDPageContentStream canvas, Fonts fonts, Export export, String company, int count)
            throws IOException {
        text(canvas, fonts.bold(), 10, MARGIN, 788, "MINISTÈRE DES FINANCES", INK);
        rightText(canvas, fonts.body(), 10, RIGHT, 788, EDITION.format(export.issuedAt()), MUTED);
        rule(canvas, 774);
        var y = drawLines(canvas, lines(fonts.body(), 29, INK, CONTENT, company), MARGIN, 734, 34) - 3;
        text(canvas, fonts.bold(), 9, MARGIN, y, "NIF", MUTED);
        var recipientX = MARGIN + 170;
        text(canvas, fonts.bold(), 9, recipientX, y, "Service destinataire", MUTED);
        var nifEnd = drawLines(canvas, lines(fonts.body(), 11, INK, 154, show(export.nif(), "Non renseigné")), MARGIN, y - 17, 14);
        var recipientEnd = drawLines(canvas, lines(fonts.body(), 11, INK, RIGHT - recipientX,
                show(export.recipient(), "Service non renseigné")), recipientX, y - 17, 14);
        y = Math.min(nifEnd, recipientEnd) - 20;
        text(canvas, fonts.bold(), 16, MARGIN, y, "Factures signalées", INK);
        rightText(canvas, fonts.body(), 10, RIGHT, y,
                count == 1 ? "1 signalement validé" : count + " signalements validés", MUTED);
        return y - 16;
    }

    private static Row row(PDDocument document, Fonts fonts, Invoice invoice, Function<UUID, byte[]> readPhoto)
            throws IOException {
        var photos = new ArrayList<Photo>();
        for (var id : invoice.photoIds()) {
            var image = image(document, readPhoto.apply(id));
            if (image != null) photos.add(new Photo(image, new PDPage(PDRectangle.A4)));
        }
        var invoiceCell = new ArrayList<TextLine>();
        add(invoiceCell, fonts.bold(), 9.5f, INK, 0, show(invoice.number(), "Sans numéro"));
        add(invoiceCell, fonts.body(), 9, MUTED, 0, date(invoice.invoiceDate()));
        add(invoiceCell, fonts.body(), 8.5f, MUTED, 0, "Signalement " + invoice.reference());

        var amountCell = new ArrayList<TextLine>();
        add(amountCell, fonts.bold(), 9.5f, INK, 1, amount(invoice.amount(), invoice.currency()));
        if (invoice.vatAmount() != null && !invoice.vatAmount().isBlank()) {
            add(amountCell, fonts.body(), 8.5f, MUTED, 1, "TVA " + amount(invoice.vatAmount(), invoice.currency()));
        }

        var findingCell = new ArrayList<TextLine>();
        var finding = LetterAnnexDocument.findingLabel(invoice.finding());
        if (!finding.isBlank()) add(findingCell, fonts.bold(), 9.5f, INK, 2, finding);
        var description = invoice.description();
        if (description != null && !description.strip().replaceFirst("[.]$", "").equalsIgnoreCase(finding)) {
            add(findingCell, fonts.body(), 9.5f, INK, 2, description);
        }
        if (findingCell.isEmpty()) add(findingCell, fonts.body(), 9, MUTED, 2, "Non renseigné");

        var evidenceCell = new ArrayList<TextLine>();
        if (photos.isEmpty()) {
            var label = invoice.photoIds().isEmpty() ? "Photo absente" : "Photo illisible";
            add(evidenceCell, fonts.body(), 8.5f, MUTED, 3, label);
        } else {
            // The page reference is filled in after the table has been paginated.
            evidenceCell.add(new TextLine("", fonts.bold(), 9, INK));
            if (invoice.incomplete() || photos.size() < invoice.photoIds().size()) {
                add(evidenceCell, fonts.body(), 8.5f, MUTED, 3, "Pièces incomplètes");
            }
        }
        return new Row(invoice, List.of(invoiceCell, amountCell, findingCell, evidenceCell), photos);
    }

    private static List<List<RowFragment>> paginate(List<Row> rows, float firstTableTop, float continuationTop) {
        var sheets = new ArrayList<List<RowFragment>>();
        var sheet = new ArrayList<RowFragment>();
        sheets.add(sheet);
        var y = firstTableTop - TABLE_HEADER_HEIGHT;
        for (var row : rows) {
            var offset = 0;
            var lineCount = row.lineCount();
            while (offset < lineCount) {
                var capacity = availableLines(y);
                if (capacity == 0 || (capacity < lineCount && offset == 0 && !sheet.isEmpty())) {
                    sheet = new ArrayList<>();
                    sheets.add(sheet);
                    y = continuationTop - TABLE_HEADER_HEIGHT;
                    capacity = availableLines(y);
                }
                var fragment = new RowFragment(row, offset, Math.min(capacity, lineCount - offset));
                sheet.add(fragment);
                y -= fragment.height();
                offset += fragment.lines();
            }
        }
        return sheets;
    }

    private static int availableLines(float y) {
        return Math.max(0, (int) ((y - TABLE_BOTTOM - ROW_PADDING) / LINE_HEIGHT));
    }

    private static float tableHeader(PDPageContentStream canvas, Fonts fonts, float y) throws IOException {
        canvas.setNonStrokingColor(TABLE_HEADER);
        canvas.addRect(MARGIN, y - TABLE_HEADER_HEIGHT, CONTENT, TABLE_HEADER_HEIGHT);
        canvas.fill();
        var x = MARGIN;
        for (var column : COLUMNS) {
            cellText(canvas, column, new TextLine(column.label(), fonts.bold(), 9.5f, INK), x, y - 16);
            x += column.width();
        }
        return y - TABLE_HEADER_HEIGHT;
    }

    private static float tableRow(PDPageContentStream canvas, PDPage page, Fonts fonts, RowFragment fragment, float y,
                                  int firstAnnex) throws IOException {
        var x = MARGIN;
        for (var index = 0; index < COLUMNS.size(); index++) {
            var column = COLUMNS.get(index);
            var lines = fragment.row().cells().get(index);
            for (var lineIndex = fragment.offset();
                 lineIndex < Math.min(lines.size(), fragment.offset() + fragment.lines()); lineIndex++) {
                var baseline = y - 15 - (lineIndex - fragment.offset()) * LINE_HEIGHT;
                if (index == COLUMNS.size() - 1 && lineIndex == 0 && firstAnnex > 0) {
                    var photos = fragment.row().photos();
                    var pageText = "p. " + firstAnnex;
                    if (photos.size() > 1) pageText += " à " + (firstAnnex + photos.size() - 1);
                    var label = new TextLine(pageText, fonts.bold(), 9, INK);
                    cellText(canvas, column, label, x, baseline);
                    link(page, photos.getFirst().page(), x + CELL_PADDING, baseline,
                            width(label.font(), label.size(), label.value()));
                } else {
                    cellText(canvas, column, lines.get(lineIndex), x, baseline);
                }
            }
            x += column.width();
        }
        var bottom = y - fragment.height();
        rule(canvas, bottom);
        return bottom;
    }

    private static void link(PDPage page, PDPage target, float x, float baseline, float width) throws IOException {
        var destination = new PDPageFitDestination();
        destination.setPage(target);
        var border = new PDBorderStyleDictionary();
        border.setStyle(PDBorderStyleDictionary.STYLE_UNDERLINE);
        border.setWidth(0.5f);
        var link = new PDAnnotationLink();
        link.setDestination(destination);
        link.setBorderStyle(border);
        link.setRectangle(new PDRectangle(x, baseline - 2, width, 12));
        page.getAnnotations().add(link);
    }

    private static void writeAnnexes(PDDocument document, Fonts fonts, String nif, Row row,
                                     Map<PDPage, Integer> pageNumbers) throws IOException {
        for (var index = 0; index < row.photos().size(); index++) {
            var photo = row.photos().get(index);
            try (var canvas = new PDPageContentStream(document, photo.page())) {
                text(canvas, fonts.bold(), 10, MARGIN, 788, "PIÈCES JUSTIFICATIVES", MUTED);
                rule(canvas, 774);
                var number = row.invoice().number();
                var title = number == null || number.isBlank() ? "Facture sans numéro" : "Facture " + number.strip();
                var y = drawLines(canvas, lines(fonts.body(), 23, INK, CONTENT, title), MARGIN, 739, 27);
                var details = "Signalement " + row.invoice().reference();
                if (row.photos().size() > 1) details += "  |  Photo " + (index + 1) + " sur " + row.photos().size();
                y = drawLines(canvas, lines(fonts.body(), 10, MUTED, CONTENT, details), MARGIN, y + 5, 14);
                drawImage(canvas, photo.image(), y - 11);
                footer(canvas, fonts, nif, pageNumbers.get(photo.page()), document.getNumberOfPages());
            }
        }
    }

    private static PDImageXObject image(PDDocument document, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) return null;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS) return null;
                if ("JPEG".equalsIgnoreCase(reader.getFormatName())) {
                    return JPEGFactory.createFromByteArray(document, bytes);
                }
                var decoded = reader.read(0);
                return decoded == null ? null : LosslessFactory.createFromImage(document, decoded);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException invalidImage) {
            return null;
        }
    }

    private static void drawImage(PDPageContentStream canvas, PDImageXObject image, float top) throws IOException {
        var scale = Math.min(CONTENT / image.getWidth(), (top - TABLE_BOTTOM) / image.getHeight());
        var width = image.getWidth() * scale;
        var height = image.getHeight() * scale;
        canvas.drawImage(image, (WIDTH - width) / 2, top - height, width, height);
    }

    private static void footer(PDPageContentStream canvas, Fonts fonts, String nif, int page, int total) throws IOException {
        rule(canvas, 44);
        if (nif != null) text(canvas, fonts.body(), 8.5f, MARGIN, 29, supported(fonts.body(), "NIF " + nif), MUTED);
        rightText(canvas, fonts.body(), 8.5f, RIGHT, 29, page + " / " + total, MUTED);
    }

    private static void rule(PDPageContentStream canvas, float y) throws IOException {
        canvas.setStrokingColor(RULE);
        canvas.setLineWidth(0.5f);
        canvas.moveTo(MARGIN, y);
        canvas.lineTo(RIGHT, y);
        canvas.stroke();
    }

    private static void add(List<TextLine> cell, PDFont font, float size, Color color, int column, String value)
            throws IOException {
        cell.addAll(lines(font, size, color, COLUMNS.get(column).width() - 2 * CELL_PADDING, value));
    }

    private static List<TextLine> lines(PDFont font, float size, Color color, float maxWidth, String value)
            throws IOException {
        var result = new ArrayList<TextLine>();
        var current = new StringBuilder();
        for (var word : supported(font, value).split(" ")) {
            var candidate = current.isEmpty() ? word : current + " " + word;
            if (width(font, size, candidate) <= maxWidth) {
                current.setLength(0);
                current.append(candidate);
                continue;
            }
            if (!current.isEmpty()) {
                result.add(new TextLine(current.toString(), font, size, color));
                current.setLength(0);
            }
            for (var point : word.codePoints().toArray()) {
                var next = current.toString() + new String(Character.toChars(point));
                if (width(font, size, next) > maxWidth) {
                    result.add(new TextLine(current.toString(), font, size, color));
                    current.setLength(0);
                }
                current.appendCodePoint(point);
            }
        }
        if (!current.isEmpty()) result.add(new TextLine(current.toString(), font, size, color));
        return result;
    }

    private static float drawLines(PDPageContentStream canvas, List<TextLine> lines, float x, float y, float leading)
            throws IOException {
        for (var line : lines) {
            text(canvas, line.font(), line.size(), x, y, line.value(), line.color());
            y -= leading;
        }
        return y;
    }

    private static void cellText(PDPageContentStream canvas, Column column, TextLine line, float x, float y)
            throws IOException {
        if (column.alignRight()) {
            rightText(canvas, line.font(), line.size(), x + column.width() - CELL_PADDING, y, line.value(), line.color());
        } else {
            text(canvas, line.font(), line.size(), x + CELL_PADDING, y, line.value(), line.color());
        }
    }

    private static void rightText(PDPageContentStream canvas, PDFont font, float size, float x, float y,
                                  String value, Color color) throws IOException {
        text(canvas, font, size, x - width(font, size, value), y, value, color);
    }

    private static float width(PDFont font, float size, String value) throws IOException {
        return font.getStringWidth(value) * size / 1000;
    }

    private static void text(PDPageContentStream canvas, PDFont font, float size, float x, float y,
                             String value, Color color) throws IOException {
        canvas.beginText();
        canvas.setFont(font, size);
        canvas.setNonStrokingColor(color);
        canvas.newLineAtOffset(x, y);
        canvas.showText(value);
        canvas.endText();
    }

    private static String supported(PDFont font, String value) throws IOException {
        var clean = value.replaceAll("[\\p{C}\\p{Z}]+", " ").strip();
        try {
            font.encode(clean);
            return clean;
        } catch (IllegalArgumentException unsupported) {
            var result = new StringBuilder();
            for (var point : clean.codePoints().toArray()) {
                var character = new String(Character.toChars(point));
                try {
                    font.encode(character);
                    result.append(character);
                } catch (IllegalArgumentException ignored) {
                    result.append('?');
                }
            }
            return result.toString();
        }
    }

    private static String show(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String amount(String value, String currency) {
        if (value == null || value.isBlank()) return "Non renseigné";
        var amount = value.strip();
        if (amount.matches("-?[0-9]{1,18}(\\.[0-9]{1,6})?")) {
            var decimal = new BigDecimal(amount);
            var format = NumberFormat.getNumberInstance(Locale.FRANCE);
            format.setMinimumFractionDigits(decimal.scale());
            format.setMaximumFractionDigits(decimal.scale());
            amount = format.format(decimal);
        }
        return currency == null || currency.isBlank() ? amount : amount + " " + currency;
    }

    private static String date(LocalDate value) {
        return value == null ? "Date non renseignée" : DATE.format(value);
    }
}
