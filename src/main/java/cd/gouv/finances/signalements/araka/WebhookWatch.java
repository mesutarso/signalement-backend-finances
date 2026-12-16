package cd.gouv.finances.signalements.araka;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Slf4j
public class WebhookWatch {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ArakaProperties araka;
    private final ArakaWebhookProperties webhook;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    public WebhookWatch(ArakaProperties araka, ArakaWebhookProperties webhook, JdbcTemplate jdbc,
            TransactionTemplate tx, Clock clock) {
        this.araka = araka;
        this.webhook = webhook;
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
    }

    @Scheduled(initialDelay = 20000, fixedDelay = 60000)
    public void check() {
        if (araka.sandbox() || !araka.liveEnabled()) return;
        var start = clock.instant();
        var code = probe();
        var change = tx.execute(status -> record(start, code));
        if (change == null) return;
        log.warn("Araka webhook: {}", change);
    }

    String probe() {
        var url = webhook.callbackUrl();
        if (url == null) return "not-configured";
        var nonce = UUID.randomUUID().toString().replace("-", "");
        try {
            var bytes = ("{\"probe\":\"" + nonce + "\"}").getBytes(StandardCharsets.UTF_8);
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhook.secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .header("X-API-Signature", Base64.getEncoder().encodeToString(mac.doFinal(bytes)))
                    .header("X-API-Nonce", nonce)
                    .header("X-API-Timestamp", Long.toString(clock.instant().getEpochSecond()))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 204 ? "ok" : "http-" + response.statusCode();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } catch (IOException | GeneralSecurityException | IllegalArgumentException failure) {
            return "unreachable";
        }
    }

    // Row lock serializes observations from overlapping deployments.
    String record(Instant checked, String code) {
        var previous = jdbc.queryForObject("""
                select failures, checked_at, interrupted_at from app.webhook_health where name='araka' for update
                """, (r,n) -> new Status(r.getInt(1), r.getTimestamp(2) == null ? null : r.getTimestamp(2).toInstant(),
                        r.getTimestamp(3) == null ? null : r.getTimestamp(3).toInstant()));
        if (previous.checkedAt() != null && previous.checkedAt().plusSeconds(45).isAfter(checked)) return null;
        boolean ok = "ok".equals(code);
        int count = ok ? 0 : previous.failures() + 1;
        boolean wasDown = previous.interruptedAt() != null;
        boolean down = count >= 3;
        var stamp = java.sql.Timestamp.from(checked);
        jdbc.update("""
                update app.webhook_health set checked_at=?, failures=?, check_code=?,
                    last_success=case when ? then ? else last_success end,
                    interrupted_at=case when ? then coalesce(interrupted_at, ?) else null end where name='araka'
                """, stamp, count, code, ok, stamp, down, stamp);
        if (wasDown == down) return null;
        var action = down ? "webhook-down" : "webhook-up";
        jdbc.update("""
                insert into app.audit_entry(id,action,object_type,object_id,result,recorded_at,details)
                values (?,?,'payment','araka','allowed',?,?)
                """, UUID.randomUUID(), action, stamp, code);
        return action;
    }

    private record Status(int failures, Instant checkedAt, Instant interruptedAt) { }
}
