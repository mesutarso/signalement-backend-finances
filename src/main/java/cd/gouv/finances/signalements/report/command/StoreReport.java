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
import java.util.List;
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
            var photos = addPhotos(report, incoming.photos());
            report.recordSourcePhotoCompleteness(complete(incoming.photos()));
            reportRepository.save(report);
            reportRepository.flush();
            analysisJobs.enqueue(report.getId(), true);
            screen(report.getId());
            return new Outcome(true, photos);
        }
        var report = existing.get();
        var photos = addPhotos(report, incoming.photos());
        var completenessChanged = report.recordSourcePhotoCompleteness(complete(incoming.photos()));
        if (photos > 0 || completenessChanged) {
            reportRepository.flush();
            if (photos > 0) analysisJobs.enqueue(report.getId(), true);
            screen(report.getId());
        }
        return new Outcome(false, photos);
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
        var added = addPhotos(report, photos);
        var complete = complete(photos);
        report.recordSourcePhotoCompleteness(complete);
        reportRepository.flush();
        // A closed decision and its payment must survive an attachment recovery.
        if (added > 0 && "doubt".equals(state)) {
            analysisJobs.enqueue(id, true);
            screen(id);
        }
        return new Recovery(added, complete, photos.isEmpty());
    }

    public record Recovery(int added, boolean complete, boolean emptySource) { }

    private static boolean complete(List<SourcedPhoto> photos) {
        return !photos.isEmpty() && photos.stream()
                .allMatch(photo -> photo.alreadyStored() || photo.content() != null && photo.content().length > 0);
    }

    private static int addPhotos(Report report, List<SourcedPhoto> photos) {
        var added = 0;
        for (var photo : photos) {
            if (photo.alreadyStored() || photo.content() == null || photo.content().length == 0) {
                continue;
            }
            if (report.addPhoto(stamp(new ReportPhoto(
                    UUID.randomUUID(), report, photo.externalId(), photo.contentType(), photo.content())))) {
                added++;
            }
        }
        return added;
    }

    private static ReportPhoto stamp(ReportPhoto photo) {
        photo.stamp(Sha256.hex(photo.getContent()));
        return photo;
    }

    public record Outcome(boolean created, int createdPhotos) {
    }
}
