package cd.gouv.finances.signalements.report.validation;

/** Calendar periods shared by the counters and the paginated review history. */
public enum ReviewPeriod {
    TODAY("day"), WEEK("week"), MONTH("month"), ALL(null);

    private final String unit;

    ReviewPeriod(String unit) {
        this.unit = unit;
    }

    public String sessions() {
        // Attribute completed work to its end date. Until the next queue claim
        // persists an expiry, expires_at is also the effective end of that session.
        var since = this == ALL ? "" : """
                where coalesce(s.ended_at, s.expires_at) >= date_trunc('%s', statement_timestamp(), 'Africa/Kinshasa')
                """.formatted(unit);
        return """
                with reviews as (
                    select s.*,
                        coalesce(s.ended_at, case when s.expires_at <= statement_timestamp() then s.expires_at end) as finished,
                        coalesce(s.outcome, case when s.expires_at <= statement_timestamp() then 'expired' else 'active' end) as result
                    from app.review_session s
                    %s
                )
                """.formatted(since);
    }
}
