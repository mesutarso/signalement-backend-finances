-- Keep original evidence out of routine dossier queries, OCR and browser responses.
create table app.report_photo_original (
    photo_id uuid primary key references app.report_photo(id) on delete cascade,
    content bytea not null
);

alter table app.report add column photo_recovery_issue varchar(24);
