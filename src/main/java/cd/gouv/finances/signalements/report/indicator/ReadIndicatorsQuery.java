package cd.gouv.finances.signalements.report.indicator;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.dto.IndicatorResponse;
import java.util.List;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ReadIndicatorsQuery {

    private static final ZoneId KINSHASA = ZoneId.of("Africa/Kinshasa");
    private static final Set<String> FINDINGS = Set.of(
            "fake-invoice", "missing-transmission", "understated", "non-normalized", "refusal", "unknown-seller", "nonconform", "vat-unregistered",
            "fake-normalization", "vat-without-normalization", "registered-non-normalized");

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ReadIndicatorsQuery(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @PreAuthorize("hasAuthority('indicator.read')")
    @Transactional(readOnly = true)
    public IndicatorResponse execute(LocalDate from, LocalDate to, String finding) {
        if ((from == null) != (to == null) || (from != null && to.isBefore(from))) {
            throw new ReportRejected("indicator-period", 400);
        }
        var keptFinding = finding == null || finding.isBlank() ? null : finding.trim();
        if (keptFinding != null && !FINDINGS.contains(keptFinding)) {
            throw new ReportRejected("indicator-finding", 400);
        }
        var rows = periods(from, to, keptFinding, false);
        return new IndicatorResponse(from, to, keptFinding, rows.get(0), rows.get(1), rows.get(2), clock.instant());
    }

    public record Activity(LocalDate from, LocalDate to, long received, long treated, long findings,
                           long transmissions, long responses, long paidAmount) {
        static Activity of(IndicatorResponse.Figures figures) {
            return new Activity(figures.from(), figures.to(), figures.received(), figures.treated(),
                    figures.findings(), figures.transmissions(), figures.responses(), figures.paidAmount());
        }
    }

    public record DashboardActivity(Activity week, Activity month) { }

    @PreAuthorize("hasAuthority('indicator.read')")
    @Transactional(readOnly = true)
    public DashboardActivity activity() {
        var rows = periods(null, null, null, true);
        return new DashboardActivity(Activity.of(rows.get(0)), Activity.of(rows.get(1)));
    }

    // Decide which qualification is current before applying any date or finding filter.
    private List<IndicatorResponse.Figures> periods(LocalDate from, LocalDate to, String finding, boolean compact) {
        var today = LocalDate.now(clock.withZone(KINSHASA));
        var monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        var additional = compact ? "" : """
                , (select count(*) from app.prime where report_id is not null
                    and recorded_at >= p.start_at and recorded_at < p.end_at) as rewards
                , (select count(*) from app.payment_attempt where result = 'paid' and reference_code not like 'SIM-%'
                    and recorded_at >= p.start_at and recorded_at < p.end_at) as payments
                , (select count(*) from app.campaign_draw where drawn_at >= p.start_at and drawn_at < p.end_at) as draws
                , (select count(*) from app.abuse_note where recorded_at >= p.start_at and recorded_at < p.end_at) as alerts
                """;
        return jdbc.query("""
                with dates(ordinal, first_day, last_day) as (
                    values (0, ?::date, ?::date), (1, ?::date, ?::date), (2, ?::date, ?::date)
                ), periods as (
                    select *, coalesce(first_day::timestamp at time zone 'Africa/Kinshasa', '-infinity') as start_at,
                              coalesce((last_day + 1)::timestamp at time zone 'Africa/Kinshasa', 'infinity') as end_at
                    from dates where ordinal >= ?
                ), latest as materialized (
                    select distinct on (report_id) decision, finding, recorded_at
                    from app.qualification order by report_id, recorded_at desc, id desc
                )
                select p.first_day, p.last_day,
                    (select count(*) from app.report where reported_on between
                        coalesce(p.first_day, '-infinity') and coalesce(p.last_day, 'infinity')) as received,
                    q.treated, q.findings,
                    (select count(*) from app.letter_dispatch where sent_on between
                        coalesce(p.first_day, '-infinity') and coalesce(p.last_day, 'infinity')) as transmissions,
                    (select count(*) from app.letter_response where received_on between
                        coalesce(p.first_day, '-infinity') and coalesce(p.last_day, 'infinity')) as responses,
                    (select coalesce(sum(line.amount), 0)
                     from app.payment_attempt attempt
                     join app.payment_statement_line line on line.id = attempt.line_id
                     join app.prime reward on reward.id = line.prime_id and reward.report_id is not null
                     where attempt.result = 'paid' and attempt.reference_code not like 'SIM-%'
                       and attempt.recorded_at >= p.start_at and attempt.recorded_at < p.end_at) as paid
                """ + additional + """
                from periods p cross join lateral (
                    select count(*) filter (where decision in ('confirm', 'reject')) as treated,
                           count(*) filter (where decision = 'confirm' and (?::text is null or finding = ?)) as findings
                    from latest where recorded_at >= p.start_at and recorded_at < p.end_at
                ) q order by p.ordinal
                """, (row, n) -> new IndicatorResponse.Figures(
                row.getObject("first_day", LocalDate.class), row.getObject("last_day", LocalDate.class),
                row.getLong("received"), row.getLong("treated"), row.getLong("findings"), row.getLong("transmissions"),
                row.getLong("responses"), compact ? 0 : row.getLong("rewards"), row.getLong("paid"),
                compact ? 0 : row.getLong("payments"), compact ? 0 : row.getLong("draws"), compact ? 0 : row.getLong("alerts")),
                from, to, monday, monday.plusDays(6), today.withDayOfMonth(1), today.with(TemporalAdjusters.lastDayOfMonth()),
                compact ? 1 : 0, finding, finding);
    }
}
