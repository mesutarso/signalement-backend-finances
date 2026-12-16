-- Direct payments use one statement per transfer. The statement lines are the
-- immutable breakdown of the amount, including after a failed attempt.
alter table app.payment_statement add column direct boolean not null default false;
alter table app.payment_statement drop constraint payment_statement_workflow_check;
alter table app.payment_statement add constraint payment_statement_workflow_check check (
    (direct and not exceptional and status = 'authorized' and controlled_by is null and controlled_at is null
        and visaed_by is null and visaed_at is null and authorized_by is null and authorized_at is null
        and due_on is null and reason is null)
    or (not direct and (
        (exceptional and status = 'authorized' and controlled_by is null and controlled_at is null
            and visaed_by is null and visaed_at is null and authorized_by = prepared_by
            and authorized_by is not null and authorized_at is not null and due_on is not null
            and reason is not null and btrim(reason) <> '')
        or (not exceptional and (
            (status = 'draft' and controlled_at is null and visaed_at is null and authorized_at is null and due_on is null and reason is null)
            or (status = 'controlled' and controlled_at is not null and controlled_by is not null and visaed_at is null and authorized_at is null and due_on is null and reason is null)
            or (status = 'visaed' and controlled_at is not null and visaed_at is not null and visaed_by is not null and authorized_at is null and due_on is null and reason is null)
            or (status = 'authorized' and controlled_at is not null and visaed_at is not null and authorized_at is not null and authorized_by is not null and due_on is not null and reason is null)
            or (status in ('returned', 'refused') and reason is not null and due_on is null)
        ))
    ))
);

-- Per-invoice reads and holds see the same transfer on each line. The journal,
-- provider reconciliation and budgets still count exactly one transfer.
create view app.payment_line_transfer as
    select id, line_id, environment, reference, state, started_at from app.payment_transfer
    union all
    select t.id, sibling.id, t.environment, t.reference, t.state, t.started_at
    from app.payment_transfer t
    join app.payment_statement_line anchor on anchor.id = t.line_id
    join app.payment_statement s on s.id = anchor.statement_id and s.direct
    join app.payment_statement_line sibling on sibling.statement_id = s.id and sibling.id <> anchor.id;

create index prime_declarant_report_idx on app.prime(declarant_id, report_id) where report_id is not null;

-- An OCR replay must not silently validate an invoice returned by the payer.
alter table app.report_assessment add column payment_review_reason varchar(500);

-- Supplement the immutable invoice_key with comparisons against earlier records,
-- including records created before this migration. Keep leading zeroes in numbers.
create function app.invoice_token(value text) returns text
    language sql immutable strict parallel safe as $$
    select nullif(regexp_replace(lower(value), '[[:space:]-]+', '', 'g'), '')
$$;
create index assessment_invoice_match_idx on app.report_assessment
    (app.invoice_token(seller_tax_id), app.invoice_token(document_number), document_date)
    where document_date is not null;
create index assessment_selected_photo_idx on app.report_assessment(photo_id) where photo_id is not null;

create view app.claimed_invoice_match as
    select a.report_id, p.id as other_prime
    from app.report_assessment a
    join app.report_assessment other on other.document_date=a.document_date
        and app.invoice_token(other.seller_tax_id)=app.invoice_token(a.seller_tax_id)
        and app.invoice_token(other.document_number)=app.invoice_token(a.document_number)
        and other.report_id<>a.report_id
    join app.prime p on p.report_id=other.report_id and p.status<>'withdrawn'
    where a.document_date is not null and other.document_date is not null
        and app.invoice_token(a.seller_tax_id) not in ('na','n/a','inconnu','null','none','nonlu')
        and app.invoice_token(a.document_number) not in ('na','n/a','inconnu','null','none','nonlu')
    union all
    select a.report_id, p.id as other_prime
    from app.report_assessment a
    join app.report_photo photo on photo.id=a.photo_id
    join app.report_photo copy on copy.fingerprint=photo.fingerprint and copy.report_id<>a.report_id
    join app.report_assessment other on other.report_id=copy.report_id and other.photo_id=copy.id
    join app.prime p on p.report_id=other.report_id and p.status<>'withdrawn'
    where photo.fingerprint is not null and photo.fingerprint<>'';

-- A production receipt settles every invoice included in the confirmed order.
-- Sandbox trials and historical simulations never settle a real invoice.
create view app.paid_reward as
    select p.report_id
    from app.payment_attempt a
    join app.payment_statement_line l on l.id=a.line_id
    join app.prime p on p.id=l.prime_id
    where a.result='paid' and a.reference_code not like 'SIM-%' and p.report_id is not null
    union
    select p.report_id
    from app.payment_line_transfer t
    join app.payment_statement_line l on l.id=t.line_id
    join app.prime p on p.id=l.prime_id
    where t.environment='production' and t.state='paid' and p.report_id is not null;
