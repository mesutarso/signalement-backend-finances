package cd.gouv.finances.signalements.report.validation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import cd.gouv.finances.signalements.access.Role;
import cd.gouv.finances.signalements.access.security.AccountUserDetails;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.assignment.AssigneeDirectory;
import cd.gouv.finances.signalements.report.duplicate.AutomaticDuplicates;
import cd.gouv.finances.signalements.report.duplicate.DuplicateLookup;
import cd.gouv.finances.signalements.report.duplicate.PrepareDuplicateAlerts;
import cd.gouv.finances.signalements.report.entity.Report;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports;
import cd.gouv.finances.signalements.report.query.ReadReportsQuery;
import cd.gouv.finances.signalements.report.repository.ReportRepository;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named="VALIDATION_JDBC_URL", matches=".+")
class ScreeningMigrationTest {
    @Test void reclassifiesStoredReadingsAndKeepsOneDossierPerIdenticalAttachmentSet() throws Exception {
        var base = System.getenv("VALIDATION_JDBC_URL");
        var user = System.getenv("VALIDATION_DB_USER");
        var password = System.getenv("VALIDATION_DB_PASSWORD");
        var name = "screening_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(base,user,password); var sql=connection.createStatement()) {
            sql.execute("create database " + name);
        }
        var url = base.substring(0,base.lastIndexOf('/')+1)+name;
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        Flyway.configure().dataSource(url,user,password).target("46").load().migrate();
        var missing = report(jdbc,"MISSING",null,null,"READABLE","missing");
        var nameOnly = report(jdbc,"NAME-ONLY","Vendeur",null,"READABLE","name-only");
        var nifOnly = report(jdbc,"NIF-ONLY",null,"TEST-NIF","READABLE","nif");
        var failed = report(jdbc,"FAILED",null,null,null,"failed");
        var unreadable = report(jdbc,"UNREADABLE",null,null,"UNREADABLE","unreadable");
        var first = report(jdbc,"FIRST","Vendeur","TEST-NIF","READABLE","shared");
        var second = report(jdbc,"SECOND","Vendeur","TEST-NIF","READABLE","shared");
        var third = report(jdbc,"THIRD","Vendeur","TEST-NIF","READABLE","shared");
        jdbc.update("update app.report set reported_at=reported_at-interval '1 day' where id=?",first);
        var flyway = Flyway.configure().dataSource(url,user,password).load();
        flyway.migrate(); flyway.validate();
        assertThat(jdbc.queryForObject("select validation_state from app.report where id=?",String.class,first)).isEqualTo("queued");

        var rewards=mock(FixedRewards.class);
        var evaluation=new AssessmentEvaluation(new AssessmentEvidence(jdbc),rewards);
        var store=new AssessmentStore(jdbc,new ObjectMapper(),evaluation);
        var decision=new AssessmentDecision(jdbc,store,evaluation,rewards,Clock.systemUTC());
        for(var id:java.util.List.of(missing,nameOnly,nifOnly,failed,unreadable)) decision.apply(id,"automatic",null);
        assertThat(reason(jdbc,missing)).isEqualTo("identity-missing");
        assertThat(store.view(missing).precalculation()).isNotNull();
        assertThat(reason(jdbc,nameOnly)).isEqualTo("identity-missing");
        assertThat(store.read(nifOnly).state()).isEqualTo("doubt");
        assertThat(reason(jdbc,nifOnly)).isNull();
        assertThat(store.read(failed).state()).isEqualTo("doubt");
        assertThat(reason(jdbc,failed)).isNull();
        assertThat(reason(jdbc,unreadable)).isEqualTo("unreadable");

        var priorities=new PrepareDuplicateAlerts(null,null,new DuplicateLookup(jdbc),null,Clock.systemUTC());
        var duplicates=new AutomaticDuplicates(jdbc,priorities,decision,new AnalysisReplay(""),rewards);
        duplicates.execute(third);
        duplicates.prepareUniqueness(third); decision.apply(third,"automatic",null);
        assertThat(store.read(first).state()).isEqualTo("doubt");
        assertThat(store.read(first).uniqueness()).isEqualTo("unique");
        assertThat(reason(jdbc,second)).isEqualTo("duplicate");
        assertThat(reason(jdbc,third)).isEqualTo("duplicate");
        assertThat(jdbc.queryForObject("select count(*) from app.report where id in (?,?,?) and validation_state <> 'rejected'",Integer.class,first,second,third)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from app.report_photo",Integer.class)).isEqualTo(8);
        var eventCount=jdbc.queryForObject("select count(*) from app.assessment_event",Integer.class);
        duplicates.execute(third);
        assertThat(jdbc.queryForObject("select count(*) from app.assessment_event",Integer.class)).isEqualTo(eventCount);

        // One shared attachment in a larger set does not prove the reports are duplicates.
        var multiple=report(jdbc,"MULTIPLE","Vendeur","TEST-NIF","READABLE","shared");
        photo(jdbc,multiple,"extra",null);
        assertThat(new AssessmentEvidence(jdbc).selected(multiple,null)).isEqualTo(store.read(multiple).photoId());
        duplicates.execute(multiple);
        decision.apply(multiple,"automatic",null);
        assertThat(reason(jdbc,multiple)).isNull();
        assertThat(store.read(multiple).state()).isEqualTo("doubt");

        // Different photographs of one fully identified invoice are also duplicates.
        var invoiceA=report(jdbc,"INVOICE-A","Vendeur","TEST-NIF","READABLE","invoice-a");
        var invoiceB=report(jdbc,"INVOICE-B","Vendeur","TEST-NIF","READABLE","invoice-b");
        var otherDate=report(jdbc,"OTHER-DATE","Vendeur","TEST-NIF","READABLE","other-date");
        for(var id:java.util.List.of(invoiceA,invoiceB,otherDate)) {
            jdbc.update("""
                    update app.report_assessment set document_number='FACT-1', extracted='{"sellerTaxId":"TEST-NIF","documentNumber":"FACT-1",
                    "documentDate":"2026-11-10","totalAmount":"116000","currency":"CDF"}'::jsonb where report_id=?
                    """,id);
        }
        jdbc.update("update app.report set reported_at=reported_at-interval '1 day' where id=?",invoiceA);
        jdbc.update("update app.report_assessment set document_date='2026-11-11', extracted=jsonb_set(extracted,'{documentDate}','\"2026-11-11\"') where report_id=?",otherDate);
        duplicates.execute(invoiceB); decision.apply(invoiceB,"automatic",null);
        assertThat(reason(jdbc,invoiceB)).isEqualTo("duplicate");
        duplicates.execute(otherDate); decision.apply(otherDate,"automatic",null);
        assertThat(reason(jdbc,otherDate)).isNull();

        assertThat(jdbc.queryForObject("select count(*) from app.assessment_event where report_id=? and rule_version=?",Integer.class,missing,ValidationRules.VERSION)).isEqualTo(1);

        var review=new ReviewAssessment(jdbc,store,new AssessmentEvidence(jdbc),decision,
                mock(BeneficiaryRegistry.class),Clock.systemUTC(),duplicates,rewards);
        var alice = account(jdbc, "alice", "AGENT", true);
        var bob = account(jdbc, "bob", "AGENT", true);
        var queue = new ReviewQueue(jdbc, new BeneficiaryRegistry(jdbc, null, null, Clock.systemUTC()));
        queue.start(nifOnly, false, alice);
        review.fiscalStatus(nifOnly,new FiscalStatusReview(store.read(nifOnly).revision(),"unregistered","Référentiel fiscal de recette"),alice);
        assertThat(store.read(nifOnly).vatStatus()).isEqualTo("unregistered");
        assertThat(store.read(nifOnly).vatEvidence()).contains("Référentiel fiscal");

        var agent = mock(AccountUserDetails.class);
        when(agent.getAccountId()).thenReturn(alice);
        when(agent.getRole()).thenReturn(Role.AGENT);
        review.decide(nifOnly, new AssessmentResolution(store.read(nifOnly).revision(), "reject", "unregistered"), agent);
        assertThat(store.read(nifOnly).state()).isEqualTo("rejected");
        assertThat(store.read(nifOnly).reason()).contains("non éligible");

        var vatOnly = report(jdbc, "VAT-ONLY", null, null, "PARTIAL", "vat-only");
        var withDef = report(jdbc, "WITH-DEF", "Vendeur", null, "READABLE", "with-def");
        jdbc.update("update app.report_assessment set vat_charged='yes', extracted=?::jsonb where report_id=?",
                "{\"vatAmount\":\"16\"}", vatOnly);
        jdbc.update("update app.report_assessment set vat_charged='yes', extracted=?::jsonb where report_id=?",
                "{\"vatAmount\":\"16\",\"defNumber\":\"123\",\"defCode\":\"DEF\",\"readCode\":\"ABCD\"}", withDef);
        decision.apply(vatOnly, "automatic", null);
        decision.apply(withDef, "automatic", null);
        assertThat(store.view(vatOnly).finding()).isEqualTo("vat-without-normalization");
        assertThat(store.read(vatOnly).vatSource()).isEqualTo("ocr");
        assertThat(store.read(withDef).state()).isEqualTo("doubt");
        assertThat(store.read(withDef).vatStatus()).isEqualTo("registered");
        var partialDef = report(jdbc, "PARTIAL-DEF", "Vendeur", null, "PARTIAL", "partial-def");
        jdbc.update("""
                update app.report_assessment set job_state = 'done', vat_charged = 'yes', updated_at = '2026-11-01',
                    extracted = '{"vatAmount":"16", "readCode":"ABCD"}' where report_id = ?
                """, partialDef);
        jdbc.update("update app.report set validation_state = 'doubt', imported_at = '2026-11-01' where id = ?", partialDef);
        var replay = new AnalysisReplay("2026-11-24T00:00:00Z");
        var recheck = new RecheckScreening(jdbc, mock(BeneficiaryRegistry.class), mock(PrepareDuplicateAlerts.class),
                duplicates, decision, replay);
        var screening = new ScreenImportedReports(jdbc, recheck, replay);
        screening.run();
        assertThat(store.view(partialDef).finding()).isEqualTo("vat-without-normalization");
        assertThat(store.read(partialDef).state()).isEqualTo("validated");
        queue.start(withDef, false, alice);
        queue.start(nameOnly, false, alice);
        review.decide(withDef, new AssessmentResolution(store.read(withDef).revision(), "validate", "fake-normalization"), agent);
        assertThat(store.view(withDef).finding()).isEqualTo("fake-normalization");

        assertThatThrownBy(() -> review.decide(nameOnly,
                new AssessmentResolution(store.read(nameOnly).revision(), "validate", "non-normalized"), agent))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("assessment-vat-required"));
        var admin = mock(AccountUserDetails.class);
        when(admin.getAccountId()).thenReturn(UUID.randomUUID());
        when(admin.getRole()).thenReturn(Role.ADMINISTRATOR);
        assertThatThrownBy(() -> review.decide(withDef,
                new AssessmentResolution(store.read(withDef).revision(), "reject", "normalized"), agent))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("assessment-decided"));
        jdbc.update("""
                insert into app.draw_ticket (id, report_id, report_reference, person_key, kind, period_start)
                values (?, ?, 'WITH-DEF', 'test-person', 'monthly', '2026-11-01')
                """, UUID.randomUUID(), withDef);
        review.decide(withDef, new AssessmentResolution(store.read(withDef).revision(), "reject", "normalized"), admin);
        decision.apply(withDef, "automatic", null);
        assertThat(store.read(withDef).reason()).isEqualTo("Facture déjà normalisée.");
        assertThat(jdbc.queryForObject("select excluded_at from app.draw_ticket where report_id = ?", java.sql.Timestamp.class, withDef))
                .isNotNull();

        queue.start(unreadable, false, alice);
        review.decide(unreadable, new AssessmentResolution(store.read(unreadable).revision(), "reject", "unreadable"), agent);
        assertThat(store.read(unreadable).reason()).isEqualTo("Veuillez refaire votre signalement avec une photo plus lisible.");
        review.execute(nameOnly,new AssessmentReview(store.read(nameOnly).revision(),"Vendeur","NIF-AJOUTÉ","FACTURE","2026-11-10","non-normalized"),alice);
        assertThat(store.read(nameOnly).sellerTaxId()).isEqualTo("NIF-AJOUTÉ");
        assertThat(reason(jdbc,nameOnly)).isNull();

        review.fiscalStatus(nameOnly, new FiscalStatusReview(store.read(nameOnly).revision(), "registered", "Registre de recette"), agent.getAccountId());
        assertThat(store.read(nameOnly).state()).isEqualTo("doubt");
        review.decide(nameOnly, new AssessmentResolution(store.read(nameOnly).revision(), "validate", "registered-non-normalized"), agent);
        assertThat(store.view(nameOnly).finding()).isEqualTo("registered-non-normalized");

        var failedPhoto = store.read(failed).photoId();
        jdbc.update("update app.report_assessment set photo_id = null where report_id = ?", failed);
        queue.start(failed, false, alice);
        review.fiscalStatus(failed, new FiscalStatusReview(store.read(failed).revision(), "registered", "Registre de recette"), agent.getAccountId());
        review.decide(failed, new AssessmentResolution(store.read(failed).revision(), "validate", "non-normalized"), agent);
        assertThat(store.read(failed).photoId()).isEqualTo(failedPhoto);
        assertThat(store.view(failed).finding()).isEqualTo("non-normalized");

        var falseDef = report(jdbc, "FALSE-DEF-NO-VAT", "Vendeur", null, "READABLE", "false-def-no-vat");
        var confirmedDef = report(jdbc, "CONFIRMED-DEF-NO-VAT", "Vendeur", null, "READABLE", "confirmed-def-no-vat");
        for (var id : java.util.List.of(falseDef, confirmedDef)) {
            jdbc.update("update app.report_assessment set vat_charged = 'no', extracted = ?::jsonb where report_id = ?",
                    "{\"defNumber\":\"456\",\"defCode\":\"DEF\",\"readCode\":\"EFGH\"}", id);
            decision.apply(id, "automatic", null);
            assertThat(store.read(id).state()).isEqualTo("doubt");
            assertThat(store.read(id).vatStatus()).isEqualTo("unknown");
            assertThat(store.view(id).precalculation().fiscalReviewRequired()).isFalse();
        }
        queue.start(falseDef, false, alice);
        queue.start(confirmedDef, false, alice);
        assertThatThrownBy(() -> review.fiscalStatus(falseDef,
                new FiscalStatusReview(store.read(falseDef).revision(), "registered", "Registre de recette"), agent.getAccountId()))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("assessment-normalization-review"));
        review.decide(falseDef, new AssessmentResolution(store.read(falseDef).revision(), "validate", "fake-normalization"), agent);
        review.decide(confirmedDef, new AssessmentResolution(store.read(confirmedDef).revision(), "reject", "normalized"), agent);
        assertThat(store.read(falseDef).state()).isEqualTo("validated");
        assertThat(store.read(confirmedDef).state()).isEqualTo("rejected");

        var vatPhoto = photo(jdbc, multiple, "partial-vat", "PARTIAL");
        var reading = jdbc.queryForObject("select id from app.document_reading where document_reference = ?",
                UUID.class, vatPhoto.toString());
        jdbc.update("""
                insert into app.extracted_field (id, reading_id, name, value, present)
                values (?, ?, 'vatAmount', '16', true)
                """, UUID.randomUUID(), reading);
        assertThat(new AssessmentEvidence(jdbc).selected(multiple, null)).isEqualTo(vatPhoto);
        assertTableDecisions(jdbc, vatOnly, withDef, unreadable);
        verifyImportDuplicates(jdbc, store, duplicates);
        verifySharedQueue(jdbc, queue, alice, bob, review, store);
    }

    private static void verifySharedQueue(JdbcTemplate jdbc, ReviewQueue queue, UUID alice, UUID bob,
                                          ReviewAssessment review, AssessmentStore store) throws Exception {
        var tx = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
        var updates = new ReadAdministrationReports(jdbc);
        var before = updates.revision();
        var report = report(jdbc, "SHARED", null, null, "READABLE", "shared-queue");
        jdbc.update("update app.report set validation_state='doubt', reported_at='2020-01-01', assignee_id=? where id=?", bob, report);
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var attempts = List.of(alice, bob).stream().map(actor -> workers.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    return tx.execute(status -> queue.start(report, false, actor)).mine() ? "mine" : "other";
                } catch (ReportRejected conflict) {
                    return conflict.code();
                }
            })).toList();
            assertThat(List.of(attempts.get(0).get(), attempts.get(1).get())).containsExactlyInAnyOrder("mine", "queue-busy");
        }
        assertThat(updates.revision()).isNotEqualTo(before);
        var session = queue.sessions(List.of(report), alice).getFirst();
        var owner = session.mine() ? alice : bob;
        var other = new AccountUserDetails(session.mine() ? bob : alice, "other", "", Role.AGENT, true, true);
        assertThat(queue.sessions(List.of(report), other.getAccountId()).getFirst().mine()).isFalse();
        var reject = new AssessmentResolution(store.read(report).revision(), "reject", "unreadable");
        assertThatThrownBy(() -> review.decide(report, reject, other)).hasMessage("queue-expired");
        assertThatThrownBy(() -> queue.release(session.id(), other)).hasMessage("queue-expired");
        assertThatThrownBy(() -> queue.renew(session.id(), other.getAccountId())).hasMessage("queue-expired");
        queue.renew(session.id(), owner);
        assertThat(updates.history(0, ReviewPeriod.ALL, null, false).items().getFirst().outcome()).isEqualTo("active");
        assertThat(updates.myHistory(0, ReviewPeriod.TODAY, owner, true).items())
                .extracting(ReadAdministrationReports.Treatment::id).containsExactly(session.id());
        assertThat(updates.myHistory(0, ReviewPeriod.TODAY, other.getAccountId(), true).total()).isZero();
        var current = queue.activity(ReviewPeriod.TODAY, null).getFirst();
        assertThat(current.agentId()).isEqualTo(owner);
        assertThat(current.latestActive().reportId()).isEqualTo(report);
        assertThat(current.latestActive().reference()).isEqualTo("SHARED");
        assertThat(queue.activity(ReviewPeriod.TODAY, owner)).containsExactly(current);
        assertThatThrownBy(() -> ReviewQueue.requireOtherAvailable(jdbc, report, other.getAccountId())).hasMessage("queue-related");
        var admin = account(jdbc, "admin-queue", "ADMINISTRATOR", true);
        queue.release(session.id(), new AccountUserDetails(admin, "admin", "", Role.ADMINISTRATOR, true, true));
        var next = tx.execute(status -> queue.start(null, false, other.getAccountId()));
        assertThat(next.reportId()).isEqualTo(report);
        assertThatThrownBy(() -> queue.renew(session.id(), owner)).hasMessage("queue-expired");
        jdbc.update("update app.review_session set expires_at=now()-interval '1 second' where id=?", next.id());
        assertThat(updates.history(0, ReviewPeriod.ALL, null, true).total()).isZero();
        assertThat(queue.activity(ReviewPeriod.ALL, other.getAccountId()).getFirst().expired()).isOne();
        assertThatThrownBy(() -> review.decide(report, reject, other)).hasMessage("queue-expired");
        assertThat(queue.sessions(List.of(report), alice)).isEmpty();
        var reclaimed = tx.execute(status -> queue.start(report, false, owner));
        queue.release(reclaimed.id(), new AccountUserDetails(owner, "owner", "", Role.AGENT, true, true));
        tx.executeWithoutResult(status -> queue.start(report, false, other.getAccountId()));
        tx.executeWithoutResult(status -> review.decide(report, reject, other));
        assertThat(queue.sessions(List.of(report), alice)).isEmpty();
        assertThatThrownBy(() -> queue.start(report, false, alice)).hasMessage("queue-unavailable");
        assertThat(updates.history(0, ReviewPeriod.ALL, null, false).items()).filteredOn(item -> item.reportId().equals(report))
                .extracting(ReadAdministrationReports.Treatment::outcome)
                .containsExactly("rejected", "released", "expired", "forced");
        var stats = queue.activity(ReviewPeriod.ALL, null);
        assertThat(stats.stream().mapToLong(ReviewQueue.Activity::forced).sum()).isOne();
        assertThat(stats.stream().mapToLong(ReviewQueue.Activity::expired).sum()).isOne();
        assertThat(stats.stream().mapToLong(ReviewQueue.Activity::released).sum()).isOne();
        assertThat(stats.stream().mapToLong(ReviewQueue.Activity::rejected).sum()).isPositive();
        assertThat(stats.stream().mapToLong(ReviewQueue.Activity::active).sum()).isZero();
        assertThat(stats).allMatch(row -> row.latestActive() == null);
        assertThat(updates.myHistory(0, ReviewPeriod.ALL, owner, false).items())
                .filteredOn(item -> item.reportId().equals(report))
                .allMatch(item -> item.releasedBy() == null)
                .extracting(ReadAdministrationReports.Treatment::outcome).containsExactly("released", "forced");
        assertThat(updates.history(0, ReviewPeriod.ALL, owner, false).items())
                .filteredOn(item -> item.outcome().equals("forced"))
                .extracting(ReadAdministrationReports.Treatment::releasedBy).containsExactly("admin-queue");
        verifyActivityPeriods(jdbc, queue, updates, report);
    }

    private static void verifyActivityPeriods(JdbcTemplate jdbc, ReviewQueue queue, ReadAdministrationReports reports, UUID report) {
        var actor = account(jdbc, "eve", "AGENT", true);
        assertThat(queue.activity(ReviewPeriod.TODAY, null)).filteredOn(row -> row.agentId().equals(actor))
                .singleElement().satisfies(row -> {
                    assertThat(row.active() + row.validated() + row.rejected()).isZero();
                    assertThat(row.averageSeconds()).isNull();
                });
        jdbc.update("""
                insert into app.review_session(report_id, actor_id, started_at, ended_at, outcome)
                select ?, ?, midnight - age, midnight - age + duration, result
                from (select date_trunc('day', now(), 'Africa/Kinshasa') as midnight) d
                cross join (values (interval '30 seconds', interval '30 seconds', 'validated'),
                                   (interval '2 minutes', interval '45 seconds', 'rejected'),
                                   (interval '5 minutes', interval '5 minutes', 'analysis')) t(age, duration, result)
                """, report, actor);
        assertThat(queue.activity(ReviewPeriod.TODAY, actor)).singleElement().satisfies(row -> {
            assertThat(row.agent()).isEqualTo("eve");
            assertThat(row.validated()).isOne();
            assertThat(row.rejected()).isZero();
            assertThat(row.analysis()).isOne();
            assertThat(row.averageSeconds()).isEqualTo(30);
        });
        assertThat(reports.myHistory(0, ReviewPeriod.TODAY, actor, false).total()).isEqualTo(2);
        assertThat(reports.myHistory(0, ReviewPeriod.ALL, actor, false).total()).isEqualTo(3);
        for (var period : ReviewPeriod.values()) {
            var personal = queue.activity(period, actor).getFirst();
            assertThat(queue.activity(period, null)).contains(personal);
            assertThat(reports.myHistory(0, period, actor, false).items())
                    .hasSize((int) (personal.validated() + personal.rejected() + personal.analysis()))
                    .allMatch(item -> item.agent().equals("eve"));
        }
    }

    private static void verifyImportDuplicates(JdbcTemplate jdbc, AssessmentStore store, AutomaticDuplicates duplicates) {
        var retained = report(jdbc, "IMPORT-FIRST", null, null, null, "import-identical");
        var candidate = report(jdbc, "IMPORT-SECOND", null, null, null, "import-identical");
        jdbc.update("update app.report set reported_at=reported_at-interval '2 days', source_photos_complete=true where id=?", retained);
        jdbc.update("update app.report set source_photos_complete=false where id=?", candidate);
        jdbc.update("update app.report_assessment set job_state='queued' where report_id in (?,?)", retained, candidate);
        duplicates.screenImported(candidate);
        assertThat(reason(jdbc, candidate)).isNull();
        assertThat(store.read(candidate).jobState()).isEqualTo("queued");

        jdbc.update("update app.report set source_photos_complete=true where id=?", candidate);
        duplicates.screenImported(candidate);
        assertThat(store.read(retained).jobState()).isEqualTo("queued");
        assertThat(store.read(candidate).jobState()).isEqualTo("done");
        assertThat(store.read(candidate).state()).isEqualTo("rejected");
        assertThat(reason(jdbc, candidate)).isEqualTo("duplicate");
        assertThat(jdbc.queryForObject("""
                select count(*) from app.duplicate_alert where criterion='photo' and priority_report_id=? and status='confirmed'
                """, Integer.class, retained)).isEqualTo(1);

        var revision = new ReadAdministrationReports(jdbc).revision();
        assertThat(duplicates.screenImported(candidate)).isEmpty();
        assertThat(new ReadAdministrationReports(jdbc).revision()).isEqualTo(revision);
        photo(jdbc, retained, "import-added", null);
        assertThat(duplicates.screenImported(retained)).containsExactly(candidate);
    }

    private static void assertTableDecisions(JdbcTemplate jdbc, UUID validated, UUID rejected, UUID unreadable) {
        var repository = mock(ReportRepository.class);
        var reports = List.of(reportRow(validated, "validated"), reportRow(rejected, "rejected"), reportRow(unreadable, "rejected"));
        when(repository.findAll(org.mockito.ArgumentMatchers.<Specification<Report>>any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(reports));
        var query = new ReadReportsQuery(repository, mock(AssigneeDirectory.class), jdbc, new ObjectMapper());
        assertThat(query.execute(0, 20, false, new ReadReportsQuery.ReportSearch(null, null, null, null, false)).reports())
                .satisfiesExactly(
                        row -> assertThat(row.work().finding()).isEqualTo("vat-without-normalization"),
                        row -> {
                            assertThat(row.work().finding()).isNull();
                            assertThat(row.work().rejectionReason()).isEqualTo("Facture déjà normalisée.");
                        },
                        row -> assertThat(row.work().rejectionReason()).isEqualTo(ValidationRules.UNREADABLE_MESSAGE));
    }

    private static Report reportRow(UUID id, String state) {
        var report = mock(Report.class);
        when(report.getId()).thenReturn(id);
        when(report.getValidationState()).thenReturn(state);
        return report;
    }

    private static UUID account(JdbcTemplate jdbc, String username, String role, boolean enabled) {
        var id = UUID.randomUUID();
        jdbc.update("""
                insert into app.user_account (id, username, password_hash, role, enabled, failed_attempts, created_at)
                values (?, ?, 'unused', ?, ?, 0, current_timestamp)
                """, id, username, role, enabled);
        return id;
    }

    private static String reason(JdbcTemplate jdbc,UUID id) {
        return jdbc.queryForObject("select screening_reason from app.report where id=?",String.class,id);
    }

    private static UUID report(JdbcTemplate jdbc,String reference,String seller,String nif,String quality,String fingerprint) {
        var id=UUID.randomUUID();
        jdbc.update("""
                insert into app.report(id,external_id,source,reference_code,reported_on,reported_at,title,description,imported_at)
                values(?,?,'test',?,current_date,current_timestamp,'Recette','Données synthétiques',now())
                """,id,reference,reference);
        var photo=photo(jdbc,id,fingerprint,quality);
        jdbc.update("""
                insert into app.report_assessment(report_id,job_state,photo_id,seller_name,seller_tax_id,document_number,document_date)
                values(?,'done',?,?,?,'TEST-FACTURE','2026-11-10')
                """,id,photo,seller,nif);
        if(nif!=null) {
            var reading=jdbc.queryForObject("select id from app.document_reading where document_reference=?",UUID.class,photo.toString());
            jdbc.update("insert into app.extracted_field(id,reading_id,name,value,present) values(?,?,'sellerTaxId',?,true)",UUID.randomUUID(),reading,nif);
        }
        return id;
    }

    private static UUID photo(JdbcTemplate jdbc,UUID report,String fingerprint,String quality) {
        var id=UUID.randomUUID();
        jdbc.update("insert into app.report_photo(id,report_id,external_id,content_type,content,fingerprint) values(?,?,?,'image/png',?,?)",
                id,report,id.toString(),new byte[]{1,2,3},fingerprint);
        jdbc.update("""
                insert into app.document_reading(id,document_reference,fingerprint,status,quality,schema_version,created_at)
                values(?,?,?, ?,?,'test',now())
                """,UUID.randomUUID(),id.toString(),fingerprint,quality==null?"FAILED":"READ",quality);
        return id;
    }
}
