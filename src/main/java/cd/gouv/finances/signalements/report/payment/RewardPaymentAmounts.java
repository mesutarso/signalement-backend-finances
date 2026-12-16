package cd.gouv.finances.signalements.report.payment;

public final class RewardPaymentAmounts {
    private RewardPaymentAmounts() { }

    public static final String PER_REWARD = """
            select reward.id as reward_id, coalesce(paid.amount, 0) as paid,
                case when report.validation_state = 'validated' and reward.status <> 'withdrawn'
                    and not exists (select 1 from app.claimed_invoice_match m where m.report_id=reward.report_id)
                    then greatest(reward.amount - coalesce(paid.amount, 0), 0)
                    else 0 end as outstanding
            from app.prime reward
            join app.report report on report.id = reward.report_id
            left join (
                select line.prime_id, sum(line.amount) as amount
                from app.payment_attempt attempt
                join app.payment_statement_line line on line.id = attempt.line_id
                where attempt.result = 'paid' and attempt.reference_code not like 'SIM-%'
                group by line.prime_id
            ) paid on paid.prime_id = reward.id
            """;
}
