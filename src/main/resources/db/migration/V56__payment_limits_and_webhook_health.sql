alter table app.payment_transfer add column dispatched_at timestamptz;
create table app.webhook_health (
    name varchar(24) primary key,
    checked_at timestamptz,
    last_success timestamptz,
    failures integer not null default 0,
    interrupted_at timestamptz,
    check_code varchar(32)
);
insert into app.webhook_health (name) values ('araka');

create table app.payment_limits (
    currency text primary key check (currency='CDF'),
    daily bigint not null check (daily between 1 and 9007199254740991),
    batch bigint not null check (batch between 1 and daily),
    revision bigint not null default 0
);
insert into app.payment_limits(currency,daily,batch) values ('CDF',5000000,5000000);
