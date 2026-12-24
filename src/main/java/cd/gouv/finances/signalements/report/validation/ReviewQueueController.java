package cd.gouv.finances.signalements.report.validation;

import cd.gouv.finances.signalements.access.security.AccountUserDetails;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/review-queue")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('report.review')")
public class ReviewQueueController {
    private final ReviewQueue queue;
    private final ReadAdministrationReports reports;

    @GetMapping("/history")
    @PreAuthorize("hasAuthority('report.monitor')")
    public ReadAdministrationReports.Page<ReadAdministrationReports.Treatment> history(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "ALL") ReviewPeriod period,
            @RequestParam(required = false) UUID agentId,
            @RequestParam(defaultValue = "false") boolean activeOnly) {
        return reports.history(page, period, agentId, activeOnly);
    }

    @GetMapping("/me/history")
    public ReadAdministrationReports.Page<ReadAdministrationReports.Treatment> myHistory(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "ALL") ReviewPeriod period,
            @RequestParam(defaultValue = "false") boolean activeOnly,
            @AuthenticationPrincipal AccountUserDetails user) {
        return reports.myHistory(page, period, user.getAccountId(), activeOnly);
    }

    @GetMapping
    public List<ReviewQueue.Session> sessions(@RequestParam List<UUID> ids, @AuthenticationPrincipal AccountUserDetails user) {
        return queue.sessions(ids, user.getAccountId());
    }

    @PostMapping("/start")
    public ReviewQueue.Session start(@RequestParam(required = false) UUID reportId,
                                     @RequestParam(defaultValue = "false") boolean returned,
                                     @AuthenticationPrincipal AccountUserDetails user) {
        return queue.start(reportId, returned, user.getAccountId());
    }

    @PostMapping("/{id}/renew")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void renew(@PathVariable UUID id, @AuthenticationPrincipal AccountUserDetails user) {
        queue.renew(id, user.getAccountId());
    }

    @PostMapping("/{id}/release")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void release(@PathVariable UUID id, @AuthenticationPrincipal AccountUserDetails user) {
        queue.release(id, user);
    }

    @GetMapping("/activity")
    @PreAuthorize("hasAuthority('report.monitor')")
    public List<ReviewQueue.Activity> activity(@RequestParam(defaultValue = "ALL") ReviewPeriod period) {
        return queue.activity(period, null);
    }

    @GetMapping("/me/activity")
    public List<ReviewQueue.Activity> myActivity(@RequestParam(defaultValue = "ALL") ReviewPeriod period,
                                               @AuthenticationPrincipal AccountUserDetails user) {
        return queue.activity(period, user.getAccountId());
    }
}
