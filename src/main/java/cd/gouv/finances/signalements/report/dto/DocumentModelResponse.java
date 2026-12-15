package cd.gouv.finances.signalements.report.dto;

import java.time.Instant;
import java.util.List;

public record DocumentModelResponse(List<Item> models, int smsLimit, int referenceLength, SmsStatus sms) {

    public record SmsStatus(boolean production, boolean configured, String apiVersion) { }

    public record Item(String kind, String body, Instant recordedAt) {
    }
}
