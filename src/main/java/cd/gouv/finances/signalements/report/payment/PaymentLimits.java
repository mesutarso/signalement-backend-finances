package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.report.ReportRejected;
import java.math.BigDecimal;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** All reservations use the transaction lock shared with BeneficiaryRegistry. */
@Component
@RequiredArgsConstructor
public class PaymentLimits {
    private final JdbcTemplate jdbc;
    private final BeneficiaryRegistry beneficiaries;

    public record Budget(long daily, long batch, long revision, BigDecimal committed, BigDecimal remaining) { }

    @Transactional
    public Budget configure(long daily, long batch, long revision, UUID actor) {
        if (batch < 1 || daily < batch || daily > 9007199254740991L) {
            throw new ReportRejected("payment-limits-invalid", 400);
        }
        beneficiaries.lock();
        var before = budget();
        if (revision != before.revision()) throw new ReportRejected("payment-limits-stale", 409);
        if (daily == before.daily() && batch == before.batch()) return before;
        jdbc.update("update app.payment_limits set daily=?, batch=?, revision=revision+1 where currency='CDF'", daily, batch);
        var details = "Jour " + before.daily() + " → " + daily + " CDF, lot " + before.batch() + " → " + batch + " CDF";
        jdbc.update("""
                insert into app.audit_entry(id, actor_id, action, object_type, object_id, result, recorded_at, details)
                values (?,?,'payment-limits','payment','CDF','allowed',clock_timestamp(),?)
                """, UUID.randomUUID(), actor, details);
        return budget();
    }

    public Budget budget() {
        var config = jdbc.queryForMap("select daily, batch, revision from app.payment_limits where currency='CDF'");
        var daily = (long) config.get("daily");
        var batch = (long) config.get("batch");
        // Queued orders carry over at midnight. On dispatch they move to the actual sending day.
        var used = jdbc.queryForObject("""
                select coalesce((select sum(t.amount) from app.payment_transfer t
                    where t.environment='production' and t.state <> 'failed'
                      and (t.state='queued' or coalesce(t.dispatched_at, t.started_at) >=
                        date_trunc('day', statement_timestamp(), 'Africa/Kinshasa'))),0)
                    + coalesce((select sum(l.amount) from app.exception_payment_item i
                        join app.exception_payment_batch b on b.id=i.batch_id
                        join app.payment_statement_line l on l.id=i.line_id
                        where b.environment='production' and i.state='queued'),0)
                """, BigDecimal.class);
        return new Budget(daily, batch, (long) config.get("revision"), used, BigDecimal.valueOf(daily).subtract(used).max(BigDecimal.ZERO));
    }

    public void checkReservedSelection(BigDecimal amount) {
        // Rows in this selection are visible only inside the reservation transaction.
        var available = budget();
        if (amount.compareTo(BigDecimal.valueOf(available.batch())) > 0) throw new ReportRejected("payment-batch-limit", 409);
        if (available.committed().compareTo(BigDecimal.valueOf(available.daily())) > 0) throw new ReportRejected("payment-daily-limit", 409);
    }

    public void reserve(BigDecimal amount) {
        var available = budget();
        if (amount.compareTo(BigDecimal.valueOf(available.batch())) > 0) throw new ReportRejected("payment-batch-limit", 409);
        if (available.remaining().compareTo(amount) < 0) throw new ReportRejected("payment-daily-limit", 409);
    }
}
