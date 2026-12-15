alter table app.payment_transfer drop constraint payment_transfer_state_check;
alter table app.payment_transfer add constraint payment_transfer_state_check
    check (state in ('queued', 'submitting', 'pending', 'paid', 'failed', 'unknown'));

alter table app.payment_transfer add column proof_confirmed_at timestamptz;
alter table app.payment_transfer add constraint payment_transfer_proof_check
    check (proof_confirmed_at is null or (state = 'paid' and transaction_id is not null));

drop index app.payment_transfer_active_line_idx;
create unique index payment_transfer_active_line_idx on app.payment_transfer (line_id, environment)
    where line_id is not null and state <> 'failed';
create index payment_transfer_queue_idx on app.payment_transfer (environment, next_check_at, started_at, id)
    where state = 'queued';
create unique index payment_transfer_verified_transaction_idx on app.payment_transfer (environment, transaction_id)
    where proof_confirmed_at is not null;
create index payment_transfer_paid_transaction_idx on app.payment_transfer (environment, transaction_id)
    where state = 'paid' and transaction_id is not null;
