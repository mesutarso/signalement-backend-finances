package cd.gouv.finances.signalements.report.source;

public record SourcedPhoto(String externalId, String contentType, byte[] content, boolean alreadyStored,
                           byte[] heifOriginal, String failure) {

    public SourcedPhoto(String externalId, String contentType, byte[] content) {
        this(externalId, contentType, content, false, null, null);
    }

    public static SourcedPhoto failed(String uid, String reason) {
        return new SourcedPhoto(uid, "application/octet-stream", new byte[0], false, null, reason);
    }
}
