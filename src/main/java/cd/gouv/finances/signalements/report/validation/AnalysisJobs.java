package cd.gouv.finances.signalements.report.validation;

import cd.gouv.finances.signalements.report.ReportRejected;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class AnalysisJobs {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry beneficiaries;
    private final FixedRewards rewards;
    public record Job(UUID reportId, long generation, UUID leaseId) { }

    public void lock() { beneficiaries.lock(); }

    @Transactional
    public void prioritizeOnOpen(UUID reportId) {
        beneficiaries.lock();
        jdbc.update("""
                insert into app.report_assessment (report_id)
                select id from app.report where id = ? and validation_state = 'queued'
                on conflict (report_id) do nothing
                """, reportId);
        jdbc.update("""
                with first_ready as (
                    select report_id, available_at from app.report_assessment
                    where job_state = 'queued' and available_at <= current_timestamp
                    order by available_at, report_id limit 1
                )
                update app.report_assessment a
                set available_at = first_ready.available_at - interval '1 microsecond'
                from first_ready
                where a.report_id = ? and a.job_state = 'queued' and a.available_at <= current_timestamp
                  and (a.available_at, a.report_id) > (first_ready.available_at, first_ready.report_id)
                """, reportId);
    }

    @Transactional
    public void replay(UUID reportId, java.time.Instant before) {
        beneficiaries.lock();
        var eligible = jdbc.queryForObject("""
                select exists(select 1 from app.report_assessment a join app.report r on r.id = a.report_id
                  where a.report_id = ? and a.job_state = 'done' and a.updated_at < ? and r.validation_state <> 'legacy'
                  and not exists(select 1 from app.prime pr join app.payment_statement_line l on l.prime_id = pr.id
                    join app.payment_attempt pay on pay.line_id = l.id
                    where pr.report_id = r.id and pay.result = 'paid' and pay.reference_code not like 'SIM-%'))
                """, Boolean.class, reportId, Timestamp.from(before));
        if (Boolean.TRUE.equals(eligible)) enqueue(reportId, false);
    }

    @Transactional
    public int retryFailed() {
        beneficiaries.lock();
        var reports = jdbc.query("""
                select r.id from app.report r join app.report_assessment a on a.report_id = r.id
                where r.validation_state = 'doubt' and a.job_state = 'done'
                  and not exists (select 1 from app.review_session s where s.report_id = r.id
                      and s.ended_at is null and s.expires_at > statement_timestamp())
                  and a.error_code in ('unavailable', 'timeout', 'quota', 'provider-error', 'analysis-error',
                      'unexpected-response', 'not-configured', 'rejected-token', 'missing-key', 'rejected-key')
                  and exists (select 1 from app.report_photo p where p.report_id = r.id)
                  and not exists (
                    select 1 from app.prime p join app.payment_statement_line l on l.prime_id = p.id
                    join app.payment_attempt pay on pay.line_id = l.id where p.report_id = r.id
                      and pay.result = 'paid' and pay.reference_code not like 'SIM-%')
                  and not exists (
                    select 1 from app.prime p join app.payment_statement_line l on l.prime_id = p.id
                    join app.payment_line_transfer t on t.line_id = l.id where p.report_id = r.id
                      and t.environment = 'production' and t.state in ('queued', 'submitting', 'pending', 'unknown', 'paid'))
                order by r.reported_at, r.id
                """, (row, index) -> row.getObject(1, UUID.class));
        reports.forEach(id -> enqueue(id, false));
        return reports.size();
    }

    /** Also used by the importer, in its transaction, so jobs cannot outlive rolled-back photos. */
    @Transactional
    public void enqueue(UUID reportId, boolean photosChanged) {
        beneficiaries.lock();
        cd.gouv.finances.signalements.report.payment.PaymentHold.requireNoPending(jdbc, reportId);
        jdbc.update("""
                insert into app.report_assessment (report_id) select id from app.report
                where id = ? and validation_state <> 'legacy' on conflict do nothing
                """, reportId);
        var changed = jdbc.update("""
                update app.report_assessment set generation = generation + 1, revision = revision + 1,
                  job_state = case when job_state = 'running' and lease_until > current_timestamp then 'running' else 'queued' end,
                  attempts = 0, available_at = current_timestamp, error_code = null, updated_at = current_timestamp,
                  reason = 'Analyse des pièces en attente.',
                  photo_id = case when ? then null else photo_id end,
                  seller_name = case when ? then null else seller_name end,
                  seller_tax_id = case when ? then null else seller_tax_id end,
                  document_number = case when ? then null else document_number end,
                  document_date = case when ? then null else document_date end,
                  vat_status = case when ? then 'unknown' else vat_status end,
                  vat_evidence = case when ? then null else vat_evidence end,
                  vat_source = case when ? then null else vat_source end,
                  checked_by = case when ? then null else checked_by end,
                  checked_at = case when ? then null else checked_at end,
                  normalization = case when ? then 'unknown' else normalization end,
                  normalization_evidence = case when ? then null else normalization_evidence end,
                  purchase_conformity = case when ? then 'unknown' else purchase_conformity end,
                  purchase_evidence = case when ? then null else purchase_evidence end,
                  vat_charged = case when ? then 'unknown' else vat_charged end,
                  vat_charge_evidence = case when ? then null else vat_charge_evidence end,
                  unique_invoice = case when ? then 'unknown' else unique_invoice end,
                  uniqueness_evidence = case when ? then null else uniqueness_evidence end
                where report_id = ?
                """, photosChanged, photosChanged, photosChanged, photosChanged, photosChanged,
                photosChanged, photosChanged, photosChanged, photosChanged, photosChanged, photosChanged, photosChanged,
                photosChanged, photosChanged, photosChanged, photosChanged, photosChanged, photosChanged, reportId);
        if (changed > 0) {
            jdbc.update("update app.report set validation_state = 'queued', screening_reason = null where id = ?", reportId);
            jdbc.update("""
                    insert into app.qualification (id, report_id, decision, finding, proof, justification, missing_elements, actor_id, recorded_at)
                    select ?, ?, 'wait', 'verification', 'pending', 'Nouvelle analyse des pièces.', 'Nouvelle analyse des pièces.', ?, current_timestamp
                    where (select decision from app.qualification where report_id = ? order by recorded_at desc, id desc limit 1) = 'confirm'
                    """, UUID.randomUUID(), reportId, ValidationRules.AUTOMATION, reportId);
            rewards.reconcile(reportId, "doubt", ValidationRules.AUTOMATION);
        }
    }

    @Transactional
    public Optional<Job> claim() {
        beneficiaries.lock();
        var rows = jdbc.query("""
                select report_id, generation from app.report_assessment
                where (job_state = 'queued' and available_at <= current_timestamp)
                   or (job_state = 'running' and lease_until < current_timestamp)
                order by available_at, report_id for update skip locked limit 1
                """, (r, n) -> new Job(r.getObject(1, UUID.class), r.getLong(2), UUID.randomUUID()));
        if (rows.isEmpty()) return Optional.empty();
        var job = rows.getFirst();
        jdbc.update("""
                update app.report_assessment set job_state = 'running', attempts = attempts + 1,
                    lease_until = current_timestamp + interval '10 minutes', lease_id = ? where report_id = ?
                """, job.leaseId(), job.reportId());
        jdbc.update("update app.report set validation_state = 'analyzing' where id = ?", job.reportId());
        return Optional.of(job);
    }

    public boolean renew(Job job) {
        return jdbc.update("""
                update app.report_assessment set lease_until = current_timestamp + interval '10 minutes'
                where report_id = ? and generation = ? and lease_id = ? and job_state = 'running'
                """, job.reportId(), job.generation(), job.leaseId()) == 1;
    }

    @Transactional
    public void failed(Job job, String code) {
        beneficiaries.lock();
        var rows = jdbc.query("select generation, attempts from app.report_assessment where report_id = ? and lease_id = ? for update",
                (r, n) -> new long[] {r.getLong(1), r.getLong(2)}, job.reportId(), job.leaseId());
        if (rows.isEmpty()) return;
        var current = rows.getFirst();
        var stale = current[0] != job.generation();
        var retry = stale || current[1] < 3;
        jdbc.update("""
                update app.report_assessment set job_state = ?, lease_until = null, error_code = ?,
                  available_at = ?, reason = ?, revision = revision + 1, updated_at = current_timestamp where report_id = ?
                """, retry ? "queued" : "done", code, Timestamp.from(clock.instant().plusSeconds(stale ? 0 : 60)),
                retry ? "L’analyse des pièces sera reprise." : "La lecture des pièces doit être vérifiée par un agent.", job.reportId());
        jdbc.update("update app.report set validation_state = ? where id = ?", retry ? "queued" : "doubt", job.reportId());
    }
}
