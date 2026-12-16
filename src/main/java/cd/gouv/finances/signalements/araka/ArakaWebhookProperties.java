package cd.gouv.finances.signalements.araka;

import java.net.URI;
import java.time.Instant;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.payments.araka.webhook")
public record ArakaWebhookProperties(URI url, String secret, String previousSecret, Instant previousUntil) {
    @ConstructorBinding
    public ArakaWebhookProperties {
        if (previousSecret != null && !previousSecret.isBlank()
                && (previousUntil == null || previousUntil.isAfter(Instant.now().plusSeconds(86400)))) {
            throw new IllegalArgumentException("Webhook rotation requires an expiry within 24 hours");
        }
    }

    public ArakaWebhookProperties(URI url, String secret) { this(url, secret, null, null); }

    boolean rotationActive(Instant now) {
        return previousSecret != null && !previousSecret.isBlank() && previousUntil != null && now.isBefore(previousUntil);
    }

    public boolean enabled() { return secret != null && !secret.isBlank(); }

    public URI callbackUrl() {
        if (!enabled() || url == null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getUserInfo() != null || url.getQuery() != null || url.getFragment() != null) return null;
        return url;
    }

    @Override public String toString() { return "ArakaWebhookProperties[configured=" + enabled() + "]"; }
}
