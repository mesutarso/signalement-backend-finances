package cd.gouv.finances.signalements.report.command;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.entity.Report;
import cd.gouv.finances.signalements.report.repository.ReportRepository;
import cd.gouv.finances.signalements.report.source.FacnoReportSource;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RecoverReportPhotosTest {
    private final ReportRepository reports = mock(ReportRepository.class);
    private final FacnoReportSource source = mock(FacnoReportSource.class);
    private final StoreReport store = mock(StoreReport.class);
    private final RecoverReportPhotos recovery = new RecoverReportPhotos(reports, source, store);
    private final UUID id = UUID.randomUUID();

    private Report target(String state) {
        var report = mock(Report.class);
        when(report.getExternalId()).thenReturn("r1");
        when(report.getValidationState()).thenReturn(state);
        when(report.needsPhotoRecovery()).thenReturn(true);
        when(reports.findById(id)).thenReturn(Optional.of(report));
        return report;
    }

    @Test
    void noSourceCallForClosedFileWithoutImportPermissionOrCompleteFile() {
        var report = target("rejected");
        assertThatThrownBy(() -> recovery.execute(id, false)).hasMessage("photo-retry-stale");
        when(report.needsPhotoRecovery()).thenReturn(false);
        assertThatThrownBy(() -> recovery.execute(id, true)).hasMessage("photo-retry-stale");
        verifyNoInteractions(source, store);
    }

    @Test
    void overlappingRequestsAreBlockedAndAFailedCallCanBeRetried() {
        target("doubt");
        when(source.fetchPhotos("r1")).thenAnswer(invocation -> {
            assertThatThrownBy(() -> recovery.execute(id, false)).hasMessage("import-running");
            throw new ReportRejected("source", 502);
        }).thenReturn(List.of());
        assertThatThrownBy(() -> recovery.execute(id, false)).hasMessage("source");
        verifyNoInteractions(store);
        recovery.execute(id, false);
        verify(store).recover(id, "r1", "doubt", List.of());
    }
}
