package cd.gouv.finances.signalements.report.command;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.repository.ReportRepository;
import cd.gouv.finances.signalements.report.source.FacnoReportSource;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RecoverReportPhotos {
    private final ReportRepository reports;
    private final FacnoReportSource source;
    private final StoreReport store;
    private final Set<UUID> running = ConcurrentHashMap.newKeySet();

    @PreAuthorize("hasAuthority('report.analyze')")
    public StoreReport.Recovery execute(UUID id, boolean mayImport) {
        if (!running.add(id)) throw new ReportRejected("import-running", 409);
        try {
            var report = reports.findById(id).orElseThrow(() -> new ReportRejected("report-absent", 404));
            var state = report.getValidationState();
            if (!report.needsPhotoRecovery() || !("doubt".equals(state)
                    || mayImport && Set.of("validated", "rejected", "legacy").contains(state))) {
                throw new ReportRejected("photo-retry-stale", 409);
            }
            // Fetch before taking the database lock shared with the periodic import.
            var uid = report.getExternalId();
            return store.recover(id, uid, state, source.fetchPhotos(uid));
        } finally {
            running.remove(id);
        }
    }
}
