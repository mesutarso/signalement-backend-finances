package cd.gouv.finances.signalements.report.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cd.gouv.finances.signalements.araka.ArakaNotifications;
import cd.gouv.finances.signalements.araka.ArakaProperties;
import cd.gouv.finances.signalements.araka.ArakaResult;
import cd.gouv.finances.signalements.araka.ArakaWebhookProperties;
import cd.gouv.finances.signalements.report.prime.BeneficiaryRegistry;
import cd.gouv.finances.signalements.report.prime.PrimeGuard;
import cd.gouv.finances.signalements.report.validation.RewardPaymentGuard;
import cd.gouv.finances.signalements.sms.SmsResult;
import cd.gouv.finances.signalements.sms.UnikronProperties;
import cd.gouv.finances.signalements.sms.UnikronSmsGateway;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "VALIDATION_JDBC_URL", matches = ".+")
class PaymentNotificationWorkflowTest {
    private static final String SECRET = "local-araka-webhook-fixture";
    private static final String PHONE = "0810000001";
    private static final String WALLET = "243810000001";

    @Test void reconcilesSignedCallbacksAndQueuesOneSmsPerConfirmedGroupWithoutSendingAnotherPayout() throws Exception {
        var base = System.getenv("VALIDATION_JDBC_URL");
        var user = System.getenv("VALIDATION_DB_USER");
        var password = System.getenv("VALIDATION_DB_PASSWORD");
        var database = "payment_notifications_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(base, user, password); var statement = connection.createStatement()) {
            statement.execute("create database " + database);
        }
        try {
            var url = base.substring(0, base.lastIndexOf('/') + 1) + database;
            Flyway.configure().dataSource(url, user, password).load().migrate();
            exercise(new JdbcTemplate(new DriverManagerDataSource(url, user, password)));
        } finally {
            try (var connection = DriverManager.getConnection(base, user, password); var statement = connection.createStatement()) {
                statement.execute("drop database " + database);
            }
        }
    }

    private void exercise(JdbcTemplate jdbc) throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-12-15T11:00:00Z"), ZoneOffset.UTC);
        var production = new ArakaProperties(URI.create("https://fixture.invalid"), "fixture", "fixture", ArakaProperties.Mode.PRODUCTION, true);
        var smsGateway = mock(UnikronSmsGateway.class);
        when(smsGateway.sendPayment(eq(PHONE), anyString())).thenReturn(
                new SmsResult("accepted", "accepted", 200), new SmsResult("unavailable", "circuit-open", null),
                new SmsResult("accepted", "accepted", 200));
        var sms = new PaymentSmsNotifications(jdbc, production,
                new UnikronProperties("https://fixture.invalid/api/v2/sms/send", "", "fixture", "FACNO RDC", UnikronProperties.Mode.PRODUCTION),
                smsGateway);
        var inbox = new ArakaNotifications(new ArakaWebhookProperties(URI.create("https://fixture.invalid/notification"), SECRET),
                production, jdbc, new ObjectMapper(), clock);
        var registry = new BeneficiaryRegistry(jdbc, null, null, clock);
        var store = new PaymentTransfers(jdbc, registry, new RewardPaymentGuard(jdbc, registry), new PrimeGuard(jdbc), production, clock, sms, new PaymentLimits(jdbc, registry));
        var proxy = new ProxyFactory(store);
        proxy.setProxyTargetClass(true);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(new JdbcTransactionManager(jdbc.getDataSource()));
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(advice);
        var transfers = (PaymentTransfers) proxy.getProxy();
        var statement = UUID.randomUUID();
        var actor = UUID.randomUUID();
        var authorizer = UUID.randomUUID();
        jdbc.update("""
                insert into app.payment_statement(id,reference_code,status,prepared_by,prepared_at,controlled_at,visaed_at,authorized_at,authorized_by,due_on)
                values (?,'EP-RECIPE','authorized',?,now(),now(),now(),now(),?,current_date)
                """, statement, actor, authorizer);
        jdbc.update("insert into app.payout_number values (?,'fixture-declarant',?,'ready',?,now(),now())", UUID.randomUUID(), PHONE, actor);
        var first = seedLine(jdbc, statement, actor, "01", LocalDate.parse("2026-12-01"));
        var second = seedLine(jdbc, statement, actor, "02", LocalDate.parse("2026-12-07"));
        var third = seedLine(jdbc, statement, actor, "03", LocalDate.parse("2026-12-15"));

        sms.authorized(statement);
        sms.authorized(statement);
        assertThat(jdbc.queryForObject("select body from app.payment_sms where kind='ready'", String.class))
                .contains("3 fact. validées", "15000 CDF à verser");
        sms.deliver();
        assertThat(jdbc.queryForObject("select status from app.payment_sms where kind='ready'", String.class)).isEqualTo("accepted");

        var sent = transfers.reserveLine(statement, first, "mpesa", UUID.randomUUID(), actor).transfer();
        assertThat(transfers.claimSend(sent.id())).isNotNull();
        transfers.submitted(sent.id(), ArakaResult.unknown("network-uncertain"));
        assertThat(jdbc.queryForObject("select count(*) from app.payment_sms where kind='paid'", Integer.class)).isZero();
        var body = notification(sent.reference(), "TXN-FIRST", 5000);
        var nonce = UUID.randomUUID().toString().replace("-", "");
        var now = Long.toString(clock.instant().getEpochSecond());
        var probe = ("{\"probe\":\"" + nonce + "\"}").getBytes(StandardCharsets.UTF_8);
        var overlap = new ArakaWebhookProperties(null, "new-fixture-key", SECRET, clock.instant().plusSeconds(60));
        var rotating = new ArakaNotifications(overlap, production, jdbc, new ObjectMapper(), clock);
        assertThat(rotating.receive(probe, sign(probe), now, nonce)).isEqualTo(HttpStatus.NO_CONTENT);
        var expired = new ArakaNotifications(overlap, production, jdbc, new ObjectMapper(),
                Clock.offset(clock, java.time.Duration.ofSeconds(60)));
        assertThat(expired.receive(probe, sign(probe), now, nonce)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(inbox.receive(probe, "invalid", now, nonce)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(inbox.receive(probe, sign(probe), now, nonce)).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(inbox.due()).isEmpty();
        assertThat(inbox.receive(body, "invalid", now, nonce)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(inbox.receive(body, sign(body), Long.toString(clock.instant().getEpochSecond() - 301), nonce))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(inbox.receive(body, sign(body), now, nonce)).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(inbox.receive(body, sign(body), now, nonce)).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(inbox.receive(body, sign(body), now, UUID.randomUUID().toString().replace("-", ""))).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(inbox.due()).hasSize(1);
        var event = inbox.due().getFirst();
        transfers.applyNotification(event, inbox);
        transfers.applyNotification(event, inbox);
        assertThat(inbox.due()).isEmpty();
        assertThat(transfers.read(sent.id()).state()).isEqualTo("paid");

        var refused = transfers.reserveLine(statement, second, "mpesa", UUID.randomUUID(), actor).transfer();
        assertThat(transfers.claimSend(refused.id())).isNotNull();
        transfers.submitted(refused.id(), new ArakaResult("failed", "declined", "TXN-REFUSED", false));
        assertThat(transfers.read(refused.id()).state()).isEqualTo("failed");

        var disputed = transfers.reserveLine(statement, third, "mpesa", UUID.randomUUID(), actor).transfer();
        assertThat(transfers.claimSend(disputed.id())).isNotNull();
        var mismatch = notification(disputed.reference(), "TXN-DISPUTED", 5004);
        inbox.receive(mismatch, sign(mismatch), now, UUID.randomUUID().toString().replace("-", ""));
        transfers.applyNotification(inbox.due().getFirst(), inbox);
        assertThat(transfers.read(disputed.id()).code()).isEqualTo("proof-mismatch");
        assertThat(jdbc.queryForObject("select count(*) from app.payment_attempt", Integer.class)).isEqualTo(1);
        var receipt = "FACNO RDC : Vous avez reçu 5 000 FC pour 1 signalement validé de factures non normalisées "
                + "(5 000 FC par signalement validé). Merci pour votre vigilance !";
        assertThat(jdbc.queryForObject("select body from app.payment_sms where kind='paid'", String.class)).isEqualTo(receipt);

        jdbc.update("update app.payment_sms set available_at=now() where kind='paid'");
        sms.deliver();
        assertThat(jdbc.queryForObject("select status from app.payment_sms where kind='paid'", String.class)).isEqualTo("queued");
        jdbc.update("update app.payment_sms set available_at=now() where kind='paid'");
        sms.deliver();
        sms.deliver();
        assertThat(jdbc.queryForObject("select status from app.payment_sms where kind='paid'", String.class)).isEqualTo("accepted");
        assertThat(jdbc.queryForObject("select count(*) from app.payment_transfer", Integer.class)).isEqualTo(3);
        verify(smsGateway, times(3)).sendPayment(eq(PHONE), anyString());
        verify(smsGateway, times(2)).sendPayment(PHONE, receipt);

        // A second transfer on the same statement has its own receipt, even at the same amount.
        var retry = transfers.reserveLine(statement, second, "mpesa", UUID.randomUUID(), actor).transfer();
        assertThat(transfers.claimSend(retry.id())).isNotNull();
        transfers.submitted(retry.id(), new ArakaResult("paid", "approved", "TXN-SECOND", false, true));
        assertThat(jdbc.queryForList("select body from app.payment_sms where kind='paid'", String.class))
                .containsExactly(receipt, receipt);
    }

    private static UUID seedLine(JdbcTemplate jdbc, UUID statement, UUID actor, String suffix, LocalDate date) {
        var report = UUID.randomUUID();
        var prime = UUID.randomUUID();
        var line = UUID.randomUUID();
        var reference = "PAY-RECIPE-" + suffix;
        jdbc.update("""
                insert into app.report(id,external_id,source,reference_code,reported_on,reported_at,title,description,reporter_phone,imported_at,validation_state)
                values (?,?,'test',?,?,now(),'Recette','Synthétique',?,now(),'validated')
                """, report, reference, reference, date, PHONE);
        jdbc.update("""
                insert into app.prime(id,declarant_id,phone,rule_version,threshold,amount,status,actor_id,recorded_at,updated_at,report_id,reward_setting_id)
                values (?,'fixture-declarant',?,'fixed-reward',0,5000,'approved',?,now(),now(),?,'50002026-1112-4000-8000-000000000001')
                """, prime, PHONE, actor, report);
        jdbc.update("insert into app.payment_statement_line values (?,?,?,0,5000,?,false)", line, statement, prime, PHONE);
        return line;
    }

    private static byte[] notification(String reference, String systemId, int amount) {
        return """
                {"responseCode":"200","data":{"externalReference":"%s","systemReference":"%s","statusName":"Approved",
                 "amount":%d,"currency":"CDF","additionalInformation":{"walletId":"%s","provider":"MPESA"}}}
                """.formatted(reference, systemId, amount, WALLET).getBytes(StandardCharsets.UTF_8);
    }

    private static String sign(byte[] body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(body));
    }
}
