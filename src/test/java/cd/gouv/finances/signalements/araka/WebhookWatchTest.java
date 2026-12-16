package cd.gouv.finances.signalements.araka;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "VALIDATION_JDBC_URL", matches = ".+")
class WebhookWatchTest {
    @Test void warnsOnceAfterThreeSeparateFailuresAndRecordsRecovery() throws Exception {
        var base = System.getenv("VALIDATION_JDBC_URL");
        var user = System.getenv("VALIDATION_DB_USER");
        var password = System.getenv("VALIDATION_DB_PASSWORD");
        var db = "health_" + UUID.randomUUID().toString().replace("-", "");
        try (var con = DriverManager.getConnection(base, user, password); var sql = con.createStatement()) {
            sql.execute("create database " + db);
            try {
                var url = base.substring(0, base.lastIndexOf('/') + 1) + db;
                Flyway.configure().dataSource(url, user, password).load().migrate();
                var ds = new DriverManagerDataSource(url, user, password);
                var jdbc = new JdbcTemplate(ds);
                var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
                var watch = new WebhookWatch(null, null, jdbc, tx, Clock.systemUTC());
                var now = Instant.now();
                for (int offset : new int[] {0, 10, 60, 120, 180}) {
                    String event = tx.execute(status -> watch.record(now.plusSeconds(offset), "http-502"));
                    assertThat(event).isEqualTo(offset == 120 ? "webhook-down" : null);
                }
                assertThat(jdbc.queryForObject("select failures from app.webhook_health", Integer.class)).isEqualTo(4);
                for (int offset : new int[] {240, 300}) {
                    String event = tx.execute(status -> watch.record(now.plusSeconds(offset), "ok"));
                    assertThat(event).isEqualTo(offset == 240 ? "webhook-up" : null);
                }
                assertThat(jdbc.queryForList("select action from app.audit_entry where action like 'webhook-%' order by recorded_at", String.class))
                        .containsExactly("webhook-down", "webhook-up");
                assertThat(jdbc.queryForObject("select count(*) from app.payment_transfer", Integer.class)).isZero();
            } finally { sql.execute("drop database " + db); }
        }
    }
}
