alter table app.payment_transfer add column last_checked_at timestamptz;
alter table app.payment_transfer add column provider_reason varchar(200);

create table app.araka_notification (
    id uuid primary key,
    transfer_id uuid not null references app.payment_transfer(id),
    environment varchar(16) not null,
    nonce varchar(32) not null,
    system_reference varchar(180) not null,
    payload jsonb not null,
    received_at timestamptz not null default current_timestamp,
    processed_at timestamptz,
    unique (environment, nonce),
    unique (environment, system_reference)
);

create index araka_notification_due_idx on app.araka_notification (environment, received_at) where processed_at is null;

create table app.payment_sms (
    id uuid primary key,
    statement_id uuid not null references app.payment_statement(id),
    declarant_id text not null,
    kind varchar(10) not null check (kind in ('ready', 'paid')),
    confirmed_amount bigint not null check (confirmed_amount >= 0),
    recipient varchar(40) not null,
    body varchar(100) not null,
    status varchar(12) not null default 'queued' check (status in ('queued', 'sending', 'accepted', 'failed', 'unknown', 'cancelled')),
    available_at timestamptz not null default current_timestamp,
    updated_at timestamptz not null default current_timestamp,
    delivery_code varchar(64),
    unique (statement_id, declarant_id, kind, confirmed_amount)
);

create index payment_sms_due_idx on app.payment_sms (available_at) where status = 'queued';
