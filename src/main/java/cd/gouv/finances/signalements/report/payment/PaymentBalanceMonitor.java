package cd.gouv.finances.signalements.report.payment;

import cd.gouv.finances.signalements.araka.ArakaGateway;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentBalanceMonitor {
    public record Snapshot(BigDecimal available, BigDecimal reserved, String code, boolean low, Instant checkedAt) { }

    private final ArakaGateway gateway;
    private final Clock clock;
    private final BigDecimal minimum;
    private volatile Snapshot snapshot;

    public PaymentBalanceMonitor(ArakaGateway gateway, Clock clock,
            @Value("${app.payments.araka.low-balance-cdf:0}") BigDecimal minimum) {
        this.gateway = gateway;
        this.clock = clock;
        this.minimum = minimum;
    }

    public Snapshot current() { return snapshot; }

    @Scheduled(fixedDelayString = "${app.payments.araka.balance-delay:60000}")
    public void refresh() {
        var balance = gateway.balance();
        var low = minimum.signum() > 0 && balance.available() != null && balance.available().compareTo(minimum) < 0;
        snapshot = new Snapshot(balance.available(), balance.reserved(), balance.code(), low, clock.instant());
    }
}
