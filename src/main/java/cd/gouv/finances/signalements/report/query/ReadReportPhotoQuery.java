package cd.gouv.finances.signalements.report.query;

import cd.gouv.finances.signalements.report.ReportRejected;
import cd.gouv.finances.signalements.report.dto.PhotoFile;
import cd.gouv.finances.signalements.report.repository.ReportPhotoRepository;
import cd.gouv.finances.signalements.report.source.HeifDecoder;
import cd.gouv.finances.signalements.report.source.InvoiceImage;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ReadReportPhotoQuery {

    private final ReportPhotoRepository reportPhotoRepository;

    @PreAuthorize("hasAuthority('report.read')")
    public PhotoFile execute(UUID reportId, UUID photoId) {
        var photo = reportPhotoRepository.findByReportAndId(reportId, photoId)
                .orElseThrow(() -> new ReportRejected("photo-absent", 404));
        var content = photo.getContent();
        if (photo.needsConversion()) {
            content = HeifDecoder.convert(photo.getExternalId(), content).content();
        }
        var type = InvoiceImage.type(content);
        if (type == null) throw new ReportRejected("photo-absent", 404);
        return new PhotoFile(type, content);
    }
}
