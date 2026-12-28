package com.ledgerly.ledger;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * On-demand endpoint for ledger reconciliation (PRD L8).
 */
@RestController
@RequestMapping("/api/reconciliation")
public class ReconciliationController {

    private static final String DEFAULT_ACTOR = "reconciliation-api";

    private final ReconciliationService reconciliationService;

    public ReconciliationController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @PostMapping
    public ResponseEntity<ReconciliationReport> runReconciliation(
        @RequestHeader(value = "X-Client-Id", required = false) String clientId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId
    ) {
        String actor = clientId != null ? clientId : DEFAULT_ACTOR;
        return ResponseEntity.ok(reconciliationService.reconcile(actor, requestId));
    }
}
