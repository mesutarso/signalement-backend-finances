create table app.review_session (
    id uuid primary key default gen_random_uuid(),
    report_id uuid not null references app.report(id),
    actor_id uuid not null references app.user_account(id),
    started_at timestamptz not null default statement_timestamp(),
    expires_at timestamptz not null default statement_timestamp() + interval '5 minutes',
    ended_at timestamptz,
    outcome text check (outcome in ('validated', 'rejected', 'released', 'forced', 'expired', 'analysis')),
    released_by uuid references app.user_account(id),
    check ((ended_at is null) = (outcome is null))
);

create unique index review_session_one_active on app.review_session(report_id) where ended_at is null;
create index review_session_actor on app.review_session(actor_id, started_at desc);
create index review_session_open_expiry on app.review_session(expires_at) where ended_at is null;
create index review_queue_oldest on app.report(reported_at, id) where validation_state = 'doubt';

-- A new analysis or a decision closes the session in the same transaction,
-- including changes initiated by automatic processing outside the web interface.
create function app.finish_review_session() returns trigger language plpgsql as $$
begin
    update app.review_session
       set ended_at = least(expires_at, statement_timestamp()),
           outcome = case when expires_at <= statement_timestamp() then 'expired'
                          when new.validation_state in ('validated','rejected') then new.validation_state
                          else 'analysis' end
     where report_id = new.id and ended_at is null;
    return new;
end;
$$;

create trigger finish_review_session after update of validation_state on app.report
for each row when (old.validation_state = 'doubt' and new.validation_state <> 'doubt')
execute function app.finish_review_session();
