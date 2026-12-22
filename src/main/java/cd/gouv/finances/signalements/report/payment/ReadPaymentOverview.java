package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports.Page;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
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
public class ReadPaymentOverview {
    private static final int SIZE = 20;
    private static final Set<String> REGIMES = Set.of("standard", "exception");
    private static final Set<String> STATES = Set.of("paid", "outstanding", "ready", "pending", "uncertain", "blocked");
    private static final String SOURCE = """
            with finance as materialized (
            """ + RewardPaymentAmounts.PER_REWARD + """
            ), obligations as (
                select p.id, p.report_id, r.reference_code, p.amount, finance.paid, finance.outstanding,
                    case when s.exceptional or exists (select 1 from app.qualification q
                        where q.report_id = r.id and q.finding = 'exceptional-validation')
                         then 'exception' else 'standard' end as regime,
                    case
                        when r.validation_state <> 'validated' or p.status = 'withdrawn' then 'closed'
                        when finance.outstanding = 0 and finance.paid > 0 then 'paid'
                        when finance.outstanding = 0 then 'closed'
                        when t.state = 'unknown' then 'uncertain'
                        when t.state in ('queued', 'submitting', 'pending') or exists (
                            select 1 from app.exception_payment_item i join app.exception_payment_batch b on b.id = i.batch_id
                            where i.line_id = l.id and i.state = 'queued' and b.environment = 'production'
                        ) then 'pending'
                        when (
                            (s.status = 'authorized' and p.status = 'approved'
                                and n.state = 'ready' and n.phone = l.phone and p.phone = l.phone)
                            or (l.id is null and p.status in ('proposed','approved')
                                and p.phone = nullif(btrim(r.reporter_phone), '')
                                and p.declarant_id = nullif(btrim(r.reporter_user_id), '')
                                and (n.state is null or (n.state='ready' and n.phone=p.phone))
                                and not exists (select 1 from app.prime other where other.declarant_id=p.declarant_id
                                    and other.status<>'withdrawn' and other.phone<>p.phone))
                            )
                            and (select ps.action from app.prime_suspension ps where ps.declarant_id = p.declarant_id
                                 order by ps.recorded_at desc, ps.id desc limit 1) is distinct from 'suspended'
                            and a.unique_invoice is distinct from 'duplicate'
                            and r.id not in (
                                select report_id from app.duplicate_alert
                                where status = 'open' or (status = 'confirmed' and report_id <> priority_report_id)
                                union all
                                select other_report_id from app.duplicate_alert
                                where status = 'open' or (status = 'confirmed' and other_report_id <> priority_report_id)
                            )
                            then 'ready'
                        else 'blocked'
                    end as state
                from app.prime p
                join app.report r on r.id = p.report_id
                left join app.report_assessment a on a.report_id = r.id
                left join app.payout_number n on n.declarant_id = p.declarant_id
                left join app.payment_statement_line l on l.prime_id = p.id and not l.released
                left join app.payment_statement s on s.id = l.statement_id
                join finance on finance.reward_id = p.id
                left join (
                    select distinct on (pl.prime_id) pl.prime_id, pt.state
                    from app.payment_line_transfer pt
                    join app.payment_statement_line pl on pl.id = pt.line_id
                    where pt.environment = 'production'
                        and (not pl.released or pt.state in ('queued', 'submitting', 'pending', 'unknown'))
                    order by pl.prime_id, case when pt.state in ('queued', 'submitting', 'pending', 'unknown') then 0 else 1 end,
                        pt.started_at desc, pt.id desc
                ) t on t.prime_id = p.id
                where (r.reported_at >= ?::date or ?::date is null)
                  and (r.reported_at < (?::date + 1) or ?::date is null)
            ), amounts as materialized (
                select * from obligations where (? = '' or regime = ?)
            )
            """;

    private final JdbcTemplate jdbc;

    public record Totals(long paid, long outstanding, long ready, long pending, long uncertain, long blocked) { }
    public record Entry(UUID id, UUID reportId, String reportReference, String regime, String state,
            long amount, long paid, long outstanding) { }
    public record Overview(Totals totals, Page<Entry> entries) { }

    public Overview read(LocalDate from, LocalDate to, String regime, String state, int requestedPage) {
        if (from != null && to != null && from.isAfter(to)
                || regime != null && !REGIMES.contains(regime)
                || state != null && !STATES.contains(state)) {
            throw new ReportRejected("validation", 400);
        }
        var scope = regime == null ? "" : regime;
        var totals = jdbc.queryForObject(SOURCE + """
                select coalesce(sum(paid), 0), coalesce(sum(outstanding), 0),
                       coalesce(sum(outstanding) filter (where state = 'ready'), 0),
                       coalesce(sum(outstanding) filter (where state = 'pending'), 0),
                       coalesce(sum(outstanding) filter (where state = 'uncertain'), 0),
                       coalesce(sum(outstanding) filter (where state = 'blocked'), 0)
                from amounts
                """, (row, index) -> new Totals(row.getLong(1), row.getLong(2), row.getLong(3),
                row.getLong(4), row.getLong(5), row.getLong(6)), from, from, to, to, scope, scope);
        if (state == null) return new Overview(totals, null);
        var filter = switch (state) {
            case "paid" -> " where paid > 0";
            case "outstanding" -> " where outstanding > 0";
            default -> " where outstanding > 0 and state = ?";
        };
        var arguments = new ArrayList<Object>(Arrays.asList(from, from, to, to, scope, scope));
        if (filter.endsWith("?")) arguments.add(state);
        var total = jdbc.queryForObject(SOURCE + "select count(*) from amounts" + filter, Long.class, arguments.toArray());
        var page = (int) Math.max(0, Math.min(requestedPage, Math.max(0, total - 1) / SIZE));
        arguments.add(SIZE);
        arguments.add((long) page * SIZE);
        var items = jdbc.query(SOURCE + "select * from amounts" + filter + """
                 order by amount desc, id limit ? offset ?
                """, (row, index) -> new Entry(row.getObject("id", UUID.class), row.getObject("report_id", UUID.class),
                row.getString("reference_code"), row.getString("regime"), row.getString("state"), row.getLong("amount"),
                row.getLong("paid"), row.getLong("outstanding")), arguments.toArray());
        return new Overview(totals, new Page<>(items, page, SIZE, total));
    }
}
