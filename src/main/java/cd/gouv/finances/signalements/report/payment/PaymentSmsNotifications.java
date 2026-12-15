package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.sms.SmsResult;
import cd.gouv.finances.signalements.sms.UnikronProperties;
import cd.gouv.finances.signalements.sms.UnikronSmsGateway;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PaymentSmsNotifications {
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("dd/MM");
    private static final DateTimeFormatter FULL_DATE = DateTimeFormatter.ofPattern("dd/MM/yy");
    private static final String SUMMARIES = """
            with eligible as (
                select p.declarant_id, l.phone, s.reference_code, l.amount, r.id as report_id, r.reported_on,
                       exists(select 1 from app.payment_attempt a where a.line_id=l.id and a.result='paid') as paid
                from app.payment_statement_line l join app.payment_statement s on s.id=l.statement_id
                join app.prime p on p.id=l.prime_id
                join app.payout_number n on n.declarant_id=p.declarant_id and n.state='ready' and n.phone=l.phone
                left join app.report r on r.id=p.report_id and r.validation_state='validated'
                where l.statement_id=? and not l.released and s.status='authorized'
                  and (p.report_id is null or r.id is not null)
                  and (?::uuid is null or p.declarant_id=(
                      select linked_prime.declarant_id from app.payment_statement_line linked_line
                      join app.prime linked_prime on linked_prime.id=linked_line.prime_id where linked_line.id=?))
            )
            select declarant_id, min(phone), min(reference_code), sum(amount), coalesce(sum(amount) filter (where paid), 0),
                   count(distinct report_id), count(distinct report_id) filter (where paid),
                   min(reported_on), max(reported_on)
            from eligible group by declarant_id having count(distinct phone)=1
            """;
    private final JdbcTemplate jdbc;
    private final ArakaProperties araka;
    private final UnikronProperties sms;
    private final UnikronSmsGateway gateway;

    private record Summary(String declarant, String phone, String reference, long total, long paid,
            long invoices, long paidInvoices, LocalDate firstReport, LocalDate lastReport) { }
    private record Delivery(UUID id, String recipient, String body) { }

    void authorized(UUID statementId) {
        if (araka.sandbox()) return;
        for (var summary : summaries(statementId, null)) {
            if (summary.total() > summary.paid()) enqueue(statementId, summary, false);
        }
    }

    void paid(UUID statementId, UUID lineId) {
        if (araka.sandbox()) return;
        for (var summary : summaries(statementId, lineId)) {
            if (summary.paid() > 0) enqueue(statementId, summary, true);
        }
    }

    private List<Summary> summaries(UUID statementId, UUID lineId) {
        return jdbc.query(SUMMARIES, (row, index) -> new Summary(row.getString(1), row.getString(2), row.getString(3),
                row.getLong(4), row.getLong(5), row.getLong(6), row.getLong(7),
                row.getObject(8, LocalDate.class), row.getObject(9, LocalDate.class)), statementId, lineId, lineId);
    }

    private void enqueue(UUID statementId, Summary summary, boolean paid) {
        var amount = paid ? summary.paid() : 0;
        if (paid) {
            jdbc.update("""
                    update app.payment_sms set status='cancelled', updated_at=current_timestamp
                    where statement_id=? and declarant_id=? and kind='paid' and status='queued' and confirmed_amount<?
                    """, statementId, summary.declarant(), amount);
        }
        jdbc.update("""
                insert into app.payment_sms (id, statement_id, declarant_id, kind, confirmed_amount, recipient, body, available_at)
                values (?, ?, ?, ?, ?, ?, ?, current_timestamp + make_interval(secs => ?))
                on conflict (statement_id, declarant_id, kind, confirmed_amount) do nothing
                """, UUID.randomUUID(), statementId, summary.declarant(), paid ? "paid" : "ready", amount,
                summary.phone(), message(summary, paid), paid && summary.paid() < summary.total() ? 90 : 0);
    }

    private static String message(Summary summary, boolean paid) {
        var ref = " Réf. " + summary.reference() + ".";
        if (!paid) {
            var invoices = summary.invoices() > 0 ? summary.invoices() + " fact. validées. " : "";
            return fit(invoices + (summary.total() - summary.paid()) + " CDF à verser.", ref);
        }
        var period = "";
        if (summary.firstReport() != null) {
            var format = summary.firstReport().getYear() == summary.lastReport().getYear() ? SHORT_DATE : FULL_DATE;
            period = format.format(summary.firstReport()) + "-" + format.format(summary.lastReport()) + ". ";
        }
        var invoices = summary.paidInvoices() > 0 ? summary.paidInvoices() + " fact. payées. " : "";
        var balance = summary.total() - summary.paid();
        var amount = summary.paid() + " CDF versés." + (balance > 0 ? " Reste " + balance + " CDF." : "");
        var body = period + invoices + amount;
        if (body.length() > 100) {
            var count = summary.paidInvoices() > 0 ? summary.paidInvoices() + " fact. " : "";
            body = period + count + summary.paid() + " CDF." + (balance > 0 ? " Reste " + balance + "." : "");
        }
        return fit(body, ref);
    }

    private static String fit(String body, String reference) {
        return body.length() + reference.length() <= 100 ? body + reference : body;
    }

    @Scheduled(fixedDelayString = "${app.payments.araka.sms-delay:10000}")
    public void deliver() {
        if (araka.sandbox() || !araka.configured() || sms.mode() != UnikronProperties.Mode.PRODUCTION || !sms.configured()) return;
        jdbc.update("""
                update app.payment_sms set status='unknown', delivery_code='interrupted', updated_at=current_timestamp
                where status='sending' and updated_at < current_timestamp - interval '2 minutes'
                """);
        jdbc.update("""
                update app.payment_sms m set status='cancelled', delivery_code='recipient-changed', updated_at=current_timestamp
                where status='queued' and not exists(select 1 from app.payout_number n
                    where n.declarant_id=m.declarant_id and n.phone=m.recipient and n.state='ready')
                """);
        for (int index = 0; index < 5; index++) {
            var job = claim();
            if (job == null) return;
            var result = gateway.send(job.recipient(), job.body());
            complete(job, result);
        }
    }

    private Delivery claim() {
        return jdbc.query("""
                with next as (
                    select m.id from app.payment_sms m join app.payment_statement s on s.id=m.statement_id
                    where m.status='queued' and m.available_at<=current_timestamp and s.status='authorized'
                      and not exists(select 1 from app.payment_sms in_flight where in_flight.statement_id=m.statement_id
                          and in_flight.declarant_id=m.declarant_id and in_flight.status='sending')
                    order by case when m.kind='ready' then 0 else 1 end, m.available_at, m.id
                    limit 1 for update of m skip locked
                )
                update app.payment_sms m set status='sending', updated_at=current_timestamp
                from next where m.id=next.id returning m.id, m.recipient, m.body
                """, (row, index) -> new Delivery(row.getObject(1, UUID.class), row.getString(2), row.getString(3)))
                .stream().findFirst().orElse(null);
    }

    private void complete(Delivery job, SmsResult result) {
        var retry = List.of("busy", "circuit-open", "not-configured", "rate-limited").contains(result.code());
        jdbc.update("""
                update app.payment_sms set status=?, delivery_code=?, updated_at=current_timestamp,
                    available_at=current_timestamp + interval '1 minute'
                where id=? and status='sending'
                """, retry ? "queued" : result.storedStatus(), result.code(), job.id());
    }
}
