package com.ledgerly.ledger;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic reconciliation runner (disabled in test profile).
 */
@Component
@ConditionalOnProperty(
    name = "ledgerly.reconciliation.schedule-enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class ReconciliationScheduler {

    private final ReconciliationService reconciliationService;

    public ReconciliationScheduler(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @Scheduled(fixedDelayString = "${ledgerly.reconciliation.fixed-delay-ms:60000}")
    public void runScheduledReconciliation() {
        reconciliationService.reconcile("reconciliation-scheduler", null);
    }
}
