package cd.gouv.finances.signalements.report.payment;

import static org.assertj.core.api.Assertions.*;
import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.araka.ArakaResult;
import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import cd.gouv.finances.signalements.report.prime.PrimeGuard;
import cd.gouv.finances.signalements.report.prime.ReadRewardsQuery;
import cd.gouv.finances.signalements.report.validation.RewardPaymentGuard;
import java.net.URI;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

@EnabledIfEnvironmentVariable(named="VALIDATION_JDBC_URL", matches=".+")
class PaymentTransfersMigrationTest {
    @Test void preservesExistingRowsAndSerializesClaimsRecoveryAndFinancialConfirmation() throws Exception {
        var base=System.getenv("VALIDATION_JDBC_URL");var user=System.getenv("VALIDATION_DB_USER");var password=System.getenv("VALIDATION_DB_PASSWORD");
        var db="araka_migration_"+UUID.randomUUID().toString().replace("-","");
        try(var c=DriverManager.getConnection(base,user,password);var s=c.createStatement()){s.execute("create database "+db);}
        var url=base.substring(0,base.lastIndexOf('/')+1)+db;
        var ds=new DriverManagerDataSource(url,user,password);var jdbc=new JdbcTemplate(ds);
        Flyway.configure().dataSource(url,user,password).target("45").load().migrate();
        var report=UUID.randomUUID();var prime=UUID.randomUUID();var statement=UUID.randomUUID();var line=UUID.randomUUID();var actor=UUID.randomUUID();
        seed(jdbc,report,prime,statement,line,actor);
        Flyway.configure().dataSource(url,user,password).target("53").load().migrate();
        var legacy = UUID.randomUUID();
        jdbc.update("""
                insert into app.payment_transfer
                    (id, request_id, environment, reference, provider, wallet, amount, state, code, actor_id, started_at, updated_at)
                values (?, ?, 'sandbox', 'FCLEGACY', 'MPESA', '+243810000001', 5000, 'submitting', 'submitting', ?,
                        now() - interval '5 minutes', now() - interval '5 minutes')
                """, legacy, UUID.randomUUID(), actor);
        var migration=Flyway.configure().dataSource(url,user,password).load();migration.migrate();migration.validate();
        assertThat(jdbc.queryForObject("select count(*) from app.payment_attempt where reference_code like 'SIM-%'",Integer.class)).isEqualTo(1);
        assertThat(new PrimeGuard(jdbc).paid(prime)).isFalse();
        var registry=new BeneficiaryRegistry(jdbc,null,null,Clock.systemUTC());
        var sandbox=store(jdbc,registry,new ArakaProperties(URI.create("https://"+ArakaProperties.SANDBOX_HOST),"fixture","fixture",null,false));
        assertThat(sandbox.read(legacy).state()).isEqualTo("submitting");
        assertThat(sandbox.claimSend(legacy)).isNull();
        assertThat(sandbox.claimCheck(legacy).lease()).isNotNull();
        var request=UUID.randomUUID();
        try(var pool=Executors.newFixedThreadPool(2)) {
            var results=pool.<PaymentTransfers.Claim>invokeAll(List.of(
                    ()->sandbox.reserveTest("0810000001","mpesa",request,actor),
                    ()->sandbox.reserveTest("+243810000001","mpesa",request,actor)));
            assertThat(results.stream().map(f->{try{return f.get();}catch(Exception e){throw new RuntimeException(e);}}).filter(PaymentTransfers.Claim::created)).hasSize(1);
        }
        var test=sandbox.recent().getFirst();
        assertThat(test.reference()).hasSize(20);
        assertThat(test.state()).isEqualTo("queued");
        assertThat(sandbox.claimCheck(test.id()).lease()).isNull();
        assertThat(sandbox.sendDue()).contains(test.id());
        var resumed = store(jdbc, registry, new ArakaProperties(
                URI.create("https://" + ArakaProperties.SANDBOX_HOST), "fixture", "fixture", null, false));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var sendClaims = pool.invokeAll(List.<java.util.concurrent.Callable<PaymentTransfers.Transfer>>of(
                    () -> sandbox.claimSend(test.id()), () -> resumed.claimSend(test.id())));
            assertThat(java.util.stream.Stream.of(sendClaims.get(0).get(), sendClaims.get(1).get())
                    .filter(java.util.Objects::nonNull)).singleElement()
                    .satisfies(transfer -> assertThat(transfer.reference()).isEqualTo(test.reference()));
        }
        sandbox.submitted(test.id(),new ArakaResult("paid","approved","T-SANDBOX",false));
        var duplicate = sandbox.reserveTest("0810000001", "mpesa", UUID.randomUUID(), actor).transfer();
        assertThat(sandbox.claimSend(duplicate.id())).isNotNull();
        var reused = sandbox.submitted(duplicate.id(), new ArakaResult("paid", "approved", "T-SANDBOX", false, true));
        assertThat(reused.state()).isEqualTo("unknown");
        assertThat(reused.code()).isEqualTo("provider-transaction-reused");
        assertThat(new PrimeGuard(jdbc).paid(prime)).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from app.payment_attempt",Integer.class)).isEqualTo(1);
        assertThatThrownBy(()->sandbox.reserveTest("0827243119","mpesa",UUID.randomUUID(),actor)).isInstanceOf(ReportRejected.class);

        var properties = new ArakaProperties(URI.create("https://fixture.example.invalid"), "fixture", "fixture",
                ArakaProperties.Mode.PRODUCTION, true);
        var production = store(jdbc, registry, properties);
        var rewards = new ReadRewardsQuery(jdbc, properties);
        var journal = new ReadPaymentJournal(jdbc, properties, org.mockito.Mockito.mock(PaymentBalanceMonitor.class), new PaymentLimits(jdbc, registry));
        assertThat(journal.read("sandbox", null, 0).entries().total()).isZero();
        var overview = new ReadPaymentOverview(jdbc);
        var initial = overview.read(null, null, "standard", "ready", 0);
        assertThat(initial.totals()).isEqualTo(new ReadPaymentOverview.Totals(0, 5000, 5000, 0, 0, 0));
        assertThat(initial.entries().items()).extracting(ReadPaymentOverview.Entry::id).containsExactly(prime);
        assertThat(overview.read(null, null, "exception", "outstanding", 0).entries().total()).isZero();
        assertThat(overview.read(java.time.LocalDate.now().plusDays(7), null, null, "outstanding", 0).entries().total()).isZero();
        var firstOrder = new PaymentTransfers.RewardOrder(line, null, "production", "mpesa");
        assertThat(rewards.execute(0, actor, true).items().getFirst().payment().state()).isEqualTo("ready");
        assertThatThrownBy(() -> production.reserveReward(UUID.randomUUID(), firstOrder, actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-line"));
        assertThatThrownBy(() -> production.reserveReward(prime, new PaymentTransfers.RewardOrder(line, null, "sandbox", "mpesa"), actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-environment"));
        var authorizer = jdbc.queryForObject("select authorized_by from app.payment_statement where id = ?", UUID.class, statement);
        assertThatThrownBy(() -> production.reserveReward(prime, firstOrder, authorizer))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-separation"));

        assertThatThrownBy(() -> production.reserveSelection(UUID.randomUUID(), List.of(
                new PaymentTransfers.Selection(prime, firstOrder),
                new PaymentTransfers.Selection(UUID.randomUUID(), firstOrder)), actor)).isInstanceOf(ReportRejected.class);
        var limits = new PaymentLimits(jdbc, registry);
        assertThat(limits.budget().committed()).isZero();
        assertThat(limits.budget().daily()).isEqualTo(5000000);
        var tooLarge = List.of(new PaymentTransfers.Selection(prime, firstOrder));
        jdbc.update("update app.payment_limits set batch=4999");
        assertThatThrownBy(() -> production.reserveSelection(UUID.randomUUID(), tooLarge, actor))
                .isInstanceOfSatisfying(ReportRejected.class, e -> assertThat(e.code()).isEqualTo("payment-batch-limit"));
        assertThat(limits.budget().committed()).isZero();
        jdbc.update("update app.payment_limits set daily=5000000, batch=5000000");
        assertThat(journal.health().stale()).isTrue();
        var batch = UUID.randomUUID();
        var selection = List.of(new PaymentTransfers.Selection(prime, firstOrder));
        PaymentTransfers.Claim first;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.<java.util.concurrent.Callable<PaymentTransfers.Claim>>of(
                    () -> production.reserveSelection(batch, selection, actor).getFirst(),
                    () -> production.reserveSelection(batch, selection, actor).getFirst()));
            var left = results.get(0).get();
            var right = results.get(1).get();
            assertThat(left.transfer().reference()).isEqualTo(right.transfer().reference());
            assertThat(left.created()).isNotEqualTo(right.created());
            first = left.created() ? left : right;
        }
        jdbc.update("update app.payment_transfer set started_at=now()-interval '2 days' where id=?", first.transfer().id());
        assertThat(limits.budget().committed()).isEqualByComparingTo(first.transfer().amount());
        assertThat(journal.batch("production", batch)).extracting(ReadPaymentJournal.Entry::id)
                .containsExactly(first.transfer().id());
        assertThat(journal.batch("sandbox", batch)).isEmpty();
        assertThatThrownBy(() -> production.reserveSelection(UUID.randomUUID(), selection, actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-request-conflict"));
        assertThat(overview.read(null, null, null, "pending", 0).totals().pending()).isEqualTo(5000);
        assertThat(production.claimSend(first.transfer().id()).state()).isEqualTo("submitting");
        assertThat(limits.budget().committed()).isEqualByComparingTo(first.transfer().amount());
        production.submitted(first.transfer().id(), ArakaResult.failed("declined"));
        assertThat(limits.budget().committed()).isZero();
        assertThat(journal.read(null, "failed", 0).counts().failed()).isEqualTo(1);
        assertThat(journal.read(null, "failed", 0).entries().items()).singleElement()
                .satisfies(entry -> assertThat(entry.retryable()).isTrue());
        var failed = rewards.execute(0, actor, true).items().getFirst().payment();
        assertThat(failed.state()).isEqualTo("failed");
        assertThat(failed.transferId()).isEqualTo(first.transfer().id());
        assertThat(production.reserveReward(prime, firstOrder, actor).created()).isFalse();
        assertThatThrownBy(() -> production.reserveReward(prime, new PaymentTransfers.RewardOrder(line, null, "production", "orange"), actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-request-conflict"));
        assertThatThrownBy(() -> production.reserveReward(prime,
                new PaymentTransfers.RewardOrder(line, UUID.randomUUID(), "production", "mpesa"), actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-transfer-stale"));

        var retry = new PaymentTransfers.RewardOrder(line, failed.transferId(), "production", "mpesa");
        var claim = production.reserveFailed(first.transfer().id(), actor);
        assertThat(claim.created()).isTrue();
        assertThat(claim.transfer().reference()).isNotEqualTo(first.transfer().reference());
        assertThatThrownBy(()->production.reserveLine(statement,line,"mpesa",UUID.randomUUID(),actor)).isInstanceOf(ReportRejected.class);
        assertThatThrownBy(()->PaymentHold.requireNoPending(jdbc,report)).isInstanceOf(ReportRejected.class);
        assertThat(production.claimSend(claim.transfer().id())).isNotNull();
        production.submitted(claim.transfer().id(), ArakaResult.deferred("busy"));
        assertThat(production.read(claim.transfer().id()).state()).isEqualTo("queued");
        assertThat(production.claimSend(claim.transfer().id())).isNull();
        jdbc.update("update app.payment_transfer set next_check_at = now() where id = ?", claim.transfer().id());
        assertThat(production.claimSend(claim.transfer().id()).reference()).isEqualTo(claim.transfer().reference());
        production.submitted(claim.transfer().id(),ArakaResult.unknown("network-uncertain"));
        assertThat(journal.read(null, "failed", 0).entries().total()).isZero();
        assertThat(journal.read(null, null, 0).counts().unknown()).isEqualTo(1);
        assertThat(overview.read(null, null, null, "uncertain", 0).totals().uncertain()).isEqualTo(5000);
        assertThat(production.reserveFailed(first.transfer().id(), actor).created()).isFalse();
        assertThatThrownBy(() -> production.reserveFailed(claim.transfer().id(), actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-retry-not-failed"));
        assertThat(production.reserveReward(prime, retry, actor).transfer().state()).isEqualTo("unknown");
        assertThatThrownBy(() -> production.reserveReward(prime,
                new PaymentTransfers.RewardOrder(line, claim.transfer().id(), "production", "mpesa"), actor))
                .isInstanceOfSatisfying(ReportRejected.class, error -> assertThat(error.code()).isEqualTo("payment-transfer-busy"));
        assertThat(rewards.execute(0, actor, true).items().getFirst().payment().state()).isEqualTo("unknown");
        var old=production.claimCheck(claim.transfer().id());
        assertThat(old.lease()).isNotNull();
        assertThat(production.claimCheck(claim.transfer().id()).lease()).isNull();
        jdbc.update("update app.payment_transfer set lease_until=now()-interval '1 second' where id=?",claim.transfer().id());
        var current=production.claimCheck(claim.transfer().id());
        production.checked(old,new ArakaResult("paid","approved","STALE",false));
        assertThat(production.read(claim.transfer().id()).state()).isEqualTo("unknown");
        production.checked(current, new ArakaResult("paid", "approved", "T-LIVE-FIXTURE", false));
        assertThat(production.read(claim.transfer().id()).code()).isEqualTo("proof-incomplete");
        assertThat(new PrimeGuard(jdbc).paid(prime)).isFalse();
        production.checked(production.claimCheck(claim.transfer().id()), ArakaResult.failed("declined"));
        assertThat(production.read(claim.transfer().id()).code()).isEqualTo("proof-incomplete");
        assertThat(production.sendDue()).doesNotContain(claim.transfer().id());
        var approved=new ArakaResult("paid","approved","T-LIVE-FIXTURE",false,true);
        var confirmation = production.claimCheck(claim.transfer().id());
        production.checked(confirmation,approved);production.checked(confirmation,approved);
        assertThat(jdbc.queryForObject("select proof_confirmed_at is not null from app.payment_transfer where id = ?",
                Boolean.class, claim.transfer().id())).isTrue();
        assertThat(new PrimeGuard(jdbc).paid(prime)).isTrue();
        assertThat(journal.read(null, null, 0).counts().paid()).isEqualTo(1);
        assertThat(overview.read(null, null, null, "paid", 0).totals())
                .isEqualTo(new ReadPaymentOverview.Totals(5000, 0, 0, 0, 0, 0));
        assertThat(limits.budget().committed()).isEqualByComparingTo("5000");
        jdbc.update("""
                update app.payment_transfer set dispatched_at=date_trunc('day',now(),'Africa/Kinshasa')-interval '1 second'
                where id=?
                """, claim.transfer().id());
        assertThat(limits.budget().committed()).isZero();
        assertThat(journal.history("production", prime)).extracting(ReadPaymentJournal.Entry::state)
                .containsExactly("paid", "failed");
        assertThat(rewards.execute(0, actor, true).items().getFirst().payment().state()).isEqualTo("paid");
        assertThat(jdbc.queryForObject("select count(*) from app.payment_attempt where reference_code not like 'SIM-%'",Integer.class)).isEqualTo(1);
        PaymentHold.requireNoPending(jdbc,report);

        var interrupted=sandbox.reserveTest("0840000001","orange",UUID.randomUUID(),actor).transfer();
        assertThat(sandbox.claimSend(interrupted.id())).isNotNull();
        jdbc.update("update app.payment_transfer set updated_at=now()-interval '2 minutes' where id=?",interrupted.id());
        assertThat(sandbox.sendDue()).doesNotContain(interrupted.id());
        var recovery=sandbox.claimCheck(interrupted.id());
        assertThat(recovery.lease()).isNotNull();
        sandbox.checked(recovery,new ArakaResult("failed","declined","T-DECLINED",false));
        sandbox.submitted(interrupted.id(),approved);
        assertThat(sandbox.read(interrupted.id()).state()).isEqualTo("failed");
    }

    private static PaymentTransfers store(JdbcTemplate jdbc,BeneficiaryRegistry registry,ArakaProperties properties) {
        var target = new PaymentTransfers(jdbc, registry, new RewardPaymentGuard(jdbc, registry), new PrimeGuard(jdbc),
                properties, Clock.systemUTC(), org.mockito.Mockito.mock(PaymentSmsNotifications.class), new PaymentLimits(jdbc, registry));
        var proxy=new ProxyFactory(target);proxy.setProxyTargetClass(true);
        var advice=new TransactionInterceptor();advice.setTransactionManager(new JdbcTransactionManager(jdbc.getDataSource()));
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());proxy.addAdvice(advice);
        return (PaymentTransfers)proxy.getProxy();
    }

    private static void seed(JdbcTemplate j,UUID report,UUID prime,UUID statement,UUID line,UUID actor) {
        j.update("insert into app.report(id,external_id,source,reference_code,reported_on,reported_at,title,description,reporter_phone,imported_at,validation_state) values (?,'ARAKA','test','ARAKA',current_date,now(),'Recette','Synthétique','0810000001',now(),'validated')",report);
        j.update("insert into app.prime(id,declarant_id,phone,rule_version,threshold,amount,status,actor_id,recorded_at,updated_at,report_id,reward_setting_id) values (?,'araka-person','0810000001','fixed-reward',0,5000,'approved',?,now(),now(),?,'50002026-1112-4000-8000-000000000001')",prime,actor,report);
        j.update("insert into app.payout_number values (?,'araka-person','0810000001','ready',?,now(),now())",UUID.randomUUID(),actor);
        j.update("insert into app.payment_statement(id,reference_code,status,prepared_by,prepared_at,controlled_at,visaed_at,authorized_at,authorized_by,due_on) values (?,'EP-TEST','authorized',?,now(),now(),now(),now(),?,current_date)",statement,actor,UUID.randomUUID());
        j.update("insert into app.payment_statement_line values (?,?,?,0,5000,'0810000001',false)",line,statement,prime);
        j.update("insert into app.payment_attempt(id,statement_id,line_id,operator,result,reference_code,actor_id,recorded_at) values (?,?,?,'m-pesa','paid','SIM-MPESA-000001',?,now())",UUID.randomUUID(),statement,line,actor);
    }
}
