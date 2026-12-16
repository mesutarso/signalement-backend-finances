package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports.Page;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('payment.read')")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadPaymentJournal {
    private static final int SIZE = 20;
    private static final Set<String> STATES = Set.of("paid", "failed", "pending", "unknown");
    private static final String SOURCE = """
            with attempts as (
                select t.id, l.prime_id, l.statement_id, s.reference_code as statement_reference,
                    t.reference, t.transaction_id, t.provider, t.amount, t.state, t.code,
                    t.started_at, t.updated_at, t.last_checked_at, t.provider_reason,
                    coalesce(t.reward_selection_id, i.batch_id) as batch_id,
                    case when t.environment='production' then (select m.status from app.payment_sms m
                        where m.statement_id=s.id and m.declarant_id=p.declarant_id and m.kind='ready') end as ready_sms,
                    case when t.environment='production' then (select m.status from app.payment_sms m
                        where m.statement_id=s.id and m.declarant_id=p.declarant_id and m.kind='paid'
                          and (m.transfer_id=t.id or m.transfer_id is null)
                        order by m.transfer_id is null, m.confirmed_amount desc limit 1) end as paid_sms,
                    t.state='failed' and not l.released and not s.exceptional and not s.direct and s.status='authorized' as retryable,
                    row_number() over (partition by l.prime_id order by t.started_at desc, t.id desc) as attempt_number
                from app.payment_transfer t
                join app.payment_statement_line l on l.id=t.line_id
                join app.payment_statement s on s.id=l.statement_id
                join app.prime p on p.id=l.prime_id
                left join app.exception_payment_item i on i.id=t.request_id
                where t.environment=?
            )
            """;

    private final JdbcTemplate jdbc;
    private final ArakaProperties properties;
    private final PaymentBalanceMonitor balance;
    private final PaymentLimits limits;
    public record Health(Instant checkedAt, Instant lastSuccess, Instant interruptedAt, int failures,
            boolean stale, long unconfirmed, boolean enabled) { }

    public Health health() {
        return jdbc.queryForObject("""
                select checked_at, last_success, interrupted_at, failures,
                    checked_at is null or checked_at < current_timestamp - interval '4 minutes' as stale,
                    (select count(*) from app.payment_transfer t
                      where t.environment='production' and t.state in ('submitting','pending','unknown')
                        and coalesce(t.dispatched_at,t.started_at) < current_timestamp - interval '15 minutes'
                        and not exists (select 1 from app.araka_notification n where n.transfer_id=t.id)) as missing
                from app.webhook_health where name='araka'
                """, (row,index) -> new Health(instant(row,"checked_at"), instant(row,"last_success"),
                        instant(row,"interrupted_at"), row.getInt("failures"), row.getBoolean("stale"),
                        row.getLong("missing"), !properties.sandbox() && properties.liveEnabled()));
    }

    private static Instant instant(ResultSet row, String key) throws SQLException {
        var stamp = row.getTimestamp(key);
        return stamp == null ? null : stamp.toInstant();
    }

    public record Counts(long paid, long failed, long pending, long unknown) { }
    public record Entry(UUID id, UUID rewardId, UUID statementId, String statementReference, String reference,
                        String transactionId, String provider, BigDecimal amount, String state, String code,
                        Instant startedAt, Instant updatedAt, Instant lastCheckedAt, String providerReason,
                        String readySms, String paidSms, boolean retryable, UUID batchId) { }
    public record OperatorAmounts(String operator, BigDecimal paid, BigDecimal pending, BigDecimal refused, BigDecimal uncertain) { }
    public record Monitoring(List<OperatorAmounts> operators, long overdueTransfers, long smsIssues,
            BigDecimal dueAmount, PaymentBalanceMonitor.Snapshot balance, PaymentLimits.Budget budget, Health webhook) { }
    public record Journal(String environment, String activeEnvironment, boolean configured, Counts counts, Page<Entry> entries,
            Monitoring monitoring) { }

    public Journal read(String requestedEnvironment, String status, int requestedPage) {
        var environment = environment(requestedEnvironment);
        if (status != null && !STATES.contains(status)) throw new ReportRejected("validation", 400);
        var counts = jdbc.queryForObject(SOURCE + """
                select count(*) filter (where state='paid') as paid, count(*) filter (where state='failed') as failed,
                    count(*) filter (where state in ('queued','pending','submitting')) as pending,
                    count(*) filter (where state='unknown') as unknown
                from attempts where attempt_number=1
                """, (row, index) -> new Counts(row.getLong("paid"), row.getLong("failed"), row.getLong("pending"),
                        row.getLong("unknown")), environment);
        var total = switch (status == null ? "" : status) {
            case "paid" -> counts.paid();
            case "failed" -> counts.failed();
            case "pending" -> counts.pending();
            case "unknown" -> counts.unknown();
            default -> counts.paid() + counts.failed() + counts.pending() + counts.unknown();
        };
        var page = (int) Math.max(0, Math.min(requestedPage, Math.max(0, total - 1) / SIZE));
        var entries = jdbc.query(SOURCE + """
                select * from attempts where attempt_number=1
                    and (? = '' or case when state in ('queued','submitting') then 'pending' else state end = ?)
                order by started_at desc, id desc limit ? offset ?
                """, ReadPaymentJournal::entry, environment, status == null ? "" : status, status, SIZE, (long) page * SIZE);
        return new Journal(environment, environment(null), properties.configured(), counts, new Page<>(entries, page, SIZE, total), monitoring(environment));
    }

    private Monitoring monitoring(String environment) {
        var operators = jdbc.query(SOURCE + """
                select provider, coalesce(sum(amount) filter (where state='paid'), 0),
                       coalesce(sum(amount) filter (where state in ('pending','queued','submitting')), 0),
                       coalesce(sum(amount) filter (where state='failed'), 0),
                       coalesce(sum(amount) filter (where state='unknown'), 0)
                from attempts where attempt_number=1 group by provider order by provider
                """, (row, index) -> new OperatorAmounts(row.getString(1), row.getBigDecimal(2), row.getBigDecimal(3),
                row.getBigDecimal(4), row.getBigDecimal(5)), environment);
        var overdue = jdbc.queryForObject(SOURCE + """
                select count(*) from attempts where attempt_number=1 and state in ('queued','pending','submitting','unknown')
                    and started_at <= current_timestamp - interval '30 minutes'
                """, Long.class, environment);
        var production = "production".equals(environment);
        var smsIssues = production ? jdbc.queryForObject("""
                select count(*) from app.payment_sms where status in ('failed','unknown')
                   or (status in ('sending','queued') and available_at <= current_timestamp - interval '30 minutes')
                """, Long.class) : 0L;
        var due = production ? jdbc.queryForObject("""
                select coalesce(sum(l.amount), 0) from app.payment_statement_line l
                join app.payment_statement s on s.id=l.statement_id where s.status='authorized' and not l.released
                  and not exists(select 1 from app.payment_attempt a where a.line_id=l.id and a.result='paid')
                """, BigDecimal.class) : null;
        return new Monitoring(operators, overdue, smsIssues, due, environment.equals(environment(null)) ? balance.current() : null,
                production ? limits.budget() : null, production ? health() : null);
    }

    public List<Entry> history(String environment, UUID rewardId) {
        return jdbc.query(SOURCE + """
                select * from attempts where id in (
                    select t.id from app.payment_line_transfer t
                    join app.payment_statement_line l on l.id=t.line_id where l.prime_id=?
                ) order by started_at desc, id desc
                """,
                ReadPaymentJournal::entry, environment(environment), rewardId);
    }

    public List<Entry> batch(String environment, UUID id) {
        return jdbc.query(SOURCE + """
                select * from attempts where batch_id=?
                union all
                select i.id, l.prime_id, l.statement_id, s.reference_code, null, null, i.provider, l.amount,
                    i.state, i.failure_code, b.created_at, b.created_at, null, null, b.id,
                    null, null, false, 1
                from app.exception_payment_item i
                join app.exception_payment_batch b on b.id=i.batch_id
                join app.payment_statement_line l on l.id=i.line_id
                join app.payment_statement s on s.id=l.statement_id
                where b.environment=? and b.id=? and i.state in ('queued','blocked')
                order by started_at, id
                """, ReadPaymentJournal::entry, environment(environment), id, environment, id);
    }

    private String environment(String requested) {
        if (requested == null) return properties.sandbox() ? "sandbox" : "production";
        if (!Set.of("sandbox", "production").contains(requested)) throw new ReportRejected("payment-environment", 400);
        return requested;
    }

    private static Entry entry(ResultSet row, int index) throws SQLException {
        var checkedAt = row.getTimestamp("last_checked_at");
        return new Entry(row.getObject("id", UUID.class), row.getObject("prime_id", UUID.class),
                row.getObject("statement_id", UUID.class), row.getString("statement_reference"), row.getString("reference"),
                row.getString("transaction_id"), row.getString("provider"), row.getBigDecimal("amount"), row.getString("state"),
                row.getString("code"), row.getTimestamp("started_at").toInstant(), row.getTimestamp("updated_at").toInstant(),
                checkedAt == null ? null : checkedAt.toInstant(), row.getString("provider_reason"),
                row.getString("ready_sms"), row.getString("paid_sms"), row.getBoolean("retryable"),
                row.getObject("batch_id", UUID.class));
    }
}
