-- Existing messages keep their body and status. New receipts identify the
-- individual payment even when one statement has several equal transfers.
alter table app.payment_sms
    alter column body type varchar(160),
    add column transfer_id uuid references app.payment_transfer(id);
create unique index payment_sms_transfer_idx on app.payment_sms (transfer_id) where transfer_id is not null;
