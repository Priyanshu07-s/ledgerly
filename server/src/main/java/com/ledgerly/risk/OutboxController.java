package com.ledgerly.risk;

import com.ledgerly.security.AuthenticatedClient;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Admin-only REST endpoints for inspecting FAILED outbox events and triggering audited requeues.
 */
@RestController
@RequestMapping("/api/outbox")
public class OutboxController {

    private final OutboxAdminService outboxAdminService;

    public OutboxController(OutboxAdminService outboxAdminService) {
        this.outboxAdminService = outboxAdminService;
    }

    @GetMapping("/failed")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<OutboxEventResult>> listFailedEvents() {
        return ResponseEntity.ok(outboxAdminService.listFailedEvents());
    }

    @PostMapping("/{id}/requeue")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<OutboxEventResult> requeueFailedEvent(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(outboxAdminService.requeueFailedEvent(id, caller.clientId(), requestId));
    }
}
