package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class DeclarantRewards {
    private static final int SIZE = 20;
    private final JdbcTemplate jdbc;
    private final ArakaProperties araka;

    public record Group(UUID reportId, String name, String phone, long validated, long due, long amount, List<Integer> amounts,
            long pending, long reserved, long returned, long duplicates, long tested, String blocker, String version) { }
    public record Page(List<Group> items, int page, int size, long total, String environment, boolean paymentConfigured) { }
    public record Report(UUID id, String reference, LocalDate date, String outcome, Integer amount, String state, String reason) { }
    record Selection(Group group, String declarant, UUID[] dueIds, UUID[] reviewIds) { }

    // One source for the screen and the locked payment/return commands. A failed
    // direct order can be replaced, but an unresolved order keeps every invoice.
    private static final String UNPAID = " and not exists (select 1 from app.paid_reward paid where paid.report_id=r.id) ";
    private static final String INVOICES = """
            with invoices as materialized (
                select p.id, p.report_id, p.declarant_id, p.amount, p.phone, p.status, p.recorded_at, p.updated_at,
                    r.reporter_name, r.reported_at, t.id as transfer_id,
                    case
                        when t.state in ('queued','submitting','pending','unknown') or exists (
                            select 1 from app.exception_payment_item i where i.line_id=l.id and i.state='queued') then 'pending'
                        when t.state='paid' and t.environment=? then 'tested'
                        when s.id is not null and not s.direct then 'reserved'
                        when exists (select 1 from app.claimed_invoice_match m where m.report_id=r.id) then 'duplicate'
                        when p.status='returned' then 'returned'
                        else 'due'
                    end as state,
                    (p.phone is not null and p.phone is not distinct from nullif(btrim(r.reporter_phone),'')
                        and p.declarant_id is not distinct from nullif(btrim(r.reporter_user_id),'')) as consistent,
                    (a.unique_invoice='duplicate' or exists (select 1 from app.duplicate_alert d
                        where (d.report_id=r.id or d.other_report_id=r.id)
                        and (d.status='open' or (d.status='confirmed' and d.priority_report_id<>r.id)))) as duplicate
                from app.prime p join app.report r on r.id=p.report_id
                left join app.report_assessment a on a.report_id=r.id
                left join app.payment_statement_line l on l.prime_id=p.id and not l.released
                left join app.payment_statement s on s.id=l.statement_id
                left join lateral (
                    select id, state, environment from app.payment_line_transfer
                    where line_id=l.id and (environment='production' or environment=?)
                    order by (state<>'failed') desc, (environment='production') desc, started_at desc, id desc limit 1
                ) t on true
                where r.validation_state='validated' and p.status<>'withdrawn'
            """ + UNPAID;
    private static final String GROUPS = """
            ), grouped as (
                select declarant_id, (array_agg(report_id order by recorded_at desc, id))[1] as report_id,
                    (array_agg(reporter_name order by reported_at desc nulls last, id)
                        filter (where nullif(btrim(reporter_name),'') is not null))[1] as name,
                    max(recorded_at) as recent, count(*) as validated,
                    count(*) filter (where state='pending') as pending,
                    count(*) filter (where state='reserved') as reserved,
                    count(*) filter (where state='tested') as tested,
                    count(*) filter (where state='duplicate') as duplicates,
                    array_agg(id order by recorded_at, id) filter (where state='due') as due_ids,
                    array_agg(amount order by recorded_at, id) filter (where state='due') as amounts,
                    array_agg(id order by id) filter (where state in ('returned','duplicate')) as review_ids,
                    coalesce(sum(amount) filter (where state='due'),0) as amount,
                    case when count(distinct phone)=1 then min(phone) end as phone,
                    bool_and(consistent) filter (where state='due') as consistent,
                    bool_or(duplicate) filter (where state='due') as duplicate,
                    encode(sha256(convert_to(jsonb_agg(jsonb_build_array(id,amount,phone,state,status,recorded_at,updated_at,transfer_id)
                        order by id)::text,'UTF8')),'hex') as version
                from invoices group by declarant_id
            )
            select g.*, case
                when g.amount=0 then null
                when g.pending>0 then 'pending'
                when not g.consistent or g.phone is null or (n.state is not null and (n.state<>'ready' or n.phone<>g.phone)) then 'phone'
                when g.duplicate then 'duplicate'
                when (select action from app.prime_suspension where declarant_id=g.declarant_id
                    order by recorded_at desc, id desc limit 1)='suspended' then 'suspended'
            end as blocker
            from grouped g
            left join app.payout_number n on n.declarant_id=g.declarant_id
            """;

    String environment() { return araka.sandbox() ? "sandbox" : "production"; }

    @PreAuthorize("hasAnyAuthority('reward.read','payment.execute')")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(int requested, String sort, boolean showName, String query) {
        var order = switch (sort) {
            case "amount-desc" -> "amount desc";
            case "amount-asc" -> "amount asc";
            case "recent" -> "(amount>0) desc, recent desc";
            default -> throw new ReportRejected("validation", 400);
        };
        var term = query.strip();
        if (term.length() > 120) throw new ReportRejected("validation", 400);
        var key = Normalizer.normalize(term, Normalizer.Form.NFD).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
        var number = key.matches("[0-9]+") ? key.replaceFirst("^(?:00)?2430?(?=[89])", "0") : null;
        var name = showName && number == null && !key.isEmpty() ? key : null;
        // Match the displayed declarant after grouping so the filter never changes
        // which invoices are selected, their total or the version used for payment.
        var sql = "with matches as (" + INVOICES + GROUPS + """
                where ? or strpos(regexp_replace(regexp_replace(g.phone, '[^0-9]', '', 'g'), '^(00)?2430?', '0'), ?) > 0
                    or strpos(regexp_replace(lower(normalize(g.name, NFD)), '[^[:alnum:]]', '', 'g'), ?) > 0
                ), paging as (
                    select count(*) as total, least(?, (count(*) - 1) / ?) as page from matches
                )
                select m.*, paging.total, paging.page from matches m cross join paging
                order by
                """ + order + ", report_id limit ? offset (select page * ? from paging)";
        return jdbc.query(sql, rows -> {
            var groups = new ArrayList<Group>();
            long total = 0;
            int page = 0;
            while (rows.next()) {
                total = rows.getLong("total");
                page = rows.getInt("page");
                groups.add(selection(rows, showName).group());
            }
            return new Page(groups, page, SIZE, total, environment(), araka.configured());
        }, environment(), environment(), term.isEmpty(), number, name, Math.max(0, requested), SIZE, SIZE, SIZE);
    }

    Selection current(UUID report, String version) {
        var rows = jdbc.query(INVOICES + " and p.declarant_id=(select declarant_id from app.prime where report_id=?) " + GROUPS,
                (row, i) -> selection(row, false), environment(), environment(), report);
        if (rows.isEmpty() || !rows.getFirst().group().version().equals(version)) throw new ReportRejected("reward-group-stale", 409);
        return rows.getFirst();
    }

    private static Selection selection(ResultSet row, boolean showName) throws SQLException {
        var due = ids(row, "due_ids");
        var returned = ids(row, "review_ids");
        var phone = row.getString("phone");
        var blocker = row.getString("blocker");
        if (blocker == null && due.length > 0 && ArakaProperties.wallet(phone) == null) blocker = "phone";
        var amounts = row.getArray("amounts");
        var group = new Group(row.getObject("report_id", UUID.class), showName ? row.getString("name") : null,
                phone, row.getLong("validated"), due.length, row.getLong("amount"),
                amounts == null ? List.of() : List.of((Integer[]) amounts.getArray()), row.getLong("pending"),
                row.getLong("reserved"), returned.length - row.getLong("duplicates"), row.getLong("duplicates"), row.getLong("tested"), blocker, row.getString("version"));
        return new Selection(group, row.getString("declarant_id"), due, returned);
    }

    private static UUID[] ids(ResultSet row, String key) throws SQLException {
        var array = row.getArray(key);
        return array == null ? new UUID[0] : (UUID[]) array.getArray();
    }

    @PreAuthorize("hasAnyAuthority('reward.read','payment.execute')")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReadAdministrationReports.Page<Report> reports(UUID report, int requested) {
        var scope = jdbc.queryForList("""
                select nullif(btrim(r.reporter_user_id),'') from app.report r join app.prime p on r.id=p.report_id
                where r.id=? and p.status<>'withdrawn' and r.validation_state='validated'
                """, String.class, report);
        if (scope.isEmpty()) throw new ReportRejected("prime-absent", 404);
        var filter = (scope.getFirst() == null ? "r.id=?" : "btrim(r.reporter_user_id)=?") + UNPAID;
        Object key = scope.getFirst() == null ? report : scope.getFirst();
        var total = jdbc.queryForObject("select count(*) from app.report r where " + filter, Long.class, key);
        var page = (int) Math.max(0, Math.min(requested, (total-1)/SIZE));
        var rows = jdbc.query(INVOICES + """
                    and p.declarant_id=(select declarant_id from app.prime where report_id=?)
                ), details as (
                select r.id, r.reference_code, r.reported_on, r.reported_at, r.validation_state, i.amount, i.state,
                    i.recorded_at, i.id as reward_id,
                    case when i.state='returned' then (select reason from app.prime_review v
                        where v.prime_id=i.id and v.result='returned' order by recorded_at desc limit 1) else a.payment_review_reason end as reason
                from app.report r left join invoices i on i.report_id=r.id left join app.report_assessment a on a.report_id=r.id where
                """ + filter + ") select * from details order by (state='due') desc nulls last, recorded_at, reward_id, reported_at desc, id limit ? offset ?",
                (r, n) -> new Report(r.getObject("id", UUID.class), r.getString("reference_code"),
                        r.getObject("reported_on", LocalDate.class), r.getString("validation_state"),
                        r.getObject("amount", Integer.class), r.getString("state"), r.getString("reason")),
                environment(), environment(), report, key, SIZE, (long) page*SIZE);
        return new ReadAdministrationReports.Page<>(rows, page, SIZE, total);
    }
}
