package cd.gouv.finances.signalements.report.export;

import cd.gouv.finances.signalements.report.ReportRejected;
import java.io.UncheckedIOException;
import java.io.IOException;
import java.io.OutputStream;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Objects;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Slf4j
public class WriteTaxpayerReport {
    static final ZoneId KINSHASA = ZoneId.of("Africa/Kinshasa");

    private static final String FACTURES = """
            select r.reference_code, r.source_photos_complete,
                coalesce(nullif(btrim(a.seller_name), ''), nullif(btrim(q.seller_name), '')) as company,
                coalesce(nullif(btrim(a.document_number), ''), nullif(btrim(q.document_number), '')) as invoice_number,
                coalesce(a.document_date, q.issued_on) as invoice_date,
                coalesce(nullif(btrim(a.extracted->>'totalAmount'), ''), q.amount) as amount,
                nullif(upper(btrim(a.extracted->>'currency')), '') as currency,
                nullif(btrim(a.extracted->>'vatAmount'), '') as vat_amount,
                case when q.decision = 'confirm' then q.finding end as finding,
                coalesce(case when q.decision = 'confirm' then nullif(btrim(q.justification), '') end,
                    nullif(btrim(a.reason), '')) as description,
                nullif(btrim(t.name), '') as registry_name, route.service_name as service,
                array(select p.id::text from app.report_photo p
                    where p.report_id = r.id and (a.photo_id is null or p.id = a.photo_id)
                    order by p.external_id, p.id) as photo_ids
            from app.report r
            left join app.report_assessment a on a.report_id = r.id
            left join lateral (
                select decision, finding, justification, seller_name, seller_tax_id, document_number, issued_on, amount
                from app.qualification where report_id = r.id order by recorded_at desc, id desc limit 1
            ) q on true
            cross join lateral (
                select upper(coalesce(nullif(btrim(a.seller_tax_id), ''), nullif(btrim(q.seller_tax_id), ''))) as tax_id
            ) seller
            left join app.taxpayer t on upper(btrim(t.tax_id)) = seller.tax_id
            left join app.letter_route route on route.tax_id = seller.tax_id
            where (r.validation_state = 'validated' or (r.validation_state = 'legacy' and q.decision = 'confirm'))
                and (%s)
                and r.id not in (
                    select report_id from app.duplicate_alert
                    where status = 'confirmed' and report_id <> priority_report_id
                    union all
                    select other_report_id from app.duplicate_alert
                    where status = 'confirmed' and other_report_id <> priority_report_id
                )
            order by r.reported_at desc, r.id
            """;
    // The company list uses the qualification name only for historical reports.
    private static final String BY_NAME = """
            seller.tax_id is null and lower(coalesce(nullif(btrim(a.seller_name), ''),
                case when r.validation_state = 'legacy' then nullif(btrim(q.seller_name), '') end)) = lower(:key)
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final TaxpayerReportPdf pdf;
    private final TransactionTemplate snapshot;

    public WriteTaxpayerReport(NamedParameterJdbcTemplate jdbc, Clock clock, TaxpayerReportPdf pdf,
                               PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.pdf = pdf;
        snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public record Export(UUID reference, String nif, String company, String recipient, Instant issuedAt) {
        public String filename() {
            var identifier = nif == null ? companyFilename() : nif.replaceAll("[^A-Z0-9_-]", "-");
            return "dossier-contribuable-" + identifier + "-" + issuedAt.atZone(KINSHASA).toLocalDate() + ".pdf";
        }

        private String companyFilename() {
            var identifier = Normalizer.normalize(company, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                    .toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "-").replaceAll("^-|-$", "");
            return identifier.isEmpty() ? reference.toString() : identifier.substring(0, Math.min(64, identifier.length()));
        }
    }

    record Invoice(String reference, String number, LocalDate invoiceDate, String amount, String currency,
                   String vatAmount, String finding,
                   String description, List<UUID> photoIds, boolean incomplete) { }

    private record DossierRow(String company, String registryName, String service, Invoice invoice) { }

    @PreAuthorize("hasAuthority('report.export') and hasAuthority('taxpayer.read') and hasAuthority('dossier.read')")
    public Export write(String nif, String name, OutputStream output) throws IOException {
        var taxId = nif == null ? "" : nif.strip().toUpperCase(Locale.ROOT);
        var companyName = name == null ? "" : name.strip();
        if (taxId.isEmpty() == companyName.isEmpty() || taxId.length() > 40
                || companyName.codePointCount(0, companyName.length()) > 160) {
            throw new ReportRejected("taxpayer-report-company", 400);
        }

        long start = System.nanoTime();
        try (var photos = new TaxpayerPhotos()) {
            var rows = Objects.requireNonNull(snapshot.execute(status -> {
                var selected = invoices(taxId, companyName);
                photos.capture(jdbc.getJdbcTemplate(), selected.stream()
                        .flatMap(row -> row.invoice().photoIds().stream()).distinct().toList());
                return selected;
            }));
            long captured = System.nanoTime();
            var first = rows.getFirst();
            var company = first.registryName() != null ? first.registryName() : rows.stream()
                    .map(DossierRow::company).filter(Objects::nonNull).findFirst().orElse(null);
            var export = new Export(UUID.randomUUID(), taxId.isEmpty() ? null : taxId, company, first.service(), clock.instant());
            pdf.write(output, export, rows.stream().map(DossierRow::invoice).toList(), photos::read);
            log.info("Taxpayer PDF invoices={} photos={} captureMs={} renderMs={}", rows.size(), photos.size(),
                    (captured - start) / 1_000_000, (System.nanoTime() - captured) / 1_000_000);
            return export;
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private List<DossierRow> invoices(String taxId, String companyName) {
        var byName = taxId.isEmpty();
        var scope = byName ? BY_NAME : "seller.tax_id = :key";
        var rows = jdbc.query(FACTURES.formatted(scope), Map.of("key", byName ? companyName : taxId), (row, index) -> {
            var photoIds = Arrays.stream((String[]) row.getArray("photo_ids").getArray()).map(UUID::fromString).toList();
            var invoice = new Invoice(row.getString("reference_code"), row.getString("invoice_number"),
                    row.getObject("invoice_date", LocalDate.class), row.getString("amount"), row.getString("currency"),
                    row.getString("vat_amount"), row.getString("finding"),
                    row.getString("description"), photoIds, Boolean.FALSE.equals(row.getObject("source_photos_complete")));
            return new DossierRow(row.getString("company"), row.getString("registry_name"), row.getString("service"), invoice);
        });
        if (rows.isEmpty()) throw new ReportRejected("taxpayer-report-empty", 404);

        return rows;
    }
}
