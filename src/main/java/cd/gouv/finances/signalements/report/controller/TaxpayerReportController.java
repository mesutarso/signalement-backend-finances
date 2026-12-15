package cd.gouv.finances.signalements.report.controller;

import cd.gouv.finances.signalements.access.security.AccountUserDetails;
import cd.gouv.finances.signalements.audit.command.RecordAudit;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.export.WriteTaxpayerReport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequiredArgsConstructor
public class TaxpayerReportController {
    private final WriteTaxpayerReport report;
    private final RecordAudit audit;

    @GetMapping(value = "/api/taxpayers/report.pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    public ResponseEntity<InputStreamResource> download(@RequestParam(required = false) String nif,
                                                        @RequestParam(required = false) String name,
                                                        @AuthenticationPrincipal AccountUserDetails account) {
        Path file = null;
        boolean transferring = false;
        try {
            file = Files.createTempFile("signalements-contribuable-", ".pdf");
            WriteTaxpayerReport.Export export;
            try (var output = Files.newOutputStream(file)) {
                export = report.write(nif, name, output);
            }
            var response = ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                    .contentLength(Files.size(file))
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store, no-transform")
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment().filename(export.filename()).build().toString());
            var byName = export.nif() == null;
            var objectId = byName ? "nom:" + export.reference() : export.nif() + " / " + export.reference();
            var details = byName ? export.company() : export.recipient();
            audit.allowed(account.getAccountId(), "taxpayer-report-pdf", "taxpayer", objectId,
                    details == null ? "Service opérationnel non renseigné" : details);
            var stream = Files.newInputStream(file, StandardOpenOption.READ, StandardOpenOption.DELETE_ON_CLOSE);
            transferring = true;
            return response.body(new InputStreamResource(stream));
        } catch (IOException failure) {
            log.warn("Could not write or open the taxpayer report PDF", failure);
            throw new ReportRejected("taxpayer-report-unavailable", 503);
        } finally {
            if (!transferring && file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException failure) {
                    log.warn("Could not remove a temporary taxpayer report PDF", failure);
                }
            }
        }
    }
}
