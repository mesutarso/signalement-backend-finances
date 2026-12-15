package cd.gouv.finances.signalements.report.repository;

import cd.gouv.finances.signalements.report.entity.PhotoRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PhotoRequestRepository extends JpaRepository<PhotoRequest, UUID> {

    List<PhotoRequest> findByReportIdOrderByCreatedAtDesc(UUID reportId);
}
