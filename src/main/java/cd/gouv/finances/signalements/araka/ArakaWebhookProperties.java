package cd.gouv.finances.signalements.araka;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.payments.araka.webhook")
public record ArakaWebhookProperties(URI url, String secret) {
    public boolean enabled() { return secret != null && !secret.isBlank(); }

    public URI callbackUrl() {
        if (!enabled() || url == null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getUserInfo() != null || url.getQuery() != null || url.getFragment() != null) return null;
        return url;
    }

    @Override public String toString() { return "ArakaWebhookProperties[configured=" + enabled() + "]"; }
}
