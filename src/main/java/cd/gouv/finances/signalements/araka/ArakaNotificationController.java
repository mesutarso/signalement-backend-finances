package cd.gouv.finances.signalements.araka;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
class ArakaNotificationController {
    private final ArakaNotifications notifications;

    @PostMapping(path = ArakaNotifications.PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> receive(HttpServletRequest request) throws IOException {
        return ResponseEntity.status(notifications.receive(request.getInputStream().readNBytes(ArakaNotifications.MAX_BYTES + 1),
                request.getHeader("X-API-Signature"), request.getHeader("X-API-Timestamp"), request.getHeader("X-API-Nonce"))).build();
    }
}
