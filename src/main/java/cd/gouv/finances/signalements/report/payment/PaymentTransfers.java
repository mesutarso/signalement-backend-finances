package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.araka.ArakaNotifications;
import cd.gouv.finances.signalements.araka.ArakaResult;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import cd.gouv.finances.signalements.report.prime.PrimeGuard;
import cd.gouv.finances.signalements.report.validation.RewardPaymentGuard;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class PaymentTransfers {
    private final JdbcTemplate jdbc;
    private final BeneficiaryRegistry beneficiaries;
    private final RewardPaymentGuard rewards;
    private final PrimeGuard primeGuard;
    private final ArakaProperties properties;
    private final Clock clock;
    private final PaymentSmsNotifications paymentSms;
    private final PaymentLimits limits;

    public record Transfer(UUID id, UUID lineId, String environment, String reference, String provider, String wallet,
            BigDecimal amount, String state, String code, String transactionId, UUID actorId, Instant startedAt, Instant updatedAt) {
        @Override public String toString() { return "Transfer[id=" + id + ", state=" + state + "]"; }
    }
    public record Claim(Transfer transfer, boolean created) { }
    public record Check(Transfer transfer, UUID lease) { }
    public record RewardOrder(UUID lineId, UUID previousTransferId, String environment, String operator) { }

    @Transactional
    public Claim reserveFailed(UUID id, UUID actor) {
        beneficiaries.lock();
        var failed = read(id);
        requireEnvironment(failed);
        if (!"failed".equals(failed.state()) || failed.lineId() == null) {
            throw new ReportRejected("payment-retry-not-failed", 409);
        }
        var rewards = jdbc.queryForList("select prime_id from app.payment_statement_line where id=?",
                UUID.class, failed.lineId());
        if (rewards.isEmpty()) throw new ReportRejected("payment-line", 404);
        return reserveReward(rewards.getFirst(),
                new RewardOrder(failed.lineId(), failed.id(), failed.environment(), failed.provider()), actor);
    }

    @Transactional
    public Claim reserveLine(UUID statement, UUID line, String operator, UUID request, UUID actor) {
        beneficiaries.lock();
        var existing = byRequest(request);
        if (existing != null) {
            return replay(existing, line, operator, actor);
        }
        return reserve(statement, line, operator, request, actor, false, false);
    }

    @Transactional
    public Claim reserveReward(UUID rewardId, RewardOrder order, UUID actor) {
        beneficiaries.lock();
        return reserveRewardLocked(rewardId, order, actor, false);
    }

    private Claim reserveRewardLocked(UUID rewardId, RewardOrder order, UUID actor, boolean selection) {
        if (!environment().equals(order.environment())) throw new ReportRejected("payment-environment", 409);
        var statements = jdbc.queryForList("""
                select statement_id from app.payment_statement_line where id = ? and prime_id = ?
                """, UUID.class, order.lineId(), rewardId);
        if (statements.isEmpty()) throw new ReportRejected("payment-line", 404);

        // One key per line and displayed attempt, shared by individual payments and selections.
        var key = "reward-transfer:" + order.environment() + ":" + order.lineId() + ":" + order.previousTransferId();
        var request = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        var existing = byRequest(request);
        if (existing != null) return replay(existing, order.lineId(), order.operator(), actor);

        var attempts = jdbc.queryForList("""
                select id from app.payment_transfer where line_id = ? and environment = ?
                order by started_at desc, id desc limit 1
                """, UUID.class, order.lineId(), order.environment());
        var latest = attempts.isEmpty() ? null : attempts.getFirst();
        if (!Objects.equals(latest, order.previousTransferId())) throw new ReportRejected("payment-transfer-stale", 409);
        return reserve(statements.getFirst(), order.lineId(), order.operator(), request, actor, false, selection);
    }

    public record Selection(UUID rewardId, RewardOrder order) { }

    private record SavedSelection(UUID actor, String fingerprint) { }

    @Transactional
    public List<Claim> reserveSelection(UUID requestId, List<Selection> selection, UUID actor) {
        beneficiaries.lock();
        if (selection.isEmpty() || selection.stream().map(Selection::rewardId).distinct().count() != selection.size()) {
            throw new ReportRejected("payment-line", 400);
        }
        var fingerprint = selectionFingerprint(selection);
        var saved = jdbc.query("select actor_id, fingerprint from app.reward_payment_selection where id = ?",
                (row, index) -> new SavedSelection(row.getObject(1, UUID.class), row.getString(2)), requestId);
        if (!saved.isEmpty()) {
            var existing = saved.getFirst();
            if (!actor.equals(existing.actor()) || !fingerprint.equals(existing.fingerprint())) {
                throw new ReportRejected("payment-request-conflict", 409);
            }
            var transfers = jdbc.query("select * from app.payment_transfer where reward_selection_id = ?",
                    PaymentTransfers::map, requestId);
            Map<UUID, Transfer> byLine = transfers.stream().collect(Collectors.toMap(Transfer::lineId, Function.identity()));
            return selection.stream().map(item -> new Claim(byLine.get(item.order().lineId()), false)).toList();
        }
        // The whole selection commits before any worker can dispatch one of its lines.
        var claims = selection.stream().map(item -> reserveRewardLocked(item.rewardId(), item.order(), actor, true)).toList();
        if (claims.stream().anyMatch(claim -> !claim.created())) {
            throw new ReportRejected("payment-request-conflict", 409);
        }
        if (!properties.sandbox()) {
            limits.checkReservedSelection(claims.stream().map(c -> c.transfer().amount()).reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        jdbc.update("insert into app.reward_payment_selection (id, actor_id, fingerprint) values (?, ?, ?)",
                requestId, actor, fingerprint);
        for (var claim : claims) {
            jdbc.update("update app.payment_transfer set reward_selection_id = ? where id = ?", requestId, claim.transfer().id());
        }
        return claims;
    }

    private static String selectionFingerprint(List<Selection> selection) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(selection.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private Claim replay(Transfer existing, UUID line, String operator, UUID actor) {
        if (!actor.equals(existing.actorId()) || !line.equals(existing.lineId())
                || !Objects.equals(ArakaProperties.provider(operator), existing.provider())) {
            throw new ReportRejected("payment-request-conflict", 409);
        }
        requireEnvironment(existing);
        return new Claim(existing, false);
    }

    private Claim reserve(UUID statement, UUID line, String operator, UUID request, UUID actor, boolean exceptional, boolean selection) {
        var source = source(statement, line);
        if (source.direct()) throw new ReportRejected("reward-group-blocked", 409);
        if (source.exceptional() != exceptional) throw new ReportRejected("exception-payment-route", 409);
        requireEligible(source, actor, null);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from app.payment_transfer where line_id = ? and environment = ? and state <> 'failed')
                """, Boolean.class, line, environment()))) throw new ReportRejected("payment-transfer-busy", 409);
        // Exceptional orders already occupy the budget via their queued items.
        if (!exceptional && !selection && !properties.sandbox()) limits.reserve(source.amount());
        return insert(line, source.amount(), source.phone(), operator, request, actor);
    }

    private Line source(UUID statement, UUID line) {
        var candidates = jdbc.query("""
                select l.prime_id, l.amount, l.phone, l.released, s.status, s.authorized_by, p.declarant_id,
                       p.phone = l.phone and n.phone = l.phone and n.state = 'ready' as same_beneficiary, s.exceptional, p.report_id, l.amount = p.amount as same_amount, s.direct, s.id
                from app.payment_statement_line l join app.payment_statement s on s.id = l.statement_id
                join app.prime p on p.id = l.prime_id left join app.payout_number n on n.declarant_id = p.declarant_id
                where l.id = ? and (?::uuid is null or s.id = ?)
                """, (r,n) -> new Line(r.getObject(1, UUID.class), r.getBigDecimal(2), r.getString(3), r.getBoolean(4),
                        r.getString(5), r.getObject(6, UUID.class), r.getString(7), r.getBoolean(8), r.getBoolean(9), r.getObject(10, UUID.class), r.getBoolean(11), r.getBoolean(12), r.getObject(13, UUID.class)), line, statement, statement);
        if (candidates.isEmpty() || candidates.getFirst().released()) throw new ReportRejected("payment-line", 404);
        return candidates.getFirst();
    }

    private void requireEligible(Line source, UUID actor, UUID currentTransfer) {
        if (!"authorized".equals(source.status())) throw new ReportRejected("payment-state", 409);
        if (!source.exceptional() && actor.equals(source.authorizedBy())) throw new ReportRejected("payment-separation", 409);
        if (source.exceptional()) requireExceptionalEligibility(source, currentTransfer);
        rewards.requirePrime(source.prime());
        if (!source.sameAmount()) throw new ReportRejected("payment-amount", 409);
        if (!source.sameBeneficiary() || primeGuard.suspended(source.declarant())) throw new ReportRejected("payment-beneficiary", 409);
        if (primeGuard.paid(source.prime())) throw new ReportRejected("payment-paid", 409);
    }

    private void requireExceptionalEligibility(Line source, UUID currentTransfer) {
        var blocked = jdbc.queryForObject("""
                select exists(select 1 from app.duplicate_alert d
                    where (d.report_id = ? or d.other_report_id = ?)
                      and (d.status = 'open' or (d.status = 'confirmed' and d.priority_report_id <> ?)))
                    or exists(select 1 from app.report_assessment where report_id = ? and unique_invoice = 'duplicate')
                    or (select coalesce(sum(base_points), 0) from app.point_movement where report_id = ?) > 0
                    or not exists(select 1 from app.beneficiary_account where declarant_id = ?)
                    or exists(select 1 from app.prime p join app.report r on r.id = p.report_id
                        where p.declarant_id = ? and p.status <> 'withdrawn'
                          and nullif(btrim(r.reporter_phone), '') is not null and btrim(r.reporter_phone) <> ?)
                    or exists(select 1 from app.payment_transfer t join app.payment_statement_line l on l.id = t.line_id
                        where l.prime_id = ? and t.environment = 'production' and t.state <> 'failed'
                          and (?::uuid is null or t.id <> ?))
                """, Boolean.class, source.report(), source.report(), source.report(), source.report(), source.report(), source.declarant(),
                source.declarant(), source.phone(), source.prime(), currentTransfer, currentTransfer);
        if (!source.sameAmount() || Boolean.TRUE.equals(blocked)) throw new ReportRejected("exception-stale", 409);
    }

    public List<UUID> exceptionDue() {
        if (!properties.configured()) return List.of();
        return jdbc.queryForList("""
                select i.id from app.exception_payment_item i join app.exception_payment_batch b on b.id = i.batch_id
                where i.state = 'queued' and b.environment = ?
                order by b.created_at, i.id limit 4
                """, UUID.class, environment());
    }

    @Transactional
    public Claim claimException(UUID id) {
        beneficiaries.lock();
        var queue = jdbc.query("""
                select l.statement_id, l.id, i.provider, b.actor_id
                from app.exception_payment_item i join app.exception_payment_batch b on b.id = i.batch_id
                join app.payment_statement_line l on l.id = i.line_id
                where i.id = ? and i.state = 'queued' and b.environment = ?
                """, (r,n) -> new ExceptionalOrder(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                r.getString(3), r.getObject(4, UUID.class)), id, environment());
        if (queue.isEmpty()) return null;
        var order = queue.getFirst();
        try {
            var claim = reserve(order.statement(), order.line(), order.provider(), id, order.actor(), true, false);
            jdbc.update("update app.exception_payment_item set state = 'submitted' where id = ?", id);
            return claim;
        } catch (ReportRejected rejected) {
            if ("payment-not-configured".equals(rejected.code())) throw rejected;
            jdbc.update("update app.exception_payment_item set state = 'blocked', failure_code = ? where id = ?", rejected.code(), id);
            return null;
        }
    }

    @Transactional
    public Claim reserveTest(String phone, String operator, UUID request, UUID actor) {
        if (!properties.sandbox()) throw new ReportRejected("payment-test-disabled", 409);
        beneficiaries.lock();
        var existing = byRequest(request);
        if (existing != null) {
            if (!actor.equals(existing.actorId()) || existing.lineId() != null || !java.util.Objects.equals(existing.wallet(), ArakaProperties.wallet(phone))
                    || !java.util.Objects.equals(existing.provider(), ArakaProperties.provider(operator))) throw new ReportRejected("payment-request-conflict", 409);
            requireEnvironment(existing);
            return new Claim(existing, false);
        }
        return insert(null, new BigDecimal("5000.00"), phone, operator, request, actor);
    }

    // Called after creating the immutable statement and its lines in the caller's transaction.
    Transfer queueGroup(UUID anchor, BigDecimal total, String phone, String operator, UUID request, UUID actor) {
        if (!properties.sandbox()) limits.reserve(total);
        return insert(anchor, total, phone, operator, request, actor).transfer();
    }

    private void requireGroup(Line source, Transfer transfer) {
        beneficiaries.requireGroupCapacity(source.declarant(), 0);
        BigDecimal total = jdbc.query("""
                select sum(l.amount)
                from app.payment_statement_line l join app.prime p on p.id=l.prime_id
                join app.report r on r.id=p.report_id
                where l.statement_id=?
                having bool_and(not l.released and p.status='approved' and r.validation_state='validated'
                    and p.declarant_id=? and btrim(r.reporter_user_id) is not distinct from p.declarant_id
                    and l.amount=p.amount and l.phone=? and p.phone is not distinct from l.phone
                    and btrim(r.reporter_phone) is not distinct from l.phone
                    and not exists (select 1 from app.claimed_invoice_match m where m.report_id=r.id)
                    and not exists (select 1 from app.report_assessment a where a.report_id=r.id and a.unique_invoice='duplicate')
                    and not exists (select 1 from app.duplicate_alert d where (d.report_id=r.id or d.other_report_id=r.id)
                        and (d.status='open' or (d.status='confirmed' and d.priority_report_id<>r.id)))
                    and not exists (select 1 from app.payment_statement_line pl join app.payment_attempt a on a.line_id=pl.id
                        where pl.prime_id=p.id and a.result='paid' and a.reference_code not like 'SIM-%'))
                """, (rs) -> rs.next() ? rs.getBigDecimal(1) : null, source.statement(), source.declarant(), source.phone());
        if (total == null || total.compareTo(transfer.amount()) != 0 || Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from app.prime p join app.report r on r.id=p.report_id
                    where p.declarant_id=? and p.status<>'withdrawn' and nullif(btrim(r.reporter_phone),'')<>?)
                """, Boolean.class, source.declarant(), source.phone()))) throw new ReportRejected("reward-group-blocked", 409);
    }

    private Claim insert(UUID line, BigDecimal amount, String phone, String operator, UUID request, UUID actor) {
        if (!properties.configured()) throw new ReportRejected("payment-not-configured", 503);
        var provider = ArakaProperties.provider(operator);
        var wallet = ArakaProperties.wallet(phone);
        if (provider == null) throw new ReportRejected("payment-operator", 400);
        if (!properties.permits(wallet, provider)) throw new ReportRejected("payment-recipient-blocked", 400);
        if (amount.signum() <= 0 || amount.compareTo(new BigDecimal("999999.99")) > 0) throw new ReportRejected("payment-amount", 400);
        var id = UUID.randomUUID();
        var reference = "FC" + UUID.randomUUID().toString().replace("-", "").substring(0,18);
        jdbc.update("""
                insert into app.payment_transfer
                    (id, request_id, line_id, environment, reference, provider, wallet, amount, state, code, actor_id, next_check_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, 'queued', 'queued', ?, current_timestamp)
                """, id, request, line, environment(), reference, provider, wallet, amount, actor);
        return new Claim(read(id), true);
    }

    public List<UUID> sendDue() {
        if (!properties.configured()) return List.of();
        return jdbc.queryForList("""
                select id from app.payment_transfer where environment = ? and state = 'queued'
                    and next_check_at <= current_timestamp
                order by next_check_at, started_at, id limit 4
                """, UUID.class, environment());
    }

    @Transactional
    public Transfer claimSend(UUID id) {
        if (!properties.configured()) return null;
        beneficiaries.lock();
        var current = read(id);
        requireEnvironment(current);
        if (!"queued".equals(current.state())) return null;
        if (current.lineId() != null) {
            try {
                var source = source(null, current.lineId());
                requireEligible(source, current.actorId(), current.id());
                if (source.direct()) requireGroup(source, current);
                if ((!source.direct() && source.amount().compareTo(current.amount()) != 0)
                        || !current.wallet().equals(ArakaProperties.wallet(source.phone()))) {
                    throw new ReportRejected("payment-beneficiary", 409);
                }
            } catch (ReportRejected rejection) {
                apply(current, ArakaResult.failed(rejection.code()));
                return null;
            }
        }
        var claimed = jdbc.update("""
                update app.payment_transfer set state = 'submitting', code = 'submitting', dispatched_at = clock_timestamp(),
                    updated_at = current_timestamp, next_check_at = current_timestamp + interval '90 seconds'
                where id = ? and state = 'queued' and next_check_at <= current_timestamp
                """, id);
        return claimed == 1 ? read(id) : null;
    }

    @Transactional
    public Transfer submitted(UUID id, ArakaResult result) {
        beneficiaries.lock();
        var current = read(id);
        if ("submitting".equals(current.state())) apply(current, result);
        return read(id);
    }

    @Transactional
    public Check claimCheck(UUID id) {
        beneficiaries.lock();
        var current = read(id);
        requireEnvironment(current);
        if (!List.of("submitting", "pending", "unknown").contains(current.state())) return new Check(current, null);
        var lease = UUID.randomUUID();
        var claimed = jdbc.update("""
                update app.payment_transfer set lease_id = ?, lease_until = current_timestamp + interval '60 seconds',
                    check_count = check_count + 1, next_check_at = current_timestamp + interval '5 minutes'
                where id = ? and (lease_until is null or lease_until < current_timestamp)
                  and (state <> 'submitting' or updated_at <= current_timestamp - interval '90 seconds')
                """, lease, id);
        return new Check(current, claimed == 1 ? lease : null);
    }

    @Transactional
    public Transfer checked(Check check, ArakaResult result) {
        beneficiaries.lock();
        var owners = jdbc.queryForList("select lease_id from app.payment_transfer where id = ?", UUID.class, check.transfer().id());
        var current = read(check.transfer().id());
        if (check.lease() != null && check.lease().equals(owners.getFirst())) {
            if (List.of("submitting", "pending", "unknown").contains(current.state())) apply(current, result);
            jdbc.update("""
                    update app.payment_transfer set lease_id=null, lease_until=null, last_checked_at=current_timestamp where id=?
                    """, current.id());
        }
        return read(current.id());
    }

    @Transactional
    public void applyNotification(UUID id, ArakaNotifications notifications) {
        beneficiaries.lock();
        var event = notifications.claim(id);
        if (event == null) return;
        var transfer = read(event.transferId());
        if (List.of("submitting", "pending", "unknown").contains(transfer.state())) {
            var result = notifications.result(event, transfer.reference(), transfer.transactionId(), transfer.amount(),
                    transfer.wallet(), transfer.provider());
            apply(transfer, result);
            jdbc.update("update app.payment_transfer set last_checked_at=current_timestamp where id=?", transfer.id());
        }
        notifications.completed(id);
    }

    private void apply(Transfer current, ArakaResult result) {
        var outcome = confirm(current, result);
        jdbc.update("""
                update app.payment_transfer set state = ?, code = ?, transaction_id = coalesce(?, transaction_id),
                    provider_reason = case when code=? then coalesce(?, provider_reason) else ? end,
                    proof_confirmed_at = case when ? then current_timestamp end, updated_at = current_timestamp,
                    next_check_at = current_timestamp + case when ? then interval '1 minute'
                        when check_count >= 10 then interval '5 minutes'
                        when check_count >= 3 then interval '2 minutes' else interval '30 seconds' end
                where id = ?
                """, outcome.state(), outcome.code(), outcome.transactionId(), outcome.code(), outcome.providerReason(),
                outcome.providerReason(), outcome.proofVerified(),
                "queued".equals(outcome.state()), current.id());
        if ("production".equals(current.environment()) && "paid".equals(outcome.state()) && current.lineId() != null) {
            var statements = jdbc.queryForList("""
                    insert into app.payment_attempt (id, statement_id, line_id, operator, result, reference_code, actor_id, recorded_at)
                    select case when l.id=t.line_id then t.id else gen_random_uuid() end,
                           l.statement_id, l.id, ?, 'paid', t.reference, t.actor_id, current_timestamp
                    from app.payment_transfer t join app.payment_line_transfer detail on detail.id=t.id
                    join app.payment_statement_line l on l.id=detail.line_id
                    where t.id=? returning statement_id
                    """, UUID.class, "MPESA".equals(current.provider()) ? "m-pesa" : current.provider().toLowerCase(java.util.Locale.ROOT),
                    current.id());
            if (!statements.isEmpty()) paymentSms.paid(statements.getFirst(), current.lineId(), current.id());
        }
    }

    private ArakaResult confirm(Transfer transfer, ArakaResult result) {
        if (!"paid".equals(result.state())) {
            // A later negative status does not clear a conflicting or incomplete report of success.
            if (List.of("proof-mismatch", "proof-incomplete", "provider-transaction-reused").contains(transfer.code())) {
                return transfer.code().equals(result.code()) ? result : ArakaResult.unknown(transfer.code());
            }
            return result;
        }
        if (result.transactionId() == null || "production".equals(transfer.environment()) && !result.proofVerified()) {
            return new ArakaResult("unknown", "proof-incomplete", result.transactionId(), false);
        }
        var alreadyUsed = jdbc.queryForObject("""
                select exists(select 1 from app.payment_transfer
                    where environment = ? and transaction_id = ? and state = 'paid' and id <> ?)
                """, Boolean.class, transfer.environment(), result.transactionId(), transfer.id());
        return Boolean.TRUE.equals(alreadyUsed) ? ArakaResult.unknown("provider-transaction-reused") : result;
    }

    public Transfer read(UUID id) {
        var rows = jdbc.query("select * from app.payment_transfer where id = ?", PaymentTransfers::map, id);
        if (rows.isEmpty()) throw new ReportRejected("payment-transfer-absent", 404);
        return rows.getFirst();
    }

    public List<Transfer> forStatement(UUID statement) {
        return jdbc.query("select t.* from app.payment_transfer t join app.payment_statement_line l on l.id = t.line_id where l.statement_id = ? order by t.started_at desc, t.id", PaymentTransfers::map, statement);
    }
    public List<Transfer> recent() { return jdbc.query("select * from app.payment_transfer order by started_at desc, id limit 30", PaymentTransfers::map); }
    public List<UUID> due() {
        if (!properties.configured()) return List.of();
        return jdbc.queryForList("""
                select id from app.payment_transfer where environment = ? and state in ('pending', 'unknown', 'submitting')
                  and next_check_at <= current_timestamp and check_count < 48
                  and (lease_until is null or lease_until < current_timestamp)
                order by next_check_at limit 4
                """, UUID.class, environment());
    }

    private Transfer byRequest(UUID request) {
        var rows = jdbc.query("select * from app.payment_transfer where request_id = ?", PaymentTransfers::map, request);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    private String environment() { return properties.sandbox() ? "sandbox" : "production"; }
    private void requireEnvironment(Transfer transfer) {
        if (!environment().equals(transfer.environment())) throw new ReportRejected("payment-environment", 409);
    }
    private static Transfer map(ResultSet r, int n) throws SQLException {
        var state = r.getString("state");
        return new Transfer(r.getObject("id", UUID.class), r.getObject("line_id", UUID.class), r.getString("environment"),
                r.getString("reference"), r.getString("provider"), r.getString("wallet"), r.getBigDecimal("amount"), state,
                r.getString("code"), r.getString("transaction_id"), r.getObject("actor_id", UUID.class),
                r.getTimestamp("started_at").toInstant(), r.getTimestamp("updated_at").toInstant());
    }
    private record Line(UUID prime, BigDecimal amount, String phone, boolean released, String status, UUID authorizedBy, String declarant,
            boolean sameBeneficiary, boolean exceptional, UUID report, boolean sameAmount, boolean direct, UUID statement) { }
    private record ExceptionalOrder(UUID statement, UUID line, String provider, UUID actor) { }
}
