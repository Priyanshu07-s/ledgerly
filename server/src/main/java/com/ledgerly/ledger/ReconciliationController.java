package com.ledgerly.ledger;

import com.ledgerly.security.AuthenticatedClient;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin-only on-demand endpoint for ledger reconciliation (PRD L8).
 */
@RestController
@RequestMapping("/api/reconciliation")
public class ReconciliationController {

    private final ReconciliationService reconciliationService;

    public ReconciliationController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ReconciliationReport> runReconciliation(
        @AuthenticationPrincipal Jwt jwt,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(reconciliationService.reconcile(caller.clientId(), requestId));
    }
}
