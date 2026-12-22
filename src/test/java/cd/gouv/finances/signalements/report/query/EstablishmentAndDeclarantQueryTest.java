package cd.gouv.finances.signalements.report.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cd.gouv.finances.signalements.report.ReportReference;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.declarant.ReadDeclarantSituationQuery;
import cd.gouv.finances.signalements.report.export.ReadOperationalReports;
import cd.gouv.finances.signalements.report.export.ReadOperationalReports.Filters;
import cd.gouv.finances.signalements.report.export.TaxpayerReportPdf;
import cd.gouv.finances.signalements.report.export.WriteTaxpayerReport;
import cd.gouv.finances.signalements.report.rule.ActiveRule;
import cd.gouv.finances.signalements.report.indicator.ReadIndicatorsQuery;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

@EnabledIfEnvironmentVariable(named = "VALIDATION_JDBC_URL", matches = ".+")
class EstablishmentAndDeclarantQueryTest {

    @Test
    void dashboardCountsAllStatesAndLimitsRecentRowsWithoutExposingReporterDetails() throws Exception {
        var jdbc = database();
        var query = new ReadAdministrationReports(jdbc);
        assertThat(query.dashboard().reports()).isEmpty();
        for (int i = 0; i < 8; i++) report(jdbc, "OLD-" + i, "private", "queued");
        report(jdbc, "REJECTED", "private", "rejected");
        report(jdbc, "DOUBT", "private", "doubt");
        var historical = report(jdbc, "OLD-VALIDATED", "private", "legacy");
        var latest = report(jdbc, "LATEST", "private", "validated");
        jdbc.update("update app.report set reported_at = now() + interval '1 day' where id = ?", latest);
        jdbc.update("insert into app.report_assessment (report_id, seller_name) values (?, '  Entreprise  ')", latest);
        jdbc.update("""
                insert into app.qualification (id, report_id, decision, finding, proof, justification, actor_id, recorded_at)
                values (?, ?, 'confirm', 'non-normalized', 'photo', 'Test', ?, now())
                """, UUID.randomUUID(), historical, UUID.randomUUID());
        var data = query.dashboard();
        assertThat(data.total()).isEqualTo(12);
        assertThat(data.validated()).isEqualTo(2);
        assertThat(data.rejected()).isEqualTo(1);
        assertThat(data.doubt()).isEqualTo(1);
        assertThat(data.reports()).hasSize(7);
        assertThat(data.reports().getFirst().sellerName()).isEqualTo("Entreprise");
        assertThat(data.reports().getFirst().id()).isEqualTo(latest);
    }

    @Test
    void activityUsesLatestDecisionAndKinshasaMidnightEvenForOlderReports() throws Exception {
        var jdbc = database();
        var clock = Clock.fixed(Instant.parse("2026-12-22T02:00:00Z"), ZoneOffset.UTC);
        var query = new ReadIndicatorsQuery(jdbc, clock);
        var first = report(jdbc, "FIRST", "private", "legacy");
        var second = report(jdbc, "SECOND", "private", "legacy");
        jdbc.update("update app.report set reported_on = date '2026-11-01'");
        jdbc.update("""
                insert into app.qualification (id, report_id, decision, finding, proof, justification, actor_id, recorded_at)
                values (?, ?, 'confirm', 'non-normalized', 'photo', 'Test', ?, '2026-12-20 23:00:00+00'),
                       (?, ?, 'confirm', 'non-normalized', 'photo', 'Test', ?, '2026-12-20 22:59:59+00')
                """, UUID.randomUUID(), first, UUID.randomUUID(), UUID.randomUUID(), second, UUID.randomUUID());
        var current = query.activity();
        assertThat(current.week().received()).isZero();
        assertThat(current.week().treated()).isOne();
        assertThat(current.month().findings()).isEqualTo(2);
        assertThat(query.execute(null, null, "fake-invoice").figures().findings()).isZero();
        jdbc.update("""
                insert into app.qualification (id, report_id, decision, justification, actor_id, recorded_at)
                values (?, ?, 'reject', 'Correction', ?, '2026-12-21 11:00:00+00')
                """, UUID.randomUUID(), first, UUID.randomUUID());
        var day = LocalDate.of(2026, 12, 21);
        var results = query.execute(day, day, null);
        assertThat(results.figures().treated()).isOne();
        assertThat(results.figures().findings()).isZero();
        assertThat(results.month().findings()).isOne();
        assertThat(query.activity().week().findings()).isZero();
        assertThat(new ReadAdministrationReports(jdbc).dashboard().validated()).isOne();
    }

    @Test
    void operationalReportUsesTheSameFiltersForPreviewAndCompleteCsv() throws Exception {
        var jdbc = database();
        var from = LocalDate.of(2026, 11, 10);
        var to = LocalDate.of(2026, 11, 12);
        jdbc.update("""
                insert into app.letter_route (tax_id, service_name, actor_id, recorded_at)
                values ('CD-01', 'Service fiscal A', ?, now()), ('CD-02', 'Service fiscal B', ?, now())
                """, UUID.randomUUID(), UUID.randomUUID());
        for (int index = 0; index < 21; index++) {
            var id = report(jdbc, "PRIVE-" + index, "prive-declarant", "validated");
            operationalReport(jdbc, id, "CD-01", "Société \"A\"; SARL", index % 2 == 0 ? from : to);
        }
        operationalReport(jdbc, report(jdbc, "OUTSIDE-DATE", "other", "validated"), "CD-01", "Hors période", to.plusDays(1));
        operationalReport(jdbc, report(jdbc, "OUTSIDE-SERVICE", "other", "validated"), "CD-02", "Autre service", from);
        var duplicate = report(jdbc, "DUPLICATE", "other", "rejected");
        jdbc.update("update app.report set screening_reason='duplicate' where id=?", duplicate);
        operationalReport(jdbc, duplicate, "CD-01", "Doublon", from);

        var reports = new ReadOperationalReports(new NamedParameterJdbcTemplate(jdbc));
        var selection = new Filters(from, to, "Service fiscal A", "vat-without-normalization", " cd-01 ", null);
        var preview = reports.preview(selection, 0);
        assertThat(preview.total()).isEqualTo(21);
        assertThat(preview.items()).hasSize(20).allMatch(item -> item.taxId().equals("CD-01") && item.status().equals("validated"));
        assertThat(reports.preview(selection, 1).items()).hasSize(1);
        assertThat(reports.options().services()).containsExactly("Service fiscal A", "Service fiscal B");
        assertThat(reports.options().findings()).containsExactly("vat-without-normalization");
        assertThat(reports.preview(new Filters(from, to, "Service fiscal A", null, "société", "all"), 0).total()).isEqualTo(21);
        assertThat(reports.preview(new Filters(from, to, "Service fiscal A", null, null, "duplicate"), 0).items())
                .singleElement().satisfies(item -> assertThat(item.id()).isEqualTo(duplicate));

        var output = new ByteArrayOutputStream();
        reports.csv(selection, output);
        var csv = output.toString(StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF\"Reçu le\";\"Entreprise\";")
                .contains("\"Société \"\"A\"\"; SARL\"", "\"'=facture-test\"", "TVA collectée sans facture normalisée")
                .doesNotContain("PRIVE-", "prive-declarant", "Autre service", "Hors période", "Doublon");
        assertThat(csv.lines()).hasSize(22);
    }

    @Test
    void taxpayerPdfIncludesAllCurrentValidationsForTheExactNifAndTheirEvidence() throws Exception {
        var jdbc = database();
        var date = LocalDate.of(2026, 11, 10);
        UUID winner = report(jdbc, "PDF-00", "declaring-private-account", "validated");
        operationalReport(jdbc, winner, " cd-01 ", "Société homonyme", date);
        for (int index = 1; index <= 20; index++) {
            operationalReport(jdbc, report(jdbc, "PDF-" + index, "declaring-private-account", "validated"),
                    "CD-01", "Société homonyme", date);
        }
        operationalReport(jdbc, report(jdbc, "PDF-HOMONYME", "other", "validated"), "CD-010", "Société homonyme", date);
        operationalReport(jdbc, report(jdbc, "PDF-NIF-ABSENT", "other", "validated"), null, "Société homonyme", date);
        operationalReport(jdbc, report(jdbc, "PDF-RETIRE", "other", "rejected"), "CD-01", "Société homonyme", date);
        var duplicate = report(jdbc, "PDF-DOUBLON", "other", "validated");
        operationalReport(jdbc, duplicate, "CD-01", "Société homonyme", date);
        jdbc.update("""
                insert into app.duplicate_alert
                    (id, report_id, other_report_id, criterion, explanation, strength, status, reason,
                     actor_id, created_at, decided_at, priority_report_id)
                values (?, ?, ?, 'photo', 'Même photo', 'likely', 'confirmed', 'Même facture', ?, now(), now(), ?)
                """, UUID.randomUUID(), winner, duplicate, UUID.randomUUID(), winner);
        var historical = report(jdbc, "PDF-HISTORIQUE", "other", "legacy");
        jdbc.update("""
                insert into app.qualification
                    (id, report_id, decision, finding, proof, justification, seller_name, seller_tax_id, actor_id, recorded_at)
                values (?, ?, 'confirm', 'non-normalized', 'photo', 'Constat historique', 'Société homonyme', 'CD-01', ?, now())
                """, UUID.randomUUID(), historical, UUID.randomUUID());
        jdbc.update("""
                insert into app.taxpayer (id, tax_id, name, verified, recorded_at)
                values (?, 'cd-01', 'Société du registre', false, now())
                """, UUID.randomUUID());
        jdbc.update("""
                insert into app.letter_route (tax_id, service_name, actor_id, recorded_at)
                values ('CD-01', 'Service fiscal A', ?, now())
                """, UUID.randomUUID());

        var webp = Base64.getDecoder().decode("UklGRi4AAABXRUJQVlA4ICIAAACwAgCdASoYABAAPm0sk0WkIqGYBABABsS0gABKxAAA5EAA");
        var selectedPhoto = UUID.randomUUID();
        jdbc.update("""
                insert into app.report_photo (id, report_id, external_id, content_type, content)
                values (?, ?, '1', 'image/webp', ?), (?, ?, '2', 'image/webp', ?),
                       (?, ?, '1', 'image/webp', ?), (?, ?, '2', 'image/webp', ?),
                       (?, ?, '1', 'image/webp', ?)
                """, selectedPhoto, winner, webp, UUID.randomUUID(), winner, webp,
                UUID.randomUUID(), historical, webp, UUID.randomUUID(), historical, webp,
                UUID.randomUUID(), duplicate, new byte[] {1, 2, 3});
        jdbc.update("update app.report_assessment set photo_id = ? where report_id = ?", selectedPhoto, winner);
        jdbc.update("update app.report set source_photos_complete = false where id = ?", winner);

        var output = new ByteArrayOutputStream();
        var clock = Clock.fixed(Instant.parse("2026-11-10T09:30:00Z"), ZoneOffset.UTC);
        var writer = new WriteTaxpayerReport(new NamedParameterJdbcTemplate(jdbc), clock, new TaxpayerReportPdf(),
                new DataSourceTransactionManager(jdbc.getDataSource()));
        var download = writer.write(" cd-01 ", null, output);
        assertThat(download.filename()).isEqualTo("dossier-contribuable-CD-01-2026-11-10.pdf");
        assertThat(download.recipient()).isEqualTo("Service fiscal A");
        try (var pdf = Loader.loadPDF(output.toByteArray())) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(5);
            var contents = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ");
            assertThat(contents).contains("Société du registre", "Service fiscal A", "10 novembre 2026",
                            "Factures signalées", "22 signalements validés", "PDF-20", "PDF-HISTORIQUE", "15 000 CDF",
                            "TVA collectée sans facture normalisée", "Constat synthétique", "Constat historique",
                            "Photo absente", "Pièces incomplètes", "Photo 2 sur 2")
                    .doesNotContain("PDF-HOMONYME", "PDF-NIF-ABSENT", "PDF-RETIRE", "PDF-DOUBLON", "declaring-private-account",
                            download.reference().toString());
            assertThat(pdf.getDocumentInformation().getCustomMetadataValue("ReportReference"))
                    .isEqualTo(download.reference().toString());
            var text = new PDFTextStripper();
            for (var pageNumber = 1; pageNumber <= 2; pageNumber++) {
                text.setStartPage(pageNumber);
                text.setEndPage(pageNumber);
                assertThat(text.getText(pdf)).contains("Facture", "Montant TTC", "Constat", "Pièces");
            }
            assertThat(pdf.getPage(0).getAnnotations().size() + pdf.getPage(1).getAnnotations().size()).isEqualTo(2);
            var pagesWithImages = 0;
            for (var page : pdf.getPages()) {
                if (page.getResources().getXObjectNames().iterator().hasNext()) pagesWithImages++;
            }
            assertThat(pagesWithImages).isEqualTo(3);
        }
        assertThatThrownBy(() -> writer.write("CD-0", null, new ByteArrayOutputStream()))
                .isInstanceOfSatisfying(ReportRejected.class, rejected -> assertThat(rejected.status()).isEqualTo(404));
        assertThatThrownBy(() -> writer.write(" ", null, new ByteArrayOutputStream()))
                .isInstanceOfSatisfying(ReportRejected.class, rejected -> assertThat(rejected.status()).isEqualTo(400));
    }

    @Test
    void taxpayerPdfByNameKeepsOnlyValidatedInvoicesFromTheCompanyWithoutANif() throws Exception {
        var jdbc = database();
        var date = LocalDate.of(2026, 11, 10);
        var company = "Établissement Pilote";
        operationalReport(jdbc, report(jdbc, "NOM-VALIDEE", "account", "validated"), null, company, date);
        operationalReport(jdbc, report(jdbc, "NOM-NIF-CONNU", "account", "validated"), "CD-01", company, date);
        operationalReport(jdbc, report(jdbc, "NOM-REJETEE", "account", "rejected"), null, company, date);
        operationalReport(jdbc, report(jdbc, "NOM-PROCHE", "account", "validated"), null, company + " Bis", date);

        var output = new ByteArrayOutputStream();
        var clock = Clock.fixed(Instant.parse("2026-11-10T09:30:00Z"), ZoneOffset.UTC);
        var writer = new WriteTaxpayerReport(new NamedParameterJdbcTemplate(jdbc), clock, new TaxpayerReportPdf(),
                new DataSourceTransactionManager(jdbc.getDataSource()));
        var download = writer.write(null, "  établissement pilote  ", output);

        assertThat(download.nif()).isNull();
        assertThat(download.company()).isEqualTo(company);
        assertThat(download.filename()).isEqualTo("dossier-contribuable-ETABLISSEMENT-PILOTE-2026-11-10.pdf");
        try (var pdf = Loader.loadPDF(output.toByteArray())) {
            var contents = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ");
            assertThat(contents).contains(company, "NIF", "Non renseigné", "1 signalement validé", "NOM-VALIDEE")
                    .doesNotContain("NIF null", "NOM-NIF-CONNU", "NOM-REJETEE", "NOM-PROCHE");
        }
        assertThatThrownBy(() -> writer.write("CD-01", company, new ByteArrayOutputStream()))
                .isInstanceOfSatisfying(ReportRejected.class, rejected -> assertThat(rejected.status()).isEqualTo(400));
    }

    private static void operationalReport(JdbcTemplate jdbc, UUID reportId, String taxId, String company, LocalDate received) {
        jdbc.update("update app.report set reported_on=?, reported_at=cast(? as date) where id=?", received, received, reportId);
        jdbc.update("""
                insert into app.report_assessment (report_id, seller_name, seller_tax_id, document_number, extracted)
                values (?, ?, ?, '=facture-test', '{"totalAmount":"15000","currency":"CDF"}'::jsonb)
                """, reportId, company, taxId);
        jdbc.update("""
                insert into app.qualification (id, report_id, decision, finding, proof, justification, actor_id, recorded_at)
                values (?, ?, 'confirm', 'vat-without-normalization', 'photo', 'Constat synthétique', ?, now())
                """, UUID.randomUUID(), reportId, UUID.randomUUID());
    }

    @Test
    void combinesRegisteredEstablishmentsWithFindingsAndUsesRecordedRewardAmountsForValidatedReports() throws Exception {
        var jdbc = database();
        var first = report(jdbc, "VAL-01", " account ", "validated");
        var second = report(jdbc, "VAL-02", "account", "validated");
        var rejected = report(jdbc, "REJ-01", "account", "rejected");
        var historical = report(jdbc, "HIST-01", "account", "legacy");
        var unidentified = report(jdbc, "ANON-01", null, "validated");
        report(jdbc, "ANON-02", null, "queued");
        reward(jdbc, first, "account", 5000, "proposed");
        reward(jdbc, second, "account", 7500, "approved");
        reward(jdbc, rejected, "account", 9000, "approved");
        reward(jdbc, historical, "account", 11000, "withdrawn");
        reward(jdbc, unidentified, "report:" + unidentified, 6000, "proposed");
        recordedPayment(jdbc, first, "SIM-MPESA-DECL");
        recordedPayment(jdbc, second, "FC-DECL-PAID");
        jdbc.update("""
                insert into app.qualification (id, report_id, decision, finding, proof, justification, seller_name, seller_tax_id, actor_id, recorded_at)
                values (?, ?, 'confirm', 'non-normalized', 'photo', 'Constat historique', 'Entreprise A', 'ab-01', ?, now())
                """, UUID.randomUUID(), historical, UUID.randomUUID());
        jdbc.update("insert into app.report_assessment (report_id, seller_name, seller_tax_id) values (?, 'Entreprise A', ' AB-01 '), (?, 'Entreprise signalée', null)",
                first, second);
        jdbc.update("""
                insert into app.taxpayer (id, tax_id, name, verified, verified_at, recorded_at)
                values (?, 'ab-01', 'Registre A', true, now(), now()), (?, 'AB-02', 'Entreprise au registre', false, null, now())
                """, UUID.randomUUID(), UUID.randomUUID());

        var overview = new ReadAdministrationReports(jdbc);
        var establishments = overview.establishments(0, null);
        assertThat(establishments.total()).isEqualTo(3);
        assertThat(establishments.items()).satisfiesExactly(
                merged -> {
                    assertThat(merged.taxId()).isEqualTo("AB-01");
                    assertThat(merged.total()).isEqualTo(2);
                    assertThat(merged.registryVerified()).isTrue();
                },
                registryOnly -> {
                    assertThat(registryOnly.name()).isEqualTo("Entreprise au registre");
                    assertThat(registryOnly.total()).isZero();
                    assertThat(registryOnly.registryVerified()).isFalse();
                },
                reportedOnly -> {
                    assertThat(reportedOnly.name()).isEqualTo("Entreprise signalée");
                    assertThat(reportedOnly.registryVerified()).isNull();
                });
        assertThat(overview.companies(0).total()).isEqualTo(2);
        var company = overview.companyDetails("ab-01", null, 0);
        assertThat(company.company()).isEqualTo(establishments.items().get(0));
        assertThat(company.reports().items()).extracting(ReadAdministrationReports.CompanyReport::id)
                .containsExactlyInAnyOrder(first, historical);
        assertThat(overview.companyDetails(null, "ENTREPRISE SIGNALÉE", 0).reports().items())
                .extracting(ReadAdministrationReports.CompanyReport::id).containsExactly(second);
        assertThat(overview.companyDetails("ab-02", null, 0).reports().total()).isZero();

        var declarant = overview.declarants(0, "reports").items().getFirst();
        assertThat(declarant.total()).isEqualTo(4);
        assertThat(declarant.validated()).isEqualTo(3);
        assertThat(declarant.validatedRewardAmount()).isEqualTo(12_500);
        assertThat(declarant.paidAmount()).isEqualTo(7500);
        assertThat(declarant.outstandingAmount()).isEqualTo(5000);
        assertThat(overview.declarants(0, "rewards").items().getFirst()).isEqualTo(declarant);
        assertThat(overview.declarants(0, "paid").items().getFirst()).isEqualTo(declarant);
        assertThat(overview.declarants(0, "paid-asc").items())
                .extracting(ReadAdministrationReports.Declarant::paidAmount).containsExactly(0L, 0L, 7500L);
        assertThat(overview.declarants(0, "outstanding").items().getFirst().reportId()).isEqualTo(unidentified);
        assertThatThrownBy(() -> overview.declarants(0, "invalid")).isInstanceOf(ReportRejected.class);

        var situations = new ReadDeclarantSituationQuery(jdbc, new ReportReference(jdbc), new ActiveRule(jdbc));
        var situation = situations.execute("VAL-01", 0, false);
        var selectedId = jdbc.queryForObject("select id from app.report where reference_code = 'VAL-01'", UUID.class);
        assertThat(situations.execute("id:" + selectedId, 0, false)).isEqualTo(situation);
        assertThat(situation.validatedCount()).isEqualTo(declarant.validated());
        assertThat(situation.validatedRewardAmount()).isEqualTo(declarant.validatedRewardAmount());
        assertThat(situation.paidAmount()).isEqualTo(declarant.paidAmount());
        assertThat(situation.outstandingAmount()).isEqualTo(declarant.outstandingAmount());
        assertThat(situation.reports()).anyMatch(item -> item.id().equals(first) && item.status().equals("confirmed"));
        var anonymous = situations.execute("ANON-01", 0, false);
        assertThat(anonymous.validatedRewardAmount()).isEqualTo(6000);
        assertThat(anonymous.rewardAmount()).isEqualTo(6000);
        assertThat(anonymous.outstandingAmount()).isEqualTo(6000);
        assertThat(situations.execute("ANON-02", 0, false).validatedRewardAmount()).isZero();
    }

    @Test
    void paginatesOnlyThisDeclarantsReportsAndReturnsIdentityWhenRequested() throws Exception {
        var jdbc = database();
        var anchor = report(jdbc, "FAC-00", "declarant", "validated");
        for (int index = 1; index <= 20; index++) report(jdbc, "FAC-" + index, "declarant", "queued");
        report(jdbc, "OTHER", "unrelated", "queued");
        jdbc.update("""
                update app.report set reporter_name = 'Déclarant de test', reporter_phone = '0000000000',
                    reporter_email = 'test@example.com' where id = ?
                """, anchor);
        var situations = new ReadDeclarantSituationQuery(jdbc, new ReportReference(jdbc), new ActiveRule(jdbc));
        var first = situations.execute("id:" + anchor, 0, false);
        var last = situations.execute("id:" + anchor, 1, true);
        assertThat(first.identity()).isNull();
        assertThat(first.reports()).hasSize(20);
        assertThat(last.identity().name()).isEqualTo("Déclarant de test");
        assertThat(last.identity().email()).isEqualTo("test@example.com");
        assertThat(last.reportsPage()).isEqualTo(1);
        assertThat(last.reportsTotal()).isEqualTo(21);
        assertThat(last.reports()).hasSize(1);
        assertThat(last.reports().getFirst().id()).isNotIn(first.reports().stream().map(item -> item.id()).toList());
        assertThat(last.validatedCount()).isEqualTo(1);
        assertThat(last.pendingCount()).isEqualTo(20);
    }

    @Test
    void searchesEstablishmentNamesAndTaxIdsBeforePagination() throws Exception {
        var jdbc = database();
        jdbc.update("""
                insert into app.taxpayer (id, tax_id, name, verified, recorded_at)
                select gen_random_uuid(), 'AC-' || n, 'Entreprise ' || n, false, now()
                from generate_series(1, 21) n
                """);
        var id = report(jdbc, "VAL-SEARCH", "account", "validated");
        jdbc.update("""
                insert into app.taxpayer (id, tax_id, name, verified, recorded_at)
                values (?, 'ZX-789', 'Registre Z', false, now())
                """, UUID.randomUUID());
        jdbc.update("""
                insert into app.report_assessment (report_id, seller_name, seller_tax_id)
                values (?, 'Comptoir Zan%da', 'ZX-789')
                """, id);
        var overview = new ReadAdministrationReports(jdbc);

        var byTaxId = overview.establishments(0, "  zx-7 ");
        assertThat(byTaxId.total()).isEqualTo(1);
        assertThat(byTaxId.items()).singleElement().satisfies(company -> {
            assertThat(company.taxId()).isEqualTo("ZX-789");
            assertThat(company.validated()).isEqualTo(1);
        });
        assertThat(overview.establishments(0, "zan%DA").items()).isEqualTo(byTaxId.items());
        assertThat(overview.establishments(0, "zan_da").total()).isZero();
        assertThat(overview.establishments(0, null).items()).noneMatch(company -> "AC-9".equals(company.taxId()));
        assertThat(overview.establishments(0, "ac-9").items()).extracting(ReadAdministrationReports.Company::taxId)
                .containsExactly("AC-9");
        var secondPage = overview.establishments(1, "ENTREPRISE");
        assertThat(secondPage.total()).isEqualTo(21);
        assertThat(secondPage.items()).hasSize(1);
    }

    private static JdbcTemplate database() throws Exception {
        var base = System.getenv("VALIDATION_JDBC_URL");
        var user = System.getenv("VALIDATION_DB_USER");
        var password = System.getenv("VALIDATION_DB_PASSWORD");
        var name = "establishment_query_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(base, user, password); var statement = connection.createStatement()) {
            statement.execute("create database " + name);
        }
        var url = base.substring(0, base.lastIndexOf('/') + 1) + name;
        Flyway.configure().dataSource(url, user, password).load().migrate();
        return new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    }

    private static UUID report(JdbcTemplate jdbc, String reference, String reporter, String state) {
        var id = UUID.randomUUID();
        jdbc.update("""
                insert into app.report (id, external_id, source, reference_code, reported_on, reported_at,
                    title, description, imported_at, reporter_user_id, validation_state)
                values (?, ?, 'test', ?, current_date, current_timestamp, 'Recette', 'Données fictives', now(), ?, ?)
                """, id, reference, reference, reporter, state);
        return id;
    }

    private static void recordedPayment(JdbcTemplate jdbc, UUID report, String reference) {
        var statement = UUID.randomUUID();
        var line = UUID.randomUUID();
        var actor = UUID.randomUUID();
        jdbc.update("""
                insert into app.payment_statement (id, reference_code, status, prepared_by, prepared_at,
                    controlled_at, visaed_at, authorized_at, authorized_by, due_on)
                values (?, ?, 'authorized', ?, now(), now(), now(), now(), ?, current_date)
                """, statement, reference, actor, UUID.randomUUID());
        jdbc.update("""
                insert into app.payment_statement_line (id, statement_id, prime_id, threshold, amount, phone, released)
                select ?, ?, id, 0, amount, '0810000001', false from app.prime where report_id = ?
                """, line, statement, report);
        jdbc.update("""
                insert into app.payment_attempt (id, statement_id, line_id, operator, result, reference_code, actor_id, recorded_at)
                values (?, ?, ?, 'm-pesa', 'paid', ?, ?, now())
                """, UUID.randomUUID(), statement, line, reference, actor);
    }

    private static void reward(JdbcTemplate jdbc, UUID report, String declarant, int amount, String status) {
        jdbc.update("""
                insert into app.prime (id, declarant_id, rule_version, threshold, amount, status,
                    actor_id, recorded_at, updated_at, report_id, reward_setting_id)
                select ?, ?, 'fixed-reward', 0, ?, ?, ?, now(), now(), ?, id from app.reward_setting where active
                """, UUID.randomUUID(), declarant, amount, status, UUID.randomUUID(), report);
    }
}
