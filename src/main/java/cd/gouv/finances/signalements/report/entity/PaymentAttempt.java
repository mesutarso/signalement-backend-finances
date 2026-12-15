package cd.gouv.finances.signalements.report.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_attempt")
public class PaymentAttempt {

    @Id
    private UUID id;

    @Column(name = "statement_id", nullable = false)
    private UUID statementId;

    @Column(name = "line_id", nullable = false)
    private UUID lineId;

    @Column(nullable = false, length = 16)
    private String operator;

    @Column(nullable = false, length = 16)
    private String result;

    @Column(name = "reference_code", length = 80)
    private String referenceCode;

    @Column(length = 500)
    private String reason;

    @Column(name = "actor_id", nullable = false)
    private UUID actorId;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    protected PaymentAttempt() {
    }

}
