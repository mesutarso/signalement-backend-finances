package cd.gouv.finances.signalements.report.command;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.duplicate.PrepareDuplicateAlerts;
import cd.gouv.finances.signalements.report.entity.DuplicateAlert;
import cd.gouv.finances.signalements.report.repository.DuplicateAlertRepository;
import cd.gouv.finances.signalements.report.validation.ReviewQueue;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class DecideDuplicateCommand {

    private static final Set<String> DECISIONS = Set.of("confirm", "dismiss");

    private final DuplicateAlertRepository duplicateAlertRepository;
    private final PrepareDuplicateAlerts prepareDuplicateAlerts;
    private final Clock clock;
    private final cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry beneficiaries;
    private final cd.gouv.finances.signalements.report.validation.AnalysisJobs analysisJobs;

    private final ReviewQueue queue;

    @PreAuthorize("hasAuthority('report.review')")
    @Transactional
    public void execute(UUID reportId, UUID alertId, String decision, String reason, UUID actorId) {
        beneficiaries.lock();
        if (!DECISIONS.contains(decision)) {
            throw new ReportRejected("duplicate-decision", 400);
        }
        var alert = duplicateAlertRepository.findById(alertId)
                .filter(found -> found.getReportId().equals(reportId) || found.getOtherReportId().equals(reportId))
                .orElseThrow(() -> new ReportRejected("duplicate-absent", 404));
        var chosen = "confirm".equals(decision) ? DuplicateAlert.CONFIRMED : DuplicateAlert.DISMISSED;
        if (!DuplicateAlert.OPEN.equals(alert.getStatus())) {
            if (chosen.equals(alert.getStatus())) {
                return;
            }
            throw new ReportRejected("duplicate-decided", 409);
        }
        var related = reportId.equals(alert.getReportId()) ? alert.getOtherReportId() : alert.getReportId();
        queue.checkDuplicate(reportId, related, actorId);
        var winner = DuplicateAlert.CONFIRMED.equals(chosen) ? prepareDuplicateAlerts.winner(alert.getReportId(), alert.getOtherReportId()) : null;
        if (DuplicateAlert.CONFIRMED.equals(chosen) && winner == null) {
            throw new ReportRejected("report-absent", 404);
        }
        var siblings = new java.util.ArrayList<>(duplicateAlertRepository.findByReportIdOrOtherReportIdOrderByCreatedAtDesc(reportId, reportId));
        siblings.add(alert);
        for (var sibling : siblings) {
            if (!sibling.getReportId().equals(alert.getReportId()) || !sibling.getOtherReportId().equals(alert.getOtherReportId())
                    || !DuplicateAlert.OPEN.equals(sibling.getStatus())) continue;
            if (winner == null) sibling.dismiss(reason.trim(), actorId, clock.instant());
            else sibling.confirm(reason.trim(), actorId, winner.id(), clock.instant());
        }
        duplicateAlertRepository.flush();
        analysisJobs.enqueue(alert.getReportId(), false);
        analysisJobs.enqueue(alert.getOtherReportId(), false);
    }
}
