package cd.gouv.finances.signalements.report.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import cd.gouv.finances.signalements.report.ReportProperties;
import cd.gouv.finances.signalements.report.source.FacnoReportSource;
import cd.gouv.finances.signalements.report.repository.ReportImportRepository;
import cd.gouv.finances.signalements.report.source.ReportSource;
import cd.gouv.finances.signalements.report.source.SourcedPage;
import cd.gouv.finances.signalements.report.source.SourcedPhoto;
import cd.gouv.finances.signalements.report.source.SourcedReport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

@ExtendWith(MockitoExtension.class)
class ImportReportsCommandTest {

    @Mock
    private ReportSource reportSource;

    @Mock
    private StoreReport storeReport;

    @Mock
    private ReportImportRepository reportImportRepository;

    @Test
    void replaySkipsAReportAlreadyStored() {
        var report = new SourcedReport(
                "signalement-001",
                LocalDateTime.parse("2026-10-19T10:30:00"),
                "Facture non délivrée",
                "Le commerçant n'a pas remis de facture.",
                "Claire Mbuyi",
                "claire.mbuyi@exemple.cd",
                "+243810000000",
                "utilisateur-001",
                List.of(new SourcedPhoto("image-001", "image/png", new byte[] {1})));
        when(reportSource.read(any(), any(), any(Integer.class), any(Integer.class)))
                .thenReturn(new SourcedPage(List.of(report), true));
        when(storeReport.execute(report)).thenReturn(new StoreReport.Outcome(true, 1), new StoreReport.Outcome(false, 0));
        when(reportImportRepository.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var command = new ImportReportsCommand(
                reportSource,
                storeReport,
                reportImportRepository,
                Clock.fixed(Instant.parse("2026-11-06T00:00:00Z"), ZoneOffset.UTC));

        var first = command.execute(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-11-01"));
        var second = command.execute(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-11-01"));

        assertThat(first.createdReports()).isEqualTo(1);
        assertThat(first.createdPhotos()).isEqualTo(1);
        assertThat(second.skippedReports()).isEqualTo(1);
        assertThat(second.createdReports()).isZero();
        assertThat(second.createdPhotos()).isZero();
    }
    @Test
    void importsLaterPagesWhenFacnoCannotServePhotos() {
        var builder = RestClient.builder().baseUrl("https://facno.test");
        var facno = MockRestServiceServer.bindTo(builder).build();
        var properties = new ReportProperties(false,
                new ReportProperties.Facno("https://facno.test", "test-key", Duration.ofSeconds(5)));
        var source = new FacnoReportSource(builder.build(), properties, (reportId, photoId) -> false);
        facno.expect(requestTo(containsString("PageNumber=1")))
                .andRespond(withSuccess("""
                        {"hasNext":true,"problems":[
                          {"uid":"first","reportedDateTime":"2026-12-09T10:00:00","invoiceProblemImages":[
                            {"uid":"missing-1"},{"uid":"missing-2"},{"uid":"missing-3"},
                            {"uid":"missing-4"},{"uid":"missing-5"},{"uid":"missing-6"},
                            {"uid":"invalid-type"},{"uid":"not-an-image"}
                          ]}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        for (int number = 1; number <= 6; number++) {
            facno.expect(requestTo(containsString("/GetImage/missing-" + number)))
                    .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        }
        facno.expect(requestTo(containsString("/GetImage/invalid-type")))
                .andRespond(withSuccess(new byte[] {1}, new MediaType("text", "invalid".repeat(8))));
        facno.expect(requestTo(containsString("/GetImage/not-an-image")))
                .andRespond(withSuccess(new byte[] {1}, MediaType.TEXT_PLAIN));
        facno.expect(requestTo(containsString("PageNumber=2")))
                .andRespond(withSuccess("""
                        {"hasNext":false,"problems":[
                          {"uid":"second","reportedDateTime":"2026-12-10T10:00:00",
                           "invoiceProblemImages":[{"uid":"available"}]}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        facno.expect(requestTo(containsString("/GetImage/available")))
                .andRespond(withSuccess(java.util.Base64.getDecoder().decode(
                        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9ZkAAAAASUVORK5CYII="), MediaType.IMAGE_PNG));
        when(storeReport.execute(any())).thenAnswer(invocation -> {
            SourcedReport report = invocation.getArgument(0);
            var storedPhotos = report.photos().stream().filter(photo -> photo.content().length > 0).count();
            return new StoreReport.Outcome(true, (int) storedPhotos);
        });
        when(reportImportRepository.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var command = new ImportReportsCommand(source, storeReport, reportImportRepository, Clock.systemUTC());

        var result = command.execute(LocalDate.parse("2026-12-08"), LocalDate.parse("2026-12-14"));

        assertThat(result.createdReports()).isEqualTo(2);
        assertThat(result.createdPhotos()).isEqualTo(1);
        assertThat(result.errorCode()).isEqualTo("missing-photo");
        facno.verify();
    }

    @Test
    void recordsSourceFailuresForMonitoring() {
        when(reportImportRepository.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(reportSource.read(any(), any(), any(Integer.class), any(Integer.class)))
                .thenThrow(new cd.gouv.finances.signalements.report.ReportRejected("source", 502));
        var command = new ImportReportsCommand(reportSource, storeReport, reportImportRepository,
                Clock.fixed(Instant.parse("2026-11-06T00:00:00Z"), ZoneOffset.UTC));
        var result = command.execute(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-06"));
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.errorCode()).isEqualTo("source");
        assertThat(result.finishedAt()).isNotNull();
        assertThat(result.periodStart()).isEqualTo(LocalDate.parse("2026-11-01"));
    }

    @Test
    void refusesASecondActiveImport() {
        when(reportImportRepository.saveAndFlush(any())).thenThrow(new org.springframework.dao.DataIntegrityViolationException("active"));
        var command = new ImportReportsCommand(reportSource, storeReport, reportImportRepository, Clock.systemUTC());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> command.prepare(LocalDate.now(), LocalDate.now(), "manual"))
                .isInstanceOf(cd.gouv.finances.signalements.report.ReportRejected.class).hasMessage("import-running");
        org.mockito.Mockito.verifyNoInteractions(reportSource);
    }
}
