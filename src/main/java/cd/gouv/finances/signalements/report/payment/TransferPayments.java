package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.araka.ArakaGateway;
import cd.gouv.finances.signalements.araka.ArakaNotifications;
import cd.gouv.finances.signalements.audit.command.RecordAudit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class TransferPayments {
    private final PaymentTransfers transfers;
    private final ArakaGateway gateway;
    private final RecordAudit audit;
    private final ArakaNotifications notifications;

    @PreAuthorize("hasAuthority('payment.execute')")
    public PaymentTransfers.Transfer send(UUID statement, UUID line, String operator, UUID request, UUID actor) {
        return transfers.reserveLine(statement, line, operator, request, actor).transfer();
    }

    @PreAuthorize("hasAuthority('payment.execute')")
    public PaymentTransfers.Transfer sendReward(UUID rewardId, PaymentTransfers.RewardOrder order, UUID actor) {
        var claim = transfers.reserveReward(rewardId, order, actor);
        var transfer = claim.transfer();
        if (claim.created()) audit.allowed(actor, "payment-transfer", "transfer", transfer.id().toString());
        return transfer;
    }

    @PreAuthorize("hasAuthority('payment.execute')")
    public PaymentTransfers.Transfer retryFailed(UUID id, UUID actor) {
        var claim = transfers.reserveFailed(id, actor);
        var transfer = claim.transfer();
        if (claim.created()) audit.allowed(actor, "payment-transfer-retry", "transfer", transfer.id().toString());
        return transfer;
    }

    @PreAuthorize("hasAuthority('payment.test')")
    public PaymentTransfers.Transfer test(String phone, String operator, UUID request, UUID actor) {
        return transfers.reserveTest(phone, operator, request, actor).transfer();
    }

    @PreAuthorize("hasAuthority('payment.execute')")
    public java.util.List<PaymentTransfers.Transfer> sendSelection(UUID requestId, java.util.List<PaymentTransfers.Selection> selection, UUID actor) {
        var claims = transfers.reserveSelection(requestId, selection, actor);
        for (var claim : claims) {
            if (claim.created()) audit.allowed(actor, "payment-transfer", "transfer", claim.transfer().id().toString());
        }
        return claims.stream().map(PaymentTransfers.Claim::transfer).toList();
    }

    private void submit(UUID id) {
        var transfer = transfers.claimSend(id);
        if (transfer == null) return;
        // An interrupted claim is reconciled by reference because submission may already have reached Araka.
        transfers.submitted(id, gateway.send(id, transfer.reference(), transfer.amount(), transfer.wallet(), transfer.provider(),
                notifications.callbackUrl()));
    }

    @PreAuthorize("hasAuthority('payment.check')")
    public PaymentTransfers.Transfer check(UUID id) { return reconcile(id); }

    private PaymentTransfers.Transfer reconcile(UUID id) {
        var check = transfers.claimCheck(id);
        var t = check.transfer();
        if (check.lease() == null) return t;
        return transfers.checked(check, gateway.lookup(t.reference(), t.transactionId(), t.amount(), t.wallet(), t.provider()));
    }

    @Scheduled(fixedDelayString = "${app.payments.araka.send-delay:5000}")
    public void sendDue() {
        for (var id : transfers.exceptionDue()) {
            try {
                transfers.claimException(id);
            } catch (RuntimeException error) {
                log.warn("Exceptional payment deferred: {}", error.getClass().getSimpleName());
            }
        }
        for (var id : transfers.sendDue()) {
            try { submit(id); }
            catch (RuntimeException error) { log.warn("Payment submission deferred: {}", error.getClass().getSimpleName()); }
        }
    }

    @Scheduled(fixedDelayString = "${app.payments.araka.reconcile-delay:15000}")
    public void reconcileDue() {
        for (var id : notifications.due()) {
            try { transfers.applyNotification(id, notifications); }
            catch (RuntimeException error) { log.warn("Araka notification deferred: {}", error.getClass().getSimpleName()); }
        }
        for (var id : transfers.due()) {
            try { reconcile(id); }
            catch (RuntimeException error) { log.warn("Payment reconciliation deferred: {}", error.getClass().getSimpleName()); }
        }
    }
}
