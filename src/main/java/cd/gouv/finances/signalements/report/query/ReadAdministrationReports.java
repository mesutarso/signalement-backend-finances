package cd.gouv.finances.signalements.report.query;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.payment.RewardPaymentAmounts;
import cd.gouv.finances.signalements.report.validation.ReviewPeriod;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadAdministrationReports {
    private static final int SIZE = 20;
    public static final String REPORTS_WITH_OUTCOME = """
            with reports as (
                select r.*, latest.seller_name as historical_name, latest.seller_tax_id as historical_tax_id,
                    latest.decision as historical_decision,
                    case
                        when r.validation_state = 'validated' or latest.decision = 'confirm' then 'validated'
                        when (r.validation_state = 'rejected' or latest.decision = 'reject')
                            and (r.screening_reason = 'duplicate' or r.id in (
                                select report_id from app.duplicate_alert
                                where status = 'confirmed' and report_id <> priority_report_id
                                union all
                                select other_report_id from app.duplicate_alert
                                where status = 'confirmed' and other_report_id <> priority_report_id
                            )) then 'duplicate'
                        when r.validation_state = 'rejected' or latest.decision = 'reject' then 'rejected'
                        else 'pending'
                    end as outcome
                from app.report r
                left join lateral (
                    select q.decision, q.seller_name, q.seller_tax_id from app.qualification q
                    where q.report_id = r.id and r.validation_state = 'legacy'
                    order by q.recorded_at desc, q.id desc limit 1
                ) latest on true
            )
            """;
    public static final String SELLER_SCOPE = """
            , sellers as (
                select r.id, case when btrim(r.title) in (r.reference_code, r.external_id) then null else r.title end as title,
                    outcome, r.reported_at,
                    upper(coalesce(nullif(btrim(a.seller_tax_id), ''), nullif(btrim(historical_tax_id), ''))) as tax_id,
                    coalesce(nullif(btrim(a.seller_name), ''), nullif(btrim(historical_name), '')) as seller_name
                from reports r left join app.report_assessment a on a.report_id = r.id
            )
            """;
    private static final String SELLERS = REPORTS_WITH_OUTCOME + SELLER_SCOPE;

    private final JdbcTemplate jdbc;

    @Value("${app.validation.analysis-enabled:true}")
    private boolean analysisEnabled;

    public record Page<T>(List<T> items, int page, int size, long total) { }
    public record Declarant(UUID reportId, String reference, String name, boolean identified,
                            long total, long validated, long validatedRewardAmount, long paidAmount,
                            long outstandingAmount, long rejected, long duplicates, long pending) { }
    public record Company(String taxId, String name, long total, long validated, long rejected,
                          long pending, long duplicates, Boolean registryVerified) { }
    public record CompanyReport(UUID id, String title, LocalDateTime reportedAt, String outcome) { }
    public record CompanyDetails(Company company, Page<CompanyReport> reports) { }
    public record Payment(UUID reportId, String reference, int amount, String status, UUID statementId) { }
    public record ReturnedInvoice(UUID reportId, String reference, String documentNumber, String sellerName,
                                  String declarant, String reason, Instant returnedAt, String returnedBy) { }
    public record Analysis(boolean enabled, long queued, long running, long completed, long failed) { }
    public record Treatment(UUID id, UUID reportId, String reference, String agent, Instant startedAt,
                            Instant endedAt, String outcome, String releasedBy) { }
    public record RecentReport(UUID id, String identifier, LocalDateTime reportedAt, String title,
                               String state, String validationState, String sellerName) { }
    public record Dashboard(long total, long doubt, long validated, long rejected, List<RecentReport> reports) { }

    @PreAuthorize("hasAuthority('report.read') and !hasRole('AGENT')")
    public Dashboard dashboard() {
        var reports = jdbc.query("""
                select report.id, report.external_id, report.reported_at, report.title,
                       report.state, report.validation_state,
                       coalesce(nullif(btrim(a.seller_name), ''), ocr.seller_name) as seller_name
                from (select id, external_id, reported_at, reference_code, title, state, validation_state
                      from app.report order by reported_at desc, reference_code, id limit 7) report
                left join app.report_assessment a on a.report_id = report.id
                """ + ReadReportsQuery.OCR_SELLER + """
                order by report.reported_at desc, report.reference_code, report.id
                """, (row, n) -> new RecentReport(row.getObject(1, UUID.class), row.getString(2),
                row.getObject(3, LocalDateTime.class), row.getString(4), row.getString(5), row.getString(6), row.getString(7)));
        return jdbc.queryForObject("""
                select count(*), count(*) filter (where validation_state = 'doubt'),
                    count(*) filter (where validation_state = 'validated' or (
                        validation_state = 'legacy' and (
                            select q.decision from app.qualification q where q.report_id = r.id
                            order by q.recorded_at desc, q.id desc limit 1
                        ) = 'confirm')),
                    count(*) filter (where validation_state = 'rejected')
                from app.report r
                """, (row, n) -> new Dashboard(row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4), reports));
    }

    public record UpdateRevision(String revision) { }

    @PreAuthorize("hasAuthority('report.read') and hasAuthority('report.review')")
    public Page<ReturnedInvoice> returnedInvoices(int requested, boolean showIdentity) {
        // Reanalysis can change the current revision. Keep the original reason and
        // author of the latest payment return until a new decision clears it.
        return page("""
                with returned as (
                    select r.id, r.reference_code, a.document_number, a.seller_name,
                        case when ? then r.reporter_name end as declarant, a.payment_review_reason,
                        event.recorded_at, u.username
                    from app.report_assessment a
                    join app.report r on r.id = a.report_id
                    join lateral (
                        select e.actor_id, e.recorded_at from app.assessment_event e
                        where e.report_id = r.id and e.origin = 'correction' and e.decision = 'doubt'
                            and e.reason = a.payment_review_reason
                        order by e.revision desc limit 1
                    ) event on true
                    left join app.user_account u on u.id = event.actor_id
                    where a.payment_review_reason is not null and r.validation_state = 'doubt'
                        and not exists (select 1 from app.paid_reward paid where paid.report_id = r.id)
                )
                """, "returned", "recorded_at, id", requested, (row, n) -> new ReturnedInvoice(
                row.getObject("id", UUID.class), row.getString("reference_code"), row.getString("document_number"),
                row.getString("seller_name"), row.getString("declarant"), row.getString("payment_review_reason"),
                row.getTimestamp("recorded_at").toInstant(), row.getString("username")), showIdentity);
    }

    @PreAuthorize("hasAuthority('report.monitor')")
    public Page<Treatment> history(int requested, ReviewPeriod period, UUID actor, boolean activeOnly) {
        return treatments(requested, period, actor, activeOnly, true);
    }

    @PreAuthorize("hasAuthority('report.review') and #actor != null and #actor == principal.accountId")
    public Page<Treatment> myHistory(int requested, ReviewPeriod period, UUID actor, boolean activeOnly) {
        return treatments(requested, period, actor, activeOnly, false);
    }

    private Page<Treatment> treatments(int requested, ReviewPeriod period, UUID actor, boolean activeOnly, boolean monitor) {
        var agent = actor == null ? "" : "and s.actor_id = ?";
        var active = activeOnly ? "and s.ended_at is null and s.expires_at > statement_timestamp()" : "";
        return page(period.sessions() + """
                , sessions as (
                    select s.id, s.report_id, r.reference_code, u.username, s.started_at, s.finished, s.result,
                        %s as released_by
                    from reviews s join app.report r on r.id = s.report_id
                    join app.user_account u on u.id = s.actor_id
                    left join app.user_account a on a.id = s.released_by
                    where true %s %s
                )
                """.formatted(monitor ? "a.username" : "null", agent, active),
                "sessions", "finished is null desc, started_at desc, id", requested, (row, i) -> {
            var finished = row.getTimestamp("finished");
            return new Treatment(row.getObject("id", UUID.class), row.getObject("report_id", UUID.class),
                    row.getString("reference_code"), row.getString("username"), row.getTimestamp("started_at").toInstant(),
                    finished == null ? null : finished.toInstant(), row.getString("result"), row.getString("released_by"));
        }, actor == null ? new Object[0] : new Object[]{actor});
    }

    @PreAuthorize("hasAnyAuthority('report.read', 'reward.read', 'payment.read')")
    public UpdateRevision revision() {
        return jdbc.queryForObject("""
                select (select count(*) from app.assessment_event) as decisions,
                       (select count(*) from app.review_session) as sessions,
                       (select count(*) from app.review_session
                         where ended_at is null and expires_at > statement_timestamp()) as active,
                       (statement_timestamp() at time zone 'Africa/Kinshasa')::date as review_day
                """, (row, index) -> new UpdateRevision(row.getLong("decisions") + ":" + row.getLong("sessions")
                        + ":" + row.getLong("active") + ":" + row.getString("review_day")));
    }

    @PreAuthorize("hasRole('ADMINISTRATOR')")
    public Page<Declarant> declarants(int page, String sort) {
        var order = switch (sort) {
            case "reports" -> "total desc, report_id";
            case "rewards" -> "validated_reward_amount desc, total desc, report_id";
            case "paid" -> "paid_amount desc, total desc, report_id";
            case "paid-asc" -> "paid_amount asc, total desc, report_id";
            case "outstanding" -> "outstanding_amount desc, total desc, report_id";
            default -> throw new ReportRejected("validation", 400);
        };
        var grouped = REPORTS_WITH_OUTCOME + """
                , grouped as (
                    select (array_agg(reports.id order by reported_at desc nulls last, reports.id desc))[1] as report_id,
                        (array_agg(reference_code order by reported_at desc nulls last, reports.id desc))[1] as reference,
                        (array_agg(reporter_name order by reported_at desc nulls last, reports.id desc)
                            filter (where nullif(btrim(reporter_name), '') is not null))[1] as name,
                        nullif(btrim(reporter_user_id), '') is not null as identified,
                        count(*) as total, count(*) filter (where outcome = 'validated') as validated,
                        coalesce(sum(reward.amount) filter (where outcome = 'validated' and reward.status <> 'withdrawn'), 0) as validated_reward_amount,
                        coalesce(sum(finance.paid), 0) as paid_amount,
                        coalesce(sum(finance.outstanding), 0) as outstanding_amount,
                        count(*) filter (where outcome = 'rejected') as rejected,
                        count(*) filter (where outcome = 'duplicate') as duplicates,
                        count(*) filter (where outcome = 'pending') as pending
                    from reports
                    left join app.prime reward on reward.report_id = reports.id
                    left join (
                """ + RewardPaymentAmounts.PER_REWARD + """
                    ) finance on finance.reward_id = reward.id
                    group by nullif(btrim(reporter_user_id), ''),
                        case when nullif(btrim(reporter_user_id), '') is null then reports.id end
                )
                """;
        return page(grouped, "grouped", order, page, (r, n) -> new Declarant(
                r.getObject("report_id", UUID.class), r.getString("reference"), r.getString("name"), r.getBoolean("identified"),
                r.getLong("total"), r.getLong("validated"), r.getLong("validated_reward_amount"),
                r.getLong("paid_amount"), r.getLong("outstanding_amount"), r.getLong("rejected"),
                r.getLong("duplicates"), r.getLong("pending")));
    }

    @PreAuthorize("hasRole('ADMINISTRATOR')")
    public Page<Company> companies(int page) {
        return companyPage(page, false, "");
    }

    @PreAuthorize("hasAuthority('dossier.read')")
    public Page<Company> establishments(int page, String search) {
        return companyPage(page, true, search == null ? "" : search.strip());
    }

    private Page<Company> companyPage(int page, boolean includeRegistryOnly, String search) {
        var order = includeRegistryOnly ? "(registry_verified is not null) desc, total desc, tax_id, name"
                : "total desc, tax_id, name";
        var relation = "companies";
        var parameters = new Object[0];
        if (!search.isEmpty()) {
            relation = """
                    (select * from companies
                     where strpos(lower(tax_id), lower(?)) > 0
                        or strpos(lower(name), lower(?)) > 0) as matching
                    """;
            parameters = new Object[] {search, search};
        }
        return page(companies(includeRegistryOnly, "true"), relation, order, page, ReadAdministrationReports::company, parameters);
    }

    @PreAuthorize("hasAuthority('dossier.read')")
    public CompanyDetails companyDetails(String taxId, String name, int page) {
        var nif = taxId == null ? "" : taxId.strip();
        var byTaxId = !nif.isEmpty();
        var key = byTaxId ? nif : name == null ? "" : name.strip();
        if (key.isEmpty() || byTaxId && name != null && !name.isBlank()) {
            throw new ReportRejected("validation", 400);
        }
        var companyScope = byTaxId ? "tax_id = upper(?)" : "tax_id is null and lower(name) = lower(?)";
        var reportScope = byTaxId ? "tax_id = upper(?)" : "tax_id is null and lower(seller_name) = lower(?)";
        // Limit aggregation to this seller while retaining registry-only companies in the full join.
        var companies = jdbc.query(companies(true, reportScope) + "select * from companies where " + companyScope
                + " order by registry_verified desc nulls last, name limit 1", ReadAdministrationReports::company, key, key);
        if (companies.isEmpty()) throw new ReportRejected("company-absent", 404);
        var reports = page(SELLERS, "(select * from sellers where " + reportScope + ") as matching",
                "reported_at desc nulls last, id", page, (row, index) -> new CompanyReport(
                        row.getObject("id", UUID.class), row.getString("title"),
                        row.getObject("reported_at", LocalDateTime.class), row.getString("outcome")), key);
        return new CompanyDetails(companies.getFirst(), reports);
    }

    private static String companies(boolean includeRegistryOnly, String sellerFilter) {
        var registryJoin = includeRegistryOnly ? "full join" : "left join";
        return SELLERS + """
                , grouped as (
                    select tax_id,
                        (array_agg(seller_name order by reported_at desc nulls last, id desc)
                            filter (where seller_name is not null))[1] as name,
                        count(*) filter (where outcome <> 'duplicate') as total,
                        count(*) filter (where outcome = 'validated') as validated,
                        count(*) filter (where outcome = 'rejected') as rejected,
                        count(*) filter (where outcome = 'pending') as pending,
                        count(*) filter (where outcome = 'duplicate') as duplicates
                    from sellers
                    where (tax_id is not null or seller_name is not null) and (%s)
                    group by tax_id, case when tax_id is null then lower(seller_name) end
                ), companies as (
                    select coalesce(c.tax_id, upper(btrim(t.tax_id))) as tax_id,
                        coalesce(c.name, nullif(btrim(t.name), '')) as name,
                        coalesce(c.total, 0) as total, coalesce(c.validated, 0) as validated,
                        coalesce(c.rejected, 0) as rejected, coalesce(c.pending, 0) as pending,
                        coalesce(c.duplicates, 0) as duplicates, t.verified as registry_verified
                    from grouped c %s app.taxpayer t on lower(c.tax_id) = lower(btrim(t.tax_id))
                )
                """.formatted(sellerFilter, registryJoin);
    }

    private static Company company(ResultSet r, int rowNumber) throws SQLException {
        return new Company(
                r.getString("tax_id"), r.getString("name"), r.getLong("total"), r.getLong("validated"),
                r.getLong("rejected"), r.getLong("pending"), r.getLong("duplicates"),
                r.getObject("registry_verified", Boolean.class));
    }

    @PreAuthorize("hasAuthority('payment.read') and hasAuthority('report.read')")
    public Page<Payment> payments(int page, UUID reportId, String status) {
        if (status != null && !Set.of("preparing", "to-pay", "pending", "paid", "failed", "unknown").contains(status)) {
            throw new ReportRejected("validation", 400);
        }
        var payments = """
                with payments as (
                    select r.id as report_id, r.reference_code, coalesce(line.amount, p.amount) as amount,
                        line.statement_id, r.reported_at,
                        case
                            when attempt.result = 'paid' or transfer.state = 'paid' then 'paid'
                            when transfer.state in ('queued', 'submitting', 'pending') then 'pending'
                            when transfer.state = 'unknown' or attempt.result = 'unknown' and transfer.state is null then 'unknown'
                            when transfer.state = 'failed' or attempt.result = 'failed' then 'failed'
                            when exists (select 1 from app.claimed_invoice_match m where m.report_id=r.id) then 'preparing'
                            when line.id is null or statement.status = 'authorized' then 'to-pay'
                            else 'preparing'
                        end as status
                    from app.prime p join app.report r on r.id = p.report_id
                    left join app.payment_statement_line line on line.prime_id = p.id and not line.released
                    left join app.payment_statement statement on statement.id = line.statement_id
                    left join lateral (
                        select result from app.payment_attempt
                        where line_id = line.id and left(coalesce(reference_code, ''), 4) <> 'SIM-'
                        order by (result = 'paid') desc, recorded_at desc, id desc limit 1
                    ) attempt on true
                    left join lateral (
                        select state from app.payment_line_transfer
                        where line_id = line.id and environment = 'production'
                        order by started_at desc, id desc limit 1
                    ) transfer on true
                    where (p.status in ('proposed','approved') and r.validation_state = 'validated'
                        or attempt.result = 'paid' or transfer.state in ('paid', 'queued', 'submitting', 'pending', 'unknown'))
                    %s
                ), filtered as (select * from payments %s)
                """.formatted(reportId == null ? "" : "and r.id = ?", status == null ? "" : "where status = ?");
        var args = new ArrayList<>();
        if (reportId != null) args.add(reportId);
        if (status != null) args.add(status);
        return page(payments, "filtered", "reported_at desc nulls last, report_id", page, (r, n) -> new Payment(
                r.getObject("report_id", UUID.class), r.getString("reference_code"), r.getInt("amount"),
                r.getString("status"), r.getObject("statement_id", UUID.class)), args.toArray());
    }

    @PreAuthorize("hasAuthority('import.read')")
    public Analysis analysis() {
        return jdbc.queryForObject("""
                select count(*) filter (where job_state = 'queued') as queued,
                    count(*) filter (where job_state = 'running') as running,
                    count(*) filter (where job_state = 'done' and error_code is null) as completed,
                    count(*) filter (where job_state = 'done' and error_code is not null) as failed
                from app.report_assessment
                """, (row, n) -> new Analysis(analysisEnabled, row.getLong("queued"), row.getLong("running"),
                row.getLong("completed"), row.getLong("failed")));
    }

    private <T> Page<T> page(String ctes, String relation, String order, int requested, RowMapper<T> row, Object... parameters) {
        var page = Math.max(0, requested);
        var total = jdbc.queryForObject(ctes + "select count(*) from " + relation, Long.class, parameters);
        if (total == null || total == 0) return new Page<>(List.of(), page, SIZE, 0);
        var args = new ArrayList<>(List.of(parameters));
        args.add(SIZE);
        args.add(page * (long) SIZE);
        var items = jdbc.query(ctes + "select * from " + relation + " order by " + order + " limit ? offset ?", row, args.toArray());
        return new Page<>(items, page, SIZE, total);
    }
}
