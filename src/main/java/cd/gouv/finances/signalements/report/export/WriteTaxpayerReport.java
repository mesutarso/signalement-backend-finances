package cd.gouv.finances.signalements.report.export;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports;
import java.io.IOException;
import java.io.OutputStream;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class WriteTaxpayerReport {
    static final ZoneId KINSHASA = ZoneId.of("Africa/Kinshasa");

    private static final String FACTURES = ReadOperationalReports.DETAILS + ReadAdministrationReports.SELLER_SCOPE + """
            select d.*, r.reference_code,
                coalesce(nullif(btrim(q.justification), ''), nullif(btrim(a.reason), '')) as description,
                nullif(btrim(a.extracted->>'vatAmount'), '') as vat_amount,
                nullif(btrim(t.name), '') as registry_name,
                array(select p.id::text from app.report_photo p
                    where p.report_id = r.id and (a.photo_id is null or p.id = a.photo_id)
                    order by p.external_id, p.id) as photo_ids,
                r.source_photos_complete
            from details d
            join app.report r on r.id = d.id
            left join app.taxpayer t on upper(btrim(t.tax_id)) = d.tax_id
            left join app.report_assessment a on a.report_id = r.id
            left join lateral (
                select decision, justification from app.qualification
                where report_id = r.id order by recorded_at desc, id desc limit 1
            ) q on q.decision = 'confirm'
            where %s and d.status = 'validated'
                and not exists (
                    select 1 from app.duplicate_alert duplicate
                    where duplicate.status = 'confirmed'
                        and (duplicate.report_id = d.id or duplicate.other_report_id = d.id)
                        and duplicate.priority_report_id <> d.id
                )
            order by d.received_at desc, d.id
            """;
    private static final String BY_NAME = """
            d.tax_id is null and exists (
                select 1 from sellers s where s.id = d.id
                    and s.tax_id is null and lower(s.seller_name) = lower(:key)
            )
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final TaxpayerReportPdf pdf;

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
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Export write(String nif, String name, OutputStream output) throws IOException {
        var taxId = nif == null ? "" : nif.strip().toUpperCase(Locale.ROOT);
        var companyName = name == null ? "" : name.strip();
        if (taxId.isEmpty() == companyName.isEmpty() || taxId.length() > 40
                || companyName.codePointCount(0, companyName.length()) > 160) {
            throw new ReportRejected("taxpayer-report-company", 400);
        }

        var byName = taxId.isEmpty();
        var scope = byName ? BY_NAME : "d.tax_id = :key";
        var rows = jdbc.query(FACTURES.formatted(scope), Map.of("key", byName ? companyName : taxId), (row, index) -> {
            var photoIds = Arrays.stream((String[]) row.getArray("photo_ids").getArray()).map(UUID::fromString).toList();
            var invoice = new Invoice(row.getString("reference_code"), row.getString("invoice_number"),
                    row.getObject("invoice_date", LocalDate.class), row.getString("amount"), row.getString("currency"),
                    row.getString("vat_amount"), row.getString("finding"),
                    row.getString("description"), photoIds, Boolean.FALSE.equals(row.getObject("source_photos_complete")));
            return new DossierRow(row.getString("company"), row.getString("registry_name"), row.getString("service"), invoice);
        });
        if (rows.isEmpty()) throw new ReportRejected("taxpayer-report-empty", 404);

        var first = rows.getFirst();
        var company = first.registryName() != null ? first.registryName() : rows.stream()
                .map(DossierRow::company).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        var export = new Export(UUID.randomUUID(), byName ? null : taxId, company, first.service(), clock.instant());
        pdf.write(output, export, rows.stream().map(DossierRow::invoice).toList(),
                id -> jdbc.queryForObject("select content from app.report_photo where id=:id", Map.of("id", id), byte[].class));
        return export;
    }
}
