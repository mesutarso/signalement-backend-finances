package cd.gouv.finances.signalements.report.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cd.gouv.finances.signalements.access.Role;
import cd.gouv.finances.signalements.access.security.AccountUserDetails;
import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.araka.ArakaResult;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import cd.gouv.finances.signalements.report.prime.PrimeContext;
import cd.gouv.finances.signalements.report.prime.PrimeGuard;
import cd.gouv.finances.signalements.report.query.ReadAdministrationReports;
import cd.gouv.finances.signalements.report.rule.ActiveRule;
import cd.gouv.finances.signalements.report.validation.AssessmentEvidence;
import cd.gouv.finances.signalements.report.validation.AssessmentResolution;
import cd.gouv.finances.signalements.report.validation.ReviewAssessment;
import cd.gouv.finances.signalements.report.validation.AssessmentDecision;
import cd.gouv.finances.signalements.report.validation.AssessmentStore;
import cd.gouv.finances.signalements.report.validation.FixedRewards;
import cd.gouv.finances.signalements.report.validation.RewardPaymentGuard;
import cd.gouv.finances.signalements.report.validation.RewardSettings;
import java.net.URI;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "VALIDATION_JDBC_URL", matches = ".+")
class DirectRewardPaymentsTest {
    private final UUID actor = UUID.randomUUID();
    private final Clock clock = Clock.systemUTC();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private DeclarantRewards rewards;
    private PaymentTransfers transfers;
    private DirectRewardPayments payments;
    private AssessmentDecision decisions;

    @Test void directPaymentsAndReturns() throws Exception {
        var base = System.getenv("VALIDATION_JDBC_URL");
        var user = System.getenv("VALIDATION_DB_USER");
        var password = System.getenv("VALIDATION_DB_PASSWORD");
        var database = "direct_rewards_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(base, user, password); var statement = connection.createStatement()) {
            statement.execute("create database " + database);
            try {
                var url = base.substring(0, base.lastIndexOf('/') + 1) + database;
                var source = new DriverManagerDataSource(url, user, password);
                var flyway = Flyway.configure().dataSource(source).load();
                flyway.migrate();
                assertThat(flyway.info().applied()).anyMatch(m -> "58".equals(m.getVersion().getVersion()));
                assertThat(flyway.info().applied()).anyMatch(m -> "59".equals(m.getVersion().getVersion()));
                jdbc = new JdbcTemplate(source);
                tx = new TransactionTemplate(new JdbcTransactionManager(source));
                configure(false);
                exercise();
                partialPayments();
                searchDeclarants();
                groupedReceipt();
            } finally {
                statement.execute("drop database " + database);
            }
        }
    }

    private void configure(boolean sandbox) {
        var properties = new ArakaProperties(URI.create(sandbox ? "http://127.0.0.1" : "https://fixture.invalid"),
                "fixture", "fixture", sandbox ? ArakaProperties.Mode.SANDBOX : ArakaProperties.Mode.PRODUCTION, !sandbox);
        var registry = new BeneficiaryRegistry(jdbc, null, new ActiveRule(jdbc), clock);
        var sms = new PaymentSmsNotifications(jdbc, properties, null, null);
        transfers = new PaymentTransfers(jdbc, registry, new RewardPaymentGuard(jdbc, registry), new PrimeGuard(jdbc),
                properties, clock, sms, new PaymentLimits(jdbc, registry));
        rewards = new DeclarantRewards(jdbc, properties);
        var fixed = new FixedRewards(jdbc, new RewardSettings(jdbc, clock), clock);
        decisions = new AssessmentDecision(jdbc, new AssessmentStore(jdbc, new ObjectMapper(), null), null, fixed, clock);
        payments = new DirectRewardPayments(jdbc, rewards, registry, new PrimeContext(jdbc), transfers, decisions);
    }

    private void exercise() {
        var first = invoice("person", 5000);
        identify(first, "A-123", "FAC-007", "original");
        invoice("person", 7500);
        invoice("other", 4000);
        jdbc.update("insert into app.beneficiary_account values ('person','identity','proof',?,now())", actor);
        var page = rewards.list(0, "amount-desc", true, "");
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items().getLast().blocker()).isNull();
        var group = page.items().getFirst();
        assertThat(group.amount()).isEqualTo(12500);
        assertThat(group.validated()).isEqualTo(2);
        assertThat(group.due()).isEqualTo(2);
        assertThat(rewards.reports(first, 0).total()).isEqualTo(2);

        var overview = new ReadPaymentOverview(jdbc);
        var administration = new ReadAdministrationReports(jdbc);
        assertThat(overview.read(null, null, null, "ready", 0).totals().ready()).isEqualTo(16500);
        assertThat(administration.payments(0, first, "to-pay").total()).isOne();
        var third = invoice("person", 5000);
        assertThatThrownBy(() -> pay(group)).hasMessage("reward-group-stale");
        var fresh = group();
        jdbc.update("update app.rule_version set ceiling=15000 where active");
        assertThatThrownBy(() -> pay(fresh)).hasMessage("beneficiary-ceiling");
        jdbc.update("update app.rule_version set ceiling=1000000 where active");
        var receipt = pay(fresh);
        assertThatThrownBy(() -> pay(fresh)).hasMessage("reward-group-stale");
        assertThat(count("payment_transfer")).isOne();
        assertThat(count("prime_review")).isZero();
        assertThat(group().pending()).isEqualTo(3);
        assertThat(group().amount()).isZero();
        assertThatThrownBy(() -> PaymentHold.requireNoPending(jdbc, third)).hasMessage("payment-hold");
        var transfer = tx.execute(status -> transfers.claimSend(receipt.id()));
        assertThat(transfer.amount()).isEqualByComparingTo("17500");
        tx.executeWithoutResult(status -> transfers.submitted(receipt.id(), ArakaResult.unknown("network")));
        assertThat(group().pending()).isEqualTo(3);
        assertThat(count("payment_attempt")).isZero();
        var check = tx.execute(status -> transfers.claimCheck(receipt.id()));
        var success = new ArakaResult("paid", "approved", "fixture-receipt", false, true);
        tx.executeWithoutResult(status -> transfers.checked(check, success));
        tx.executeWithoutResult(status -> transfers.checked(check, success));
        assertThat(count("payment_attempt")).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(distinct reference_code) from app.payment_attempt", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("select confirmed_amount from app.payment_sms where kind='paid'", Long.class)).isEqualTo(17500);
        assertThat(jdbc.queryForObject("select body from app.payment_sms where kind='paid'", String.class))
                .isEqualTo("Récompenses FACNO\nVous avez reçu 17 500 FC pour 3 signalements validés. Merci et continuez à signaler!");
        assertThat(rewards.list(0,"recent",true, "").total()).isOne();
        assertThat(rewards.list(0,"recent",true, "").items()).noneMatch(g -> "person".equals(g.name()));
        assertThat(rewards.reports(first, 0).total()).isZero();
        assertThat(overview.read(null, null, null, "paid", 0).totals().paid()).isEqualTo(17500);
        assertThat(administration.payments(0, null, "paid").total()).isEqualTo(3);
        var journal = new ReadPaymentJournal(jdbc, null, null, null);
        for (var id : jdbc.queryForList("select prime_id from app.payment_statement_line", UUID.class)) {
            assertThat(journal.history("production", id)).hasSize(1);
        }

        // A second report, even one already validated by an older version, cannot
        // reuse the paid invoice. A new photo or a different reference alone is insufficient.
        var copy = invoice("person", 5000);
        identify(copy, "a123", "fac 007", "new-photo");
        var samePhoto = invoice("person", 5000);
        identify(samePhoto, "A123", "FAC-999", "original");
        var fixed = new FixedRewards(jdbc, new RewardSettings(jdbc, clock), clock);
        assertThat(fixed.alreadyRewarded(copy)).isTrue();
        assertThat(fixed.alreadyRewarded(samePhoto)).isTrue();
        assertThat(group().duplicates()).isEqualTo(2);
        assertThat(group().amount()).isZero();
        assertThatThrownBy(() -> pay(group())).hasMessage("reward-group-blocked");
        assertThat(count("payment_transfer")).isOne();
        var fourth = invoice("person", 6500);
        identify(fourth, "A123", "FAC-008", "separate");
        assertThat(fixed.alreadyRewarded(fourth)).isFalse();
        invoice("person", 5000);
        var unpaid = group();
        assertThat(unpaid.amount()).isEqualTo(11500);
        assertThat(administration.returnedInvoices(0, true).items()).isEmpty();
        jdbc.update("""
                insert into app.user_account(id,username,password_hash,role,enabled,failed_attempts,created_at)
                values (?, 'gestionnaire', 'fixture', 'PAYMASTER', true, 0, now())
                """, actor);
        tx.executeWithoutResult(status -> payments.returnForVerification(first,
                new DirectRewardPayments.Return(unpaid.version(), "Vérifier la facture"), actor));
        tx.executeWithoutResult(status -> decisions.apply(fourth, "automatic", null));
        var returned = administration.returnedInvoices(0, true);
        assertThat(returned.total()).isEqualTo(4);
        assertThat(returned.items()).allSatisfy(item -> {
            assertThat(item.reason()).isEqualTo("Vérifier la facture");
            assertThat(item.returnedBy()).isEqualTo("gestionnaire");
            assertThat(item.returnedAt()).isNotNull();
            assertThat(item.declarant()).isEqualTo("person");
        });
        assertThat(administration.returnedInvoices(0, false).items()).allMatch(item -> item.declarant() == null);
        assertThat(rewards.list(0,"recent",true, "").total()).isOne();
        assertThat(rewards.reports(first, 0).items()).filteredOn(r -> "doubt".equals(r.outcome())).hasSize(4)
                .allMatch(r -> "Vérifier la facture".equals(r.reason()));
        assertThat(jdbc.queryForObject("select count(*) from app.prime where status='withdrawn'", Integer.class)).isEqualTo(4);
        assertThat(count("payment_attempt")).isEqualTo(3);

        var registry = new BeneficiaryRegistry(jdbc, null, new ActiveRule(jdbc), clock);
        var review = new ReviewAssessment(jdbc, new AssessmentStore(jdbc, new ObjectMapper(), null),
                new AssessmentEvidence(jdbc), decisions, registry, clock, null, fixed);
        var queue = new cd.gouv.finances.signalements.report.validation.ReviewQueue(jdbc,
                new cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry(jdbc, null, null, java.time.Clock.systemUTC()));
        tx.executeWithoutResult(status -> queue.start(copy, true, actor));
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> queue.start(copy, false, UUID.randomUUID())))
                .hasMessage("queue-busy");
        tx.executeWithoutResult(status -> queue.start(fourth, true, actor));
        var agent = new AccountUserDetails(actor, "fixture", "", Role.AGENT, true, true);
        jdbc.update("update app.report_assessment set vat_charged='yes' where report_id in (?,?)", fourth, copy);
        var decision = new AssessmentResolution(1, "validate", "non-normalized");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> review.decide(copy, decision, agent)))
                .hasMessage("assessment-duplicate-review");
        assertThat(administration.returnedInvoices(0, true).total()).isEqualTo(4);
        tx.executeWithoutResult(status -> review.decide(fourth, decision, agent));
        assertThat(administration.returnedInvoices(0, true).total()).isEqualTo(3);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> review.decide(fourth, decision, agent))).hasMessage("stale");
        tx.executeWithoutResult(status -> review.decide(copy, new AssessmentResolution(1, "reject", "duplicate"), agent));
        assertThat(administration.returnedInvoices(0, true).items()).hasSize(2)
                .noneMatch(item -> item.reportId().equals(fourth) || item.reportId().equals(copy));
        assertThat(group().amount()).isEqualTo(6500);
        assertThat(group().validated()).isOne();
        configure(true);
        var trial = pay(group());
        tx.executeWithoutResult(status -> transfers.claimSend(trial.id()));
        tx.executeWithoutResult(status -> transfers.submitted(trial.id(), success));
        assertThat(group().tested()).isOne();
        assertThat(count("payment_attempt")).isEqualTo(3);
        configure(false);
        assertThat(group().amount()).isEqualTo(6500);
        var failed = pay(group());
        tx.executeWithoutResult(status -> transfers.claimSend(failed.id()));
        tx.executeWithoutResult(status -> transfers.submitted(failed.id(), ArakaResult.failed("declined")));
        assertThat(group().amount()).isEqualTo(6500);
        assertThat(pay(group()).id()).isNotEqualTo(failed.id());
    }

    private void partialPayments() {
        var first = invoice("partial", 5000);
        var second = invoice("partial", 7500);
        var last = invoice("partial", 10000);
        // Direct payments use the validated reporter without a second identity record.
        jdbc.update("update app.report set reporter_user_id='another' where id=?", first);
        assertThat(group("partial").blocker()).isNotNull();
        assertThatThrownBy(() -> pay(group("partial"))).hasMessage("reward-group-blocked");
        jdbc.update("update app.report set reporter_user_id='partial' where id=?", first);
        var initial = group("partial");
        assertThat(initial.blocker()).isNull();
        assertThat(initial.amounts()).containsExactly(5000,7500,10000);
        assertThat(initial.amount()).isEqualTo(22500);
        for (int invalid : new int[]{0,4}) {
            assertThatThrownBy(() -> tx.execute(status -> payments.pay(first,
                    new DirectRewardPayments.Order(initial.version(), "production", "mpesa", invalid), actor)))
                    .hasMessage("reward-group-stale");
        }
        var order = new DirectRewardPayments.Order(initial.version(), "production", "mpesa", 2);
        jdbc.update("update app.rule_version set ceiling=15000 where active");
        assertThatThrownBy(() -> pay(initial)).hasMessage("beneficiary-ceiling");
        var receipt = tx.execute(status -> payments.pay(first, order, actor));
        assertThatThrownBy(() -> tx.execute(status -> payments.pay(first, order, actor))).hasMessage("reward-group-stale");
        var transfer = tx.execute(status -> transfers.claimSend(receipt.id()));
        assertThat(transfer.amount()).isEqualByComparingTo("12500");
        assertThat(group("partial").pending()).isEqualTo(2);
        assertThat(group("partial").amount()).isEqualTo(10000);
        tx.executeWithoutResult(status -> transfers.submitted(receipt.id(),
                new ArakaResult("paid", "approved", "partial-one", false, true)));
        var remaining = group("partial");
        assertThat(remaining.validated()).isOne();
        assertThat(remaining.due()).isOne();
        assertThat(remaining.amount()).isEqualTo(10000);
        assertThat(rewards.reports(last, 0).items()).extracting(DeclarantRewards.Report::id).containsExactly(last);
        assertThat(jdbc.queryForList("select report_id from app.paid_reward where report_id in (?,?,?)",
                UUID.class, first, second, last)).containsExactlyInAnyOrder(first, second);
        assertThatThrownBy(() -> pay(remaining)).hasMessage("beneficiary-ceiling");
        jdbc.update("update app.rule_version set ceiling=22500 where active");
        var rest = pay(remaining);
        assertThat(tx.execute(status -> transfers.claimSend(rest.id()).amount()).intValueExact()).isEqualTo(10000);
        tx.executeWithoutResult(status -> transfers.submitted(rest.id(),
                new ArakaResult("paid", "approved", "partial-two", false, true)));
        assertThat(rewards.list(0, "recent", true, "").items()).noneMatch(g -> "partial".equals(g.name()));
        assertThat(rewards.reports(last, 0).total()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from app.beneficiary_account where declarant_id='partial'", Integer.class)).isZero();
        jdbc.update("insert into app.beneficiary_account values ('partial','common','proof',?,now()), ('other','common','proof',?,now())", actor, actor);
        assertThatThrownBy(() -> pay(group("other"))).hasMessage("beneficiary-ceiling");
    }

    private void searchDeclarants() {
        var id = invoice("search", 5000);
        invoice("search", 7500);
        jdbc.update("update app.report set reporter_name='ÉlodieMbuyi', reporter_phone='+243 82 123 45 67' where reporter_user_id='search'");
        jdbc.update("update app.prime set phone='+243 82 123 45 67' where declarant_id='search'");
        for (int i = 0; i < 21; i++) invoice("decoy" + i, 1000);
        assertThat(rewards.list(0, "recent", true, "").items()).noneMatch(g -> "ÉlodieMbuyi".equals(g.name()));
        var expected = rewards.list(0, "amount-desc", true, "").items().getFirst();
        assertThat(expected.amount()).isEqualTo(12500);
        for (var q : new String[]{"  ELODIE mbuyi ", "Élo", "buyi", "0821234567", "+243 82 123-45-67", "00243821234567", "123 45"}) {
            var result = rewards.list(12, "recent", true, q);
            assertThat(result.total()).as(q).isOne();
            assertThat(result.page()).isZero();
            assertThat(result.items()).containsExactly(expected);
        }
        assertThat(rewards.current(id, expected.version()).dueIds()).hasSize(2);
        assertThat(rewards.list(0, "recent", false, "mbuyi").total()).isZero();
        assertThat(rewards.list(0, "recent", false, "08212").items()).singleElement().satisfies(g -> assertThat(g.name()).isNull());
        assertThat(rewards.list(0, "recent", true, "%_").items()).isEmpty();
        assertThat(rewards.list(0, "recent", true, "partial").items()).isEmpty();
        assertThat(rewards.list(1, "recent", true, "decoy").items()).hasSize(1);
        assertThat(rewards.list(0, "recent", true, "+243810000001").total()).isEqualTo(23);
    }

    private void groupedReceipt() {
        invoice("receipt", 5000);
        invoice("receipt", 5000);
        invoice("receipt", 5000);
        var group = rewards.list(0, "recent", true, "receipt").items().getFirst();
        var order = new DirectRewardPayments.Order(group.version(), "production", "mpesa", 2);
        var receipt = tx.execute(status -> payments.pay(group.reportId(), order, actor));
        assertThat(tx.execute(status -> transfers.claimSend(receipt.id()).amount()).intValueExact()).isEqualTo(10000);
        assertThat(jdbc.queryForObject("select count(*) from app.payment_sms where transfer_id=?", Integer.class, receipt.id())).isZero();
        var confirmed = new ArakaResult("paid", "approved", "receipt-proof", false, true);
        tx.executeWithoutResult(status -> transfers.submitted(receipt.id(), confirmed));
        tx.executeWithoutResult(status -> transfers.submitted(receipt.id(), confirmed));
        assertThat(jdbc.queryForObject("select body from app.payment_sms where transfer_id=?", String.class, receipt.id()))
                .isEqualTo("Récompenses FACNO\nVous avez reçu 10 000 FC pour 2 signalements validés. Merci et continuez à signaler!");
    }

    private DeclarantRewards.Group group() {
        return group("person");
    }

    private DeclarantRewards.Group group(String name) {
        return rewards.list(0,"recent",true, "").items().stream().filter(g -> name.equals(g.name())).findFirst().orElseThrow();
    }

    private DirectRewardPayments.Receipt pay(DeclarantRewards.Group group) {
        return tx.execute(status -> payments.pay(group.reportId(),
                new DirectRewardPayments.Order(group.version(), rewards.environment(), "mpesa", null), actor));
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from app." + table, Integer.class);
    }

    private void identify(UUID report, String tax, String number, String fingerprint) {
        var photo = UUID.randomUUID();
        jdbc.update("""
                insert into app.report_photo(id,report_id,external_id,content_type,content,fingerprint)
                values (?,?,'image','image/jpeg',?,?)
                """, photo, report, new byte[] {1,2,3}, fingerprint);
        jdbc.update("""
                update app.report_assessment set photo_id=?, seller_tax_id=?, document_number=?, document_date=current_date
                where report_id=?
                """, photo, tax, number, report);
    }

    private UUID invoice(String person, int amount) {
        var report = UUID.randomUUID();
        jdbc.update("""
                insert into app.report(id,external_id,source,reference_code,reported_on,reported_at,reporter_user_id,
                    reporter_name,reporter_phone,imported_at,validation_state)
                values (?,?,'test',?,current_date,now(),?,?,'0810000001',now(),'validated')
                """, report, report.toString(), report.toString(), person, person);
        jdbc.update("insert into app.report_assessment(report_id,job_state) values (?,'done')", report);
        jdbc.update("""
                insert into app.prime(id,declarant_id,phone,rule_version,threshold,amount,status,actor_id,recorded_at,
                    updated_at,report_id,reward_setting_id)
                select gen_random_uuid(),?,'0810000001','fixed-reward',0,?,'proposed',?,now(),now(),?,id
                from app.reward_setting where active
                """, person, amount, actor, report);
        return report;
    }
}
