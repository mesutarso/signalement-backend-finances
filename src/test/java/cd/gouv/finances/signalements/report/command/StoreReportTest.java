package cd.gouv.finances.signalements.report.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import cd.gouv.finances.signalements.report.entity.Report;
import cd.gouv.finances.signalements.report.duplicate.AutomaticDuplicates;
import cd.gouv.finances.signalements.report.validation.AnalysisJobs;
import cd.gouv.finances.signalements.report.repository.ReportRepository;
import cd.gouv.finances.signalements.report.source.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class StoreReportTest {
    @Test
    void replayDoesNotDuplicateTheReportOrItsPhoto() {
        var repository = mock(ReportRepository.class);
        var saved = new AtomicReference<Report>();
        when(repository.findBySourceAndExternalId(ReportSource.NAME, "report-1"))
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));
        when(repository.save(any())).thenAnswer(invocation -> {
            Report report = invocation.getArgument(0);
            saved.set(report);
            return report;
        });
        var duplicates = mock(AutomaticDuplicates.class);
        var jobs = mock(AnalysisJobs.class);
        var command = new StoreReport(repository, Clock.systemUTC(), jobs, duplicates);
        var incoming = new SourcedReport("report-1", LocalDateTime.parse("2026-11-06T08:00:00"),
                "Titre", "Description", "Déclarant", "test@example.com", "123", "user-1",
                List.of(new SourcedPhoto("photo-1", "image/png", new byte[] {1})));
        var first = command.execute(incoming);
        var replay = command.execute(incoming);
        assertThat(first.created()).isTrue();
        assertThat(replay.created()).isFalse();
        assertThat(replay.createdPhotos()).isZero();
        assertThat(saved.get().getPhotos()).hasSize(1);
        assertThat(saved.get().getSourcePhotosComplete()).isTrue();
        verify(repository, times(1)).save(any());
        verify(duplicates).screenImported(saved.get().getId());
    }

    @Test
    void recoveryKeepsExistingPhotosAndSchedulesOnlyNewEvidence() {
        var repo = mock(ReportRepository.class);
        var jobs = mock(AnalysisJobs.class);
        var duplicates = mock(AutomaticDuplicates.class);
        var store = new StoreReport(repo, Clock.systemUTC(), jobs, duplicates);
        var report = new Report(UUID.randomUUID(), "r1", "facno", "r1", LocalDate.now(),
                LocalDateTime.now(), "Test", "", null, null, null, null, Instant.now());
        org.springframework.test.util.ReflectionTestUtils.setField(report, "validationState", "doubt");
        var id = report.getId();
        when(repo.findById(id)).thenReturn(Optional.of(report));
        var first = new SourcedPhoto("p1", "image/jpeg", new byte[]{1});
        var missing = new SourcedPhoto("p2", "image/jpeg", new byte[0]);
        assertThat(store.recover(id, "r1", "doubt", List.of())).isEqualTo(new StoreReport.Recovery(0, false, true, "empty"));
        assertThat(report.getPhotoRecoveryIssue()).isEqualTo("empty");
        assertThat(store.recover(id, "r1", "doubt", List.of(first, missing)).added()).isOne();
        assertThat(store.recover(id, "r1", "doubt", List.of(first, missing)).added()).isZero();
        assertThat(report.needsPhotoRecovery()).isTrue();
        var second = new SourcedPhoto("p2", "image/jpeg", new byte[]{2});
        org.springframework.test.util.ReflectionTestUtils.setField(report, "validationState", "validated");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.recover(id, "r1", "doubt", List.of(second)))
                .hasMessage("photo-retry-stale");
        assertThat(store.recover(id, "r1", "validated", List.of(first, second)).added()).isOne();
        assertThat(report.getPhotos()).hasSize(2);
        assertThat(report.needsPhotoRecovery()).isFalse();
        assertThat(report.getPhotoRecoveryIssue()).isNull();
        verify(jobs).enqueue(id, true);
        verify(duplicates).screenImported(id);
        verify(repo, never()).save(any());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "heif.test", matches = "true")
    void restoresRawLegacyContentWithoutNetworkOrChangingAClosedDecision() throws Exception {
        var repo = mock(ReportRepository.class);
        var jobs = mock(AnalysisJobs.class);
        var duplicates = mock(AutomaticDuplicates.class);
        var store = new StoreReport(repo, Clock.systemUTC(), jobs, duplicates);
        var report = new Report(UUID.randomUUID(), "r1", "facno", "r1", LocalDate.now(),
                LocalDateTime.now(), "Test", "", null, null, null, null, Instant.now());
        org.springframework.test.util.ReflectionTestUtils.setField(report, "validationState", "validated");
        var original = getClass().getResourceAsStream("/photos/grid.heic").readAllBytes();
        var id = UUID.randomUUID();
        var photo = new cd.gouv.finances.signalements.report.entity.ReportPhoto(
                id, report, "p1", "application/octet-stream", original);
        report.addPhoto(photo);
        when(repo.findById(report.getId())).thenReturn(Optional.of(report));
        var source = mock(FacnoReportSource.class);
        var recovery = new RecoverReportPhotos(repo, source, store);
        assertThat(report.needsPhotoRecovery()).isTrue();
        var result = recovery.execute(report.getId(), true);
        assertThat(result.added()).isOne();
        assertThat(result.complete()).isTrue();
        assertThat(report.needsPhotoRecovery()).isFalse();
        assertThat(report.getPhotos()).containsExactly(photo);
        assertThat(photo.getId()).isEqualTo(id);
        assertThat(InvoiceImage.type(photo.getContent())).isEqualTo("image/jpeg");
        assertThat(photo.getFingerprint()).isEqualTo(cd.gouv.finances.signalements.Sha256.hex(original));
        verify(repo).preserveOriginal(id, original);
        verifyNoInteractions(source, duplicates);
        verify(jobs, never()).enqueue(any(), anyBoolean());
    }
}
