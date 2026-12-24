package cd.gouv.finances.signalements.report.validation;

import cd.gouv.finances.signalements.access.Role;
import cd.gouv.finances.signalements.access.security.AccountUserDetails;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class ReviewQueue {
    private final JdbcTemplate jdbc;
    private final BeneficiaryRegistry beneficiaries;

    public record Session(UUID reportId, UUID id, String agent, boolean mine, int elapsed, int remaining) {}
    public record CurrentReview(UUID reportId, String reference, Instant startedAt) {}
    public record Activity(UUID agentId, String agent, long active, long validated, long rejected, long released,
                           long expired, long forced, long analysis, Integer averageSeconds, CurrentReview latestActive) {}

    public List<Session> sessions(List<UUID> ids, UUID actor) {
        if (ids.isEmpty()) return List.of();
        if (ids.size() > 100) throw new ReportRejected("page", 400);
        var marks = String.join(",", Collections.nCopies(ids.size(), "?"));
        return jdbc.query("""
                select s.report_id, s.id, u.username, s.actor_id,
                       floor(extract(epoch from statement_timestamp() - s.started_at)) as elapsed,
                       ceil(extract(epoch from s.expires_at - statement_timestamp())) as remaining
                  from app.review_session s join app.user_account u on u.id = s.actor_id
                 where s.ended_at is null and s.expires_at > statement_timestamp()
                   and s.report_id in (%s)
                """.formatted(marks), (row, i) -> new Session(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                row.getString(3), actor.equals(row.getObject(4, UUID.class)), row.getInt(5), row.getInt(6)), ids.toArray());
    }

    @Transactional
    public Session start(UUID requested, boolean returned, UUID actor) {
        // Same lock order as decisions, reanalysis and payment returns. A second
        // "next" request sees the first reservation before choosing its own row.
        beneficiaries.lock();
        jdbc.update("""
                update app.review_session set ended_at = expires_at, outcome = 'expired'
                where ended_at is null and expires_at <= statement_timestamp()
                """);
        var selection = requested == null
                ? "and not exists (select 1 from app.review_session s where s.report_id=r.id and s.ended_at is null)"
                : "and r.id = ?";
        var returns = returned ? """
                join lateral (
                    select e.recorded_at from app.assessment_event e where e.report_id = r.id
                      and e.origin = 'correction' and e.decision = 'doubt' and e.reason = a.payment_review_reason
                    order by e.revision desc limit 1
                ) event on true
                """ : "";
        var candidates = jdbc.queryForList("""
                select r.id from app.report r join app.report_assessment a on a.report_id = r.id
                %s
                where r.validation_state = 'doubt' and a.job_state = 'done'
                  and not exists (select 1 from app.paid_reward p where p.report_id = r.id)
                  %s
                order by %s, r.id limit 1 for update of r
                """.formatted(returns, selection, returned ? "event.recorded_at" : "r.reported_at"),
                UUID.class, requested == null ? new Object[0] : new Object[]{requested});
        if (candidates.isEmpty()) throw new ReportRejected(requested == null ? "queue-empty" : "queue-unavailable", 409);
        var id = candidates.getFirst();
        jdbc.update("""
                insert into app.review_session(report_id, actor_id) values (?, ?)
                on conflict (report_id) where ended_at is null do nothing
                """, id, actor);
        var session = sessions(List.of(id), actor).stream().findFirst()
                .orElseThrow(() -> new ReportRejected("queue-unavailable", 409));
        if (!session.mine()) throw new ReportRejected("queue-busy", 409);
        return session;
    }

    public void renew(UUID id, UUID actor) {
        var changed = jdbc.update("""
                update app.review_session set expires_at = statement_timestamp() + interval '5 minutes'
                where id = ? and actor_id = ? and ended_at is null and expires_at > statement_timestamp()
                """, id, actor);
        if (changed != 1) throw new ReportRejected("queue-expired", 409);
    }

    public void release(UUID id, AccountUserDetails account) {
        var actor = account.getAccountId();
        var changed = jdbc.update("""
                update app.review_session set ended_at = statement_timestamp(), released_by = ?,
                    outcome = case when actor_id = ? then 'released' else 'forced' end
                where id = ? and (actor_id = ? or ?) and ended_at is null and expires_at > statement_timestamp()
                """, actor, actor, id, actor, account.getRole() == Role.ADMINISTRATOR);
        if (changed != 1) throw new ReportRejected("queue-expired", 409);
    }

    // Lock through commit so a concurrent release cannot overlap a decision.
    public static void requireOwner(JdbcTemplate jdbc, UUID reportId, UUID actor) {
        if (jdbc.queryForList("""
                select id from app.review_session where report_id = ? and actor_id = ?
                    and ended_at is null and expires_at > clock_timestamp() for update
                """, UUID.class, reportId, actor).isEmpty()) throw new ReportRejected("queue-expired", 409);
    }

    public static void requireOtherAvailable(JdbcTemplate jdbc, UUID relatedId, UUID actor) {
        if (!jdbc.queryForList("""
                select id from app.review_session where report_id = ? and actor_id <> ?
                    and ended_at is null and expires_at > clock_timestamp() for update
                """, UUID.class, relatedId, actor).isEmpty()) throw new ReportRejected("queue-related", 409);
    }

    public static void requireOwnerIfPending(JdbcTemplate jdbc, UUID id, UUID actor) {
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from app.report where id = ? and validation_state = 'doubt')",
                Boolean.class, id))) requireOwner(jdbc, id, actor);
    }

    public void checkDuplicate(UUID id, UUID relatedId, UUID actor) {
        requireOwnerIfPending(jdbc, id, actor);
        requireOtherAvailable(jdbc, relatedId, actor);
    }

    @PreAuthorize("hasAuthority('report.monitor') or (hasAuthority('report.review') and #actor != null and #actor == principal.accountId)")
    public List<Activity> activity(ReviewPeriod period, UUID actor) {
        var accounts = actor == null
                ? "(u.role = 'AGENT' and u.enabled and u.deleted_at is null) or s.id is not null"
                : "u.id = ?";
        return jdbc.query(period.sessions() + """
                , totals as (
                    select u.id, u.username,
                        count(*) filter (where result = 'active') as active,
                        count(*) filter (where result = 'validated') as validated,
                        count(*) filter (where result = 'rejected') as rejected,
                        count(*) filter (where result = 'released') as released,
                        count(*) filter (where result = 'expired') as expired,
                        count(*) filter (where result = 'forced') as forced,
                        count(*) filter (where result = 'analysis') as analysis,
                        round(avg(extract(epoch from ended_at - started_at))
                            filter (where result in ('validated', 'rejected')))::integer as average_seconds,
                        (array_agg(s.report_id order by s.started_at desc, s.id)
                            filter (where result = 'active'))[1] as current_id,
                        max(s.started_at) filter (where result = 'active') as current_start
                    from app.user_account u left join reviews s on s.actor_id = u.id
                    where %s
                    group by u.id, u.username
                )
                select t.*, r.reference_code from totals t left join app.report r on r.id = t.current_id
                order by t.active desc, t.username
                """.formatted(accounts), (row, i) -> {
            var current = row.getObject("current_id", UUID.class);
            return new Activity(row.getObject("id", UUID.class), row.getString("username"),
                    row.getLong("active"), row.getLong("validated"), row.getLong("rejected"), row.getLong("released"),
                    row.getLong("expired"), row.getLong("forced"), row.getLong("analysis"), row.getObject("average_seconds", Integer.class),
                    current == null ? null : new CurrentReview(current, row.getString("reference_code"),
                            row.getTimestamp("current_start").toInstant()));
        }, actor == null ? new Object[0] : new Object[]{actor});
    }
}
