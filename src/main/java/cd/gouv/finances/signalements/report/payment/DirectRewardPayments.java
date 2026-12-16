package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import cd.gouv.finances.signalements.report.prime.PrimeContext;
import cd.gouv.finances.signalements.report.validation.AssessmentDecision;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class DirectRewardPayments {
    private final JdbcTemplate jdbc;
    private final DeclarantRewards rewards;
    private final BeneficiaryRegistry beneficiaries;
    private final PrimeContext context;
    private final PaymentTransfers transfers;
    private final AssessmentDecision decisions;

    public record Order(@NotBlank @Pattern(regexp = "[0-9a-f]{64}") String version,
            @NotBlank String environment, @NotBlank @Size(max = 16) String operator, @Positive Integer count) { }
    public record Return(@NotBlank @Pattern(regexp = "[0-9a-f]{64}") String version,
            @NotBlank @Size(max = 500) String reason) { }
    public record Receipt(UUID id, String reference, String state) { }

    @PreAuthorize("hasAuthority('payment.execute')")
    @Transactional
    public Receipt pay(UUID report, Order order, UUID actor) {
        beneficiaries.lock();
        if (!rewards.environment().equals(order.environment())) throw new ReportRejected("payment-environment", 409);
        var selection = rewards.current(report, order.version());
        var group = selection.group();
        if (group.due() == 0 || group.blocker() != null) throw new ReportRejected("reward-group-blocked", 409);
        var declarant = selection.declarant();
        context.lockPaymentIdentity(declarant);
        var number = context.phone(declarant, null);
        if (!group.phone().equals(number.number())) throw new ReportRejected("prime-phone", 409);
        // The browser selects only a count. The locked snapshot fixes the exact
        // oldest-first order and each invoice's original amount.
        int count = order.count() == null ? selection.dueIds().length : order.count();
        if (count < 1 || count > selection.dueIds().length) throw new ReportRejected("reward-group-stale", 409);
        var ids = Arrays.copyOf(selection.dueIds(), count);
        long amount = group.amounts().stream().limit(count).mapToLong(Integer::longValue).sum();
        var extra = jdbc.queryForObject("select coalesce(sum(amount),0) from app.prime where id=any(?) and status='proposed'",
                Long.class, (Object) ids);
        beneficiaries.requireGroupCapacity(declarant, extra);
        jdbc.update("""
                insert into app.payout_number(id,declarant_id,phone,state,actor_id,recorded_at,updated_at)
                values (?,?,?,'ready',?,now(),now()) on conflict (declarant_id) do nothing
                """, UUID.randomUUID(), declarant, group.phone(), actor);
        releasePrevious(ids);
        // The validation itself establishes the entitlement. No agent review is created.
        jdbc.update("update app.prime set status='approved', actor_id=?, updated_at=now() where id=any(?) and status='proposed'",
                actor, ids);
        var statement = UUID.randomUUID();
        jdbc.update("""
                insert into app.payment_statement(id, reference_code, status, prepared_by, prepared_at, direct)
                values (?, 'RD-' || nextval('app.payment_statement_seq'), 'authorized', ?, now(), true)
                """, statement, actor);
        var lines = jdbc.queryForList("""
                insert into app.payment_statement_line(id,statement_id,prime_id,threshold,amount,phone,released)
                select gen_random_uuid(),?,id,threshold,amount,phone,false from app.prime
                where id=any(?) and status='approved' and declarant_id=? and phone=? order by id returning id
                """, UUID.class, statement, ids, declarant, group.phone());
        if (lines.size() != ids.length) throw new ReportRejected("reward-group-stale", 409);
        var request = UUID.nameUUIDFromBytes(("direct:" + order.environment() + ":" + count + ":" + order.version()).getBytes(StandardCharsets.UTF_8));
        var transfer = transfers.queueGroup(lines.getFirst(), BigDecimal.valueOf(amount), group.phone(),
                order.operator(), request, actor);
        audit(actor, "payment-transfer", "transfer", transfer.id(), lines.size());
        return new Receipt(transfer.id(), transfer.reference(), transfer.state());
    }

    @PreAuthorize("hasAnyAuthority('payment.execute','reward.approve')")
    @Transactional
    public void returnForVerification(UUID report, Return request, UUID actor) {
        beneficiaries.lock();
        var selection = rewards.current(report, request.version());
        var ids = Stream.concat(Arrays.stream(selection.dueIds()), Arrays.stream(selection.reviewIds())).toArray(UUID[]::new);
        if (ids.length == 0) throw new ReportRejected("reward-group-stale", 409);
        releasePrevious(ids);
        var reports = jdbc.queryForList("select report_id from app.prime where id=any(?) order by id", UUID.class, (Object) ids);
        if (reports.size() != ids.length) throw new ReportRejected("reward-group-stale", 409);
        for (var id : reports) decisions.returnForVerification(id, request.reason().strip(), actor);
        audit(actor, "reward-return", "report", report, ids.length);
    }

    private void releasePrevious(UUID[] ids) {
        // Only failed direct attempts and completed sandbox trials can be replaced.
        jdbc.update("""
                update app.payment_statement_line l set released=true from app.payment_statement s
                where l.statement_id=s.id and s.direct and not l.released and l.prime_id=any(?)
                    and not exists (select 1 from app.payment_line_transfer t where t.line_id=l.id
                        and (t.state in ('queued','submitting','pending','unknown') or (t.environment='production' and t.state='paid')))
                """, (Object) ids);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from app.payment_statement_line where prime_id=any(?) and not released)
                """, Boolean.class, (Object) ids))) throw new ReportRejected("reward-group-stale", 409);
    }

    private void audit(UUID actor, String action, String type, UUID id, int count) {
        jdbc.update("""
                insert into app.audit_entry(id,actor_id,action,object_type,object_id,result,recorded_at,details)
                values (gen_random_uuid(),?,?,?,?,'allowed',now(),?)
                """, actor, action, type, id.toString(), "Factures groupées · " + count);
    }
}
