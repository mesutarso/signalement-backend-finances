package cd.gouv.finances.signalements.report.command;

import cd.gouv.finances.signalements.Sha256;
import cd.gouv.finances.signalements.report.duplicate.AutomaticDuplicates;
import cd.gouv.finances.signalements.report.entity.Report;
import cd.gouv.finances.signalements.report.entity.ReportPhoto;
import cd.gouv.finances.signalements.report.repository.ReportRepository;
import cd.gouv.finances.signalements.report.source.ReportSource;
import cd.gouv.finances.signalements.report.source.SourcedReport;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.source.SourcedPhoto;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class StoreReport {

    private final ReportRepository reportRepository;
    private final Clock clock;
    private final cd.gouv.finances.signalements.report.validation.AnalysisJobs analysisJobs;
    private final AutomaticDuplicates duplicates;

    @Transactional
    public Outcome execute(SourcedReport incoming) {
        analysisJobs.lock();
        var originals = new HashMap<UUID, byte[]>();
        var existing = reportRepository.findBySourceAndExternalId(ReportSource.NAME, incoming.externalId());
        if (existing.isEmpty()) {
            var report = new Report(
                    UUID.randomUUID(),
                    incoming.externalId(),
                    ReportSource.NAME,
                    incoming.externalId(),
                    incoming.reportedAt().toLocalDate(),
                    incoming.reportedAt(),
                    incoming.title(),
                    incoming.description(),
                    incoming.reporterName(),
                    incoming.reporterEmail(),
                    incoming.reporterPhone(),
                    incoming.reporterUserId(),
                    clock.instant());
            var photos = addPhotos(report, incoming.photos(), originals);
            report.recordSourcePhotoCompleteness(issue(incoming.photos()));
            reportRepository.save(report);
            flush(originals);
            analysisJobs.enqueue(report.getId(), true);
            screen(report.getId());
            return new Outcome(true, photos);
        }
        var report = existing.get();
        var photos = addPhotos(report, incoming.photos(), originals);
        var completenessChanged = report.recordSourcePhotoCompleteness(issue(incoming.photos()));
        if (photos > 0 || completenessChanged) {
            flush(originals);
            if (!List.of("validated", "rejected", "legacy").contains(report.getValidationState())) {
                if (photos > 0) analysisJobs.enqueue(report.getId(), true);
                screen(report.getId());
            }
        }
        return new Outcome(false, photos);
    }

    private void flush(Map<UUID, byte[]> originals) {
        reportRepository.flush();
        originals.forEach(reportRepository::preserveOriginal);
    }

    private void screen(UUID reportId) {
        for (var reopened : duplicates.screenImported(reportId)) {
            analysisJobs.enqueue(reopened, false);
        }
    }

    @Transactional
    public Recovery recover(UUID id, String externalId, String state, List<SourcedPhoto> photos) {
        analysisJobs.lock();
        var report = reportRepository.findById(id).orElseThrow(() -> new ReportRejected("report-absent", 404));
        if (!externalId.equals(report.getExternalId()) || !state.equals(report.getValidationState())
                || !report.needsPhotoRecovery()) throw new ReportRejected("photo-retry-stale", 409);
        var originals = new HashMap<UUID, byte[]>();
        var added = addPhotos(report, photos, originals);
        var issue = issue(photos);
        report.recordSourcePhotoCompleteness(issue);
        flush(originals);
        // A closed decision and its payment must survive an attachment recovery.
        if (added > 0 && "doubt".equals(state)) {
            analysisJobs.enqueue(id, true);
            screen(id);
        }
        return new Recovery(added, issue == null, photos.isEmpty(), issue);
    }

    public record Recovery(int added, boolean complete, boolean emptySource, String issue) { }

    private static String issue(List<SourcedPhoto> photos) {
        if (photos.isEmpty()) return "empty";
        for (var photo : photos) {
            if (!photo.alreadyStored() && (photo.content() == null || photo.content().length == 0)) {
                return photo.failure() == null ? "unavailable" : photo.failure();
            }
        }
        return null;
    }

    private static int addPhotos(Report report, List<SourcedPhoto> photos, Map<UUID, byte[]> originals) {
        var added = 0;
        for (var photo : photos) {
            if (photo.alreadyStored() || photo.content() == null || photo.content().length == 0) {
                continue;
            }
            var stored = report.getPhotos().stream()
                    .filter(item -> item.getExternalId().equals(photo.externalId())).findFirst().orElse(null);
            if (stored != null) {
                if (!stored.needsConversion() || !Arrays.equals(stored.getContent(), photo.heifOriginal())) continue;
                stored.useJpeg(photo.content());
            } else {
                stored = new ReportPhoto(UUID.randomUUID(), report, photo.externalId(), photo.contentType(), photo.content());
                report.addPhoto(stored);
            }
            // Duplicate checks must stay stable across different decoder versions.
            var original = photo.heifOriginal();
            if (original != null) originals.put(stored.getId(), original);
            stored.stamp(Sha256.hex(original != null ? original : stored.getContent()));
            added++;
        }
        return added;
    }

    public record Outcome(boolean created, int createdPhotos) {
    }
}
