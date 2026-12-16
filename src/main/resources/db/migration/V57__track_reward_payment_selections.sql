create table app.reward_payment_selection (
    id uuid primary key,
    actor_id uuid not null,
    fingerprint varchar(64) not null,
    created_at timestamptz not null default current_timestamp
);

alter table app.payment_transfer add column reward_selection_id uuid references app.reward_payment_selection (id);
create index payment_transfer_reward_selection_idx on app.payment_transfer (reward_selection_id)
    where reward_selection_id is not null;
